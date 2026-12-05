/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.baseteller.validation.DenominationCatalogValidator;
import org.apache.fineract.baseteller.validation.DenominationCatalogValidator.Registration;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant-level administration of the existing WEB-1236 denomination catalog ({@code
 * m_service_payment_denomination}), the single source every Base Teller cash workflow reads.
 *
 * <p>It only writes catalog configuration: it never posts journals or cashier transactions and
 * never changes historical transactions, which keep their own denomination snapshots. It offers no
 * update, delete or deactivation: a row's identifier, value and type are fixed once registered, and
 * end-of-day closing can only count denominations that are still active, so deactivating one that
 * is in a drawer would strand that cash.
 */
@Service
@RequiredArgsConstructor
public class DenominationCatalogPlatformService {

  /** Permission entity of the catalog; distinct from every operational teller permission. */
  public static final String RESOURCE = "BASE_TELLER_DENOMINATION_CATALOG";

  public static final String CREATE_PERMISSION = "CREATE_" + RESOURCE;
  public static final String ACTIVATE_PERMISSION = "ACTIVATE_" + RESOURCE;

  private static final String COLUMNS =
      "id,identifier,currency_code,value,denomination_type,active,created_by,created_on_utc,"
          + "activated_by,activated_on_utc";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;
  private final DenominationCatalogValidator validator;

  /** Lists active and inactive rows, optionally for one enabled currency. */
  @Transactional(readOnly = true)
  public List<DenominationCatalogData> retrieve(final String currencyCode) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE);
    final String currency = validator.currencyFilter(currencyCode);
    if (currency == null) {
      return jdbc.query(
          "SELECT "
              + COLUMNS
              + " FROM m_service_payment_denomination ORDER BY currency_code,value DESC,id",
          Map.of(),
          DenominationCatalogPlatformService::row);
    }
    if (decimalPlaces(currency) == null) {
      throw DenominationCatalogValidator.failure(List.of(notEnabled(currency)));
    }
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + " FROM m_service_payment_denomination WHERE currency_code=:currency"
            + " ORDER BY value DESC,id",
        Map.of("currency", currency),
        DenominationCatalogPlatformService::row);
  }

  @Transactional
  public DenominationCatalogData register(final DenominationRegistrationRequest request) {
    final AppUser user = context.authenticatedUser();
    // Exact permission: Fineract's validateHasCreatePermission also accepts ALL_FUNCTIONS_READ.
    user.validateHasPermissionTo(CREATE_PERMISSION);
    final Registration registration = validator.validate(request);

    final List<ApiParameterError> errors = new ArrayList<>();
    final Integer decimalPlaces = decimalPlaces(registration.currencyCode());
    if (decimalPlaces == null) {
      errors.add(notEnabled(registration.currencyCode()));
    } else {
      errors.addAll(validator.precisionErrors(registration.value(), decimalPlaces));
    }
    // Inactive rows count: the unique constraints include them, so an inactive match must be
    // activated rather than registered again.
    final Long identifierMatch =
        existingId(
            "UPPER(identifier)=:identifier",
            Map.of(
                "currency", registration.currencyCode(), "identifier", registration.identifier()));
    if (identifierMatch != null) errors.add(duplicateIdentifier(identifierMatch));
    final Long valueMatch =
        existingId(
            "value=:value",
            Map.of("currency", registration.currencyCode(), "value", registration.value()));
    if (valueMatch != null) errors.add(duplicateValue(valueMatch));
    if (!errors.isEmpty()) throw DenominationCatalogValidator.failure(errors);

    try {
      insert(registration, user);
    } catch (DuplicateKeyException concurrentDuplicate) {
      // The unique constraints are the final arbiter when registrations race.
      throw DenominationCatalogValidator.failure(List.of(concurrentDuplicate(concurrentDuplicate)));
    } catch (DataIntegrityViolationException changedReference) {
      throw DenominationCatalogValidator.failure(
          List.of(
              DenominationCatalogValidator.error(
                  "request", "reference.changed", "The currency changed during registration.")));
    }
    return find(
            "currency_code=:currency AND identifier=:identifier",
            Map.of(
                "currency", registration.currencyCode(), "identifier", registration.identifier()))
        .getFirst();
  }

  /**
   * Makes an inactive row available to every cash workflow. Repeating it on an active row changes
   * nothing. The row's identifier, value and type are never changed.
   */
  @Transactional
  public DenominationCatalogData activate(final Long denominationId) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(ACTIVATE_PERMISSION);
    final Map<String, Object> id = Map.of("id", denominationId == null ? -1L : denominationId);
    // Lock the currency's rows so concurrent activations are checked against each other.
    final List<DenominationCatalogData> currencyRows =
        find(
            "currency_code=(SELECT currency_code FROM m_service_payment_denomination WHERE id=:id)"
                + " ORDER BY id FOR UPDATE",
            id);
    final DenominationCatalogData row =
        currencyRows.stream()
            .filter(candidate -> candidate.id().equals(id.get("id")))
            .findFirst()
            .orElseThrow(DenominationNotFoundException::new);
    if (row.active()) return row;

    final List<ApiParameterError> errors = new ArrayList<>();
    final Integer decimalPlaces = decimalPlaces(row.currencyCode());
    if (decimalPlaces == null) {
      errors.add(notEnabled(row.currencyCode()));
    } else {
      errors.addAll(validator.activationErrors(row, decimalPlaces));
    }
    currencyRows.stream()
        .filter(other -> other.active() && !other.id().equals(row.id()))
        .filter(other -> sameIdentifier(other.identifier(), row.identifier()))
        .findFirst()
        .ifPresent(other -> errors.add(duplicateIdentifier(other.id())));
    if (!errors.isEmpty()) throw DenominationCatalogValidator.failure(errors);

    jdbc.update(
        "UPDATE m_service_payment_denomination SET active=true,activated_by=:user,"
            + "activated_on_utc=CURRENT_TIMESTAMP WHERE id=:id AND active=false",
        Map.of("user", user.getId(), "id", row.id()));
    return find("id=:id", id).getFirst();
  }

  /**
   * Returns the precision a value must fit, or null when the currency is not enabled. Workflows
   * read either the organization or the native currency precision, so the stricter one applies.
   */
  private Integer decimalPlaces(final String currency) {
    final List<Integer> rows =
        jdbc.query(
            "SELECT o.decimal_places organisation_places,c.decimal_places currency_places"
                + " FROM m_organisation_currency o JOIN m_currency c ON c.code=o.code"
                + " WHERE o.code=:currency",
            Map.of("currency", currency),
            (rs, row) -> Math.min(rs.getInt("organisation_places"), rs.getInt("currency_places")));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Long existingId(final String condition, final Map<String, Object> parameters) {
    final List<Long> ids =
        jdbc.query(
            "SELECT id FROM m_service_payment_denomination WHERE currency_code=:currency AND "
                + condition
                + " ORDER BY id",
            parameters,
            (rs, row) -> rs.getLong(1));
    return ids.isEmpty() ? null : ids.getFirst();
  }

  private void insert(final Registration registration, final AppUser user) {
    final Map<String, Object> values = new HashMap<>();
    values.put("identifier", registration.identifier());
    values.put("currency", registration.currencyCode());
    values.put("value", registration.value());
    values.put("type", registration.type());
    values.put("active", registration.active());
    values.put("createdBy", user.getId());
    values.put("activatedBy", registration.active() ? user.getId() : null);
    jdbc.update(
        "INSERT INTO m_service_payment_denomination"
            + " (identifier,currency_code,value,denomination_type,active,created_by,created_on_utc,"
            + "activated_by,activated_on_utc) VALUES (:identifier,:currency,:value,:type,:active,"
            + ":createdBy,CURRENT_TIMESTAMP,:activatedBy,"
            + (registration.active() ? "CURRENT_TIMESTAMP" : "NULL")
            + ")",
        values);
  }

  private List<DenominationCatalogData> find(
      final String condition, final Map<String, Object> parameters) {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM m_service_payment_denomination WHERE " + condition,
        parameters,
        DenominationCatalogPlatformService::row);
  }

  private static DenominationCatalogData row(final ResultSet rs, final int row)
      throws SQLException {
    return new DenominationCatalogData(
        rs.getLong("id"),
        rs.getString("identifier"),
        rs.getString("currency_code"),
        rs.getBigDecimal("value"),
        rs.getString("denomination_type"),
        rs.getBoolean("active"),
        nullableLong(rs.getObject("created_by")),
        offset(rs.getTimestamp("created_on_utc")),
        nullableLong(rs.getObject("activated_by")),
        offset(rs.getTimestamp("activated_on_utc")));
  }

  private static boolean sameIdentifier(final String left, final String right) {
    return left != null
        && right != null
        && left.trim().toLowerCase(Locale.ROOT).equals(right.trim().toLowerCase(Locale.ROOT));
  }

  private static ApiParameterError notEnabled(final String currency) {
    return DenominationCatalogValidator.error(
        "currencyCode", "not.enabled", "Currency is not enabled for this organization.", currency);
  }

  private static ApiParameterError duplicateIdentifier(final Long existingId) {
    return DenominationCatalogValidator.error(
        "identifier",
        "duplicate",
        "A denomination with this identifier is already registered for this currency.",
        existingId);
  }

  private static ApiParameterError duplicateValue(final Long existingId) {
    return DenominationCatalogValidator.error(
        "value",
        "duplicate",
        "A denomination with this value is already registered for this currency; activate it if"
            + " it is inactive.",
        existingId);
  }

  private static ApiParameterError concurrentDuplicate(final DuplicateKeyException exception) {
    final String message = String.valueOf(exception.getMostSpecificCause().getMessage());
    if (message.contains("uk_service_payment_denomination_value")) {
      return DenominationCatalogValidator.error(
          "value",
          "duplicate",
          "A denomination with this value was registered concurrently for this currency.");
    }
    return DenominationCatalogValidator.error(
        "identifier",
        "duplicate",
        "A denomination with this identifier was registered concurrently for this currency.");
  }

  private static Long nullableLong(final Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  private static OffsetDateTime offset(final Timestamp value) {
    return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
  }

  /** The requested catalog row does not exist in this tenant. */
  public static class DenominationNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    public DenominationNotFoundException() {
      super("error.msg.base.teller.denomination.not.found", "Denomination was not found.");
    }
  }
}
