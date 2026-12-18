/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationStandardFundData;
import org.apache.fineract.baseteller.data.VaultStandardFundData;
import org.apache.fineract.baseteller.data.VaultStandardFundRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Administration of vault standard funds (WEB-1747): the bill and coin mix an office's vault is
 * usually opened with in one currency. The cash allocation screen offers it to fill the opening
 * count; nothing requires an opening to match it.
 *
 * <p>The amount is not stored: it is the fund's quantities priced at the catalog's values. A fund
 * whose denomination was later deactivated is unusable, so the screen never fills in a count the
 * opening would reject.
 */
@Service
@RequiredArgsConstructor
public class VaultStandardFundPlatformService {

  public static final String VALIDATION_RESOURCE = "baseTeller.vaultStandardFund";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;

  /** Lists the funds of the offices in the user's hierarchy, optionally for one office or currency. */
  @Transactional(readOnly = true)
  public List<VaultStandardFundData> retrieve(final Long officeId, final String currencyCode) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(VaultSettings.RESOURCE);
    final Map<String, Object> params = new HashMap<>();
    params.put("hierarchy", VaultSettings.hierarchy(user));
    final StringBuilder sql =
        new StringBuilder(
            "SELECT f.id,f.office_id,o.name office_name,f.currency_code,f.updated_by,"
                + "f.updated_on_utc FROM m_cash_allocation_standard_fund f"
                + " JOIN m_office o ON o.id=f.office_id WHERE o.hierarchy LIKE :hierarchy");
    if (officeId != null) {
      sql.append(" AND f.office_id=:officeId");
      params.put("officeId", officeId);
    }
    if (StringUtils.isNotBlank(currencyCode)) {
      sql.append(" AND f.currency_code=:currency");
      params.put("currency", VaultSettings.currency(VALIDATION_RESOURCE, currencyCode));
    }
    sql.append(" ORDER BY o.hierarchy,f.currency_code");
    final List<Header> funds =
        jdbc.query(
            sql.toString(),
            params,
            (rs, row) ->
                new Header(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getString("office_name"),
                    rs.getString("currency_code"),
                    rs.getLong("updated_by"),
                    VaultSettings.offset(rs.getTimestamp("updated_on_utc"))));
    return funds.stream().map(this::data).toList();
  }

  /** Creates or replaces the standard fund of an office and currency. */
  @Transactional
  public VaultStandardFundData set(
      final Long officeId, final String currencyCode, final VaultStandardFundRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final String currency = VaultSettings.currency(VALIDATION_RESOURCE, currencyCode);
    final List<ApiParameterError> errors = new ArrayList<>();
    if (VaultSettings.decimalPlaces(jdbc, currency) == null) {
      errors.add(VaultSettings.notEnabled(VALIDATION_RESOURCE, currency));
    }
    final Map<String, Long> quantities = quantities(request, errors);
    if (errors.isEmpty()) {
      final Map<String, Catalog> catalog = catalog(currency);
      final Map<String, Long> resolved = new LinkedHashMap<>();
      BigDecimal total = BigDecimal.ZERO;
      for (Map.Entry<String, Long> item : quantities.entrySet()) {
        final Catalog denomination = catalog.get(item.getKey().toLowerCase(Locale.ROOT));
        if (denomination == null) {
          errors.add(
              error(
                  "denominations",
                  "unsupported",
                  "Every denomination must be active in the currency's catalog.",
                  item.getKey()));
          continue;
        }
        resolved.put(denomination.identifier(), item.getValue());
        total = total.add(denomination.value().multiply(BigDecimal.valueOf(item.getValue())));
      }
      if (errors.isEmpty() && integerDigits(total) > VaultSettings.STORED_INTEGER_DIGITS) {
        errors.add(
            error("denominations", "total.too.large", "The standard fund exceeds the supported size."));
      }
      if (errors.isEmpty()) {
        VaultSettings.lockOffice(jdbc, officeId, user);
        write(officeId, currency, resolved, user);
        return retrieveOne(officeId, currency);
      }
    }
    throw VaultSettings.failure(errors);
  }

  /** Removes the standard fund of an office and currency. */
  @Transactional
  public void delete(final Long officeId, final String currencyCode) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final String currency = VaultSettings.currency(VALIDATION_RESOURCE, currencyCode);
    VaultSettings.lockOffice(jdbc, officeId, user);
    final Map<String, Object> key = Map.of("officeId", officeId, "currency", currency);
    jdbc.update(
        "DELETE FROM m_cash_allocation_standard_fund_denomination WHERE standard_fund_id IN"
            + " (SELECT id FROM m_cash_allocation_standard_fund WHERE office_id=:officeId"
            + " AND currency_code=:currency)",
        key);
    final int deleted =
        jdbc.update(
            "DELETE FROM m_cash_allocation_standard_fund WHERE office_id=:officeId"
                + " AND currency_code=:currency",
            key);
    if (deleted == 0) throw new StandardFundNotFoundException();
  }

  /**
   * The fund the cash allocation context offers, with its denominations in catalog order; null when
   * there is none or it is unusable. It checks no permission: the caller authorized the office.
   */
  public CashAllocationStandardFundData fund(
      final Long officeId, final String currencyCode, final List<String> catalogOrder) {
    final List<Long> ids =
        jdbc.query(
            "SELECT id FROM m_cash_allocation_standard_fund WHERE office_id=:officeId"
                + " AND UPPER(currency_code)=:currency",
            Map.of("officeId", officeId, "currency", currencyCode.toUpperCase(Locale.ROOT)),
            (rs, row) -> rs.getLong(1));
    if (ids.isEmpty()) return null;
    final Priced priced = priced(ids.getFirst(), currencyCode.toUpperCase(Locale.ROOT));
    if (priced.amount() == null) return null;
    final Map<String, Integer> order = new HashMap<>();
    for (int i = 0; i < catalogOrder.size(); i++) {
      order.put(catalogOrder.get(i).toLowerCase(Locale.ROOT), i);
    }
    final List<CashAllocationHoldingData> ordered =
        priced.denominations().stream()
            .sorted(
                Comparator.comparing(
                    (CashAllocationHoldingData item) ->
                        order.getOrDefault(
                            item.denominationId().toLowerCase(Locale.ROOT), Integer.MAX_VALUE)))
            .toList();
    return new CashAllocationStandardFundData(priced.amount(), ordered);
  }

  private Map<String, Long> quantities(
      final VaultStandardFundRequest request, final List<ApiParameterError> errors) {
    final Map<String, Long> quantities = new LinkedHashMap<>();
    if (request == null || request.denominations() == null || request.denominations().isEmpty()) {
      errors.add(error("denominations", "required", "At least one denomination is required."));
      return quantities;
    }
    final Set<String> seen = new HashSet<>();
    for (VaultStandardFundRequest.Item item : request.denominations()) {
      final String id = item == null ? "" : StringUtils.trimToEmpty(item.denominationId());
      if (id.isEmpty()) {
        errors.add(
            error("denominations", "identifier.required", "Every denomination needs an identifier."));
        continue;
      }
      if (!seen.add(id.toLowerCase(Locale.ROOT))) {
        errors.add(error("denominations", "duplicate", "Each denomination may occur once.", id));
        continue;
      }
      if (item.quantity() == null || item.quantity() < 0) {
        errors.add(
            error("denominations", "quantity.invalid", "Quantities must be zero or more.", id));
        continue;
      }
      if (item.quantity() > 0) quantities.put(id, item.quantity());
    }
    if (errors.isEmpty() && quantities.isEmpty()) {
      errors.add(
          error("denominations", "empty", "The standard fund must hold at least one piece."));
    }
    return quantities;
  }

  /** Active catalog rows of the currency, keyed by lower-case identifier. */
  private Map<String, Catalog> catalog(final String currency) {
    final Map<String, Catalog> rows = new HashMap<>();
    jdbc.query(
        "SELECT identifier,value FROM m_service_payment_denomination"
            + " WHERE currency_code=:currency AND active=true",
        Map.of("currency", currency),
        rs -> {
          final String identifier = rs.getString("identifier");
          rows.put(
              identifier.toLowerCase(Locale.ROOT),
              new Catalog(identifier, rs.getBigDecimal("value")));
        });
    return rows;
  }

  private void write(
      final Long officeId,
      final String currency,
      final Map<String, Long> quantities,
      final AppUser user) {
    final Map<String, Object> values = new HashMap<>();
    values.put("officeId", officeId);
    values.put("currency", currency);
    values.put("user", user.getId());
    final int updated =
        jdbc.update(
            "UPDATE m_cash_allocation_standard_fund SET updated_by=:user,"
                + "updated_on_utc=CURRENT_TIMESTAMP WHERE office_id=:officeId"
                + " AND currency_code=:currency",
            values);
    if (updated == 0) {
      // The office row lock serializes writers, so no other insert can race this one.
      jdbc.update(
          "INSERT INTO m_cash_allocation_standard_fund"
              + " (office_id,currency_code,updated_by,updated_on_utc)"
              + " VALUES (:officeId,:currency,:user,CURRENT_TIMESTAMP)",
          values);
    }
    final Long fundId =
        jdbc.queryForObject(
            "SELECT id FROM m_cash_allocation_standard_fund WHERE office_id=:officeId"
                + " AND currency_code=:currency",
            values,
            Long.class);
    jdbc.update(
        "DELETE FROM m_cash_allocation_standard_fund_denomination WHERE standard_fund_id=:fundId",
        Map.of("fundId", fundId));
    for (Map.Entry<String, Long> item : quantities.entrySet()) {
      jdbc.update(
          "INSERT INTO m_cash_allocation_standard_fund_denomination"
              + " (standard_fund_id,denomination_identifier,quantity)"
              + " VALUES (:fundId,:identifier,:quantity)",
          Map.of("fundId", fundId, "identifier", item.getKey(), "quantity", item.getValue()));
    }
  }

  private VaultStandardFundData retrieveOne(final Long officeId, final String currency) {
    return jdbc.query(
            "SELECT f.id,f.office_id,o.name office_name,f.currency_code,f.updated_by,"
                + "f.updated_on_utc FROM m_cash_allocation_standard_fund f"
                + " JOIN m_office o ON o.id=f.office_id"
                + " WHERE f.office_id=:officeId AND f.currency_code=:currency",
            Map.of("officeId", officeId, "currency", currency),
            (rs, row) ->
                new Header(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getString("office_name"),
                    rs.getString("currency_code"),
                    rs.getLong("updated_by"),
                    VaultSettings.offset(rs.getTimestamp("updated_on_utc"))))
        .stream()
        .map(this::data)
        .findFirst()
        .orElseThrow();
  }

  private VaultStandardFundData data(final Header fund) {
    final Priced priced = priced(fund.id(), fund.currencyCode());
    return new VaultStandardFundData(
        fund.officeId(),
        fund.officeName(),
        fund.currencyCode(),
        priced.amount(),
        priced.denominations(),
        priced.amount() != null,
        fund.updatedBy(),
        fund.updatedOnUtc());
  }

  /**
   * The fund's denominations by descending catalog value, and its amount; the amount is null when
   * any denomination is no longer active in the catalog.
   */
  private Priced priced(final Long fundId, final String currency) {
    final List<PricedLine> lines =
        jdbc.query(
            "SELECT d.denomination_identifier,d.quantity,c.value FROM"
                + " m_cash_allocation_standard_fund_denomination d"
                + " LEFT JOIN m_service_payment_denomination c ON c.currency_code=:currency"
                + " AND c.active=true AND LOWER(c.identifier)=LOWER(d.denomination_identifier)"
                + " WHERE d.standard_fund_id=:fundId ORDER BY c.value DESC,d.id",
            Map.of("fundId", fundId, "currency", currency),
            (rs, row) ->
                new PricedLine(
                    rs.getString("denomination_identifier"),
                    rs.getLong("quantity"),
                    rs.getBigDecimal("value")));
    BigDecimal amount = BigDecimal.ZERO;
    for (PricedLine line : lines) {
      if (line.value() == null) {
        amount = null;
        break;
      }
      amount = amount.add(line.value().multiply(BigDecimal.valueOf(line.quantity())));
    }
    return new Priced(
        amount,
        lines.stream()
            .map(line -> new CashAllocationHoldingData(line.identifier(), line.quantity()))
            .toList());
  }

  private static int integerDigits(final BigDecimal value) {
    final BigDecimal stripped = value.stripTrailingZeros();
    return Math.max(0, stripped.precision() - stripped.scale());
  }

  private static ApiParameterError error(
      final String parameter, final String rule, final String message, final Object... args) {
    return VaultSettings.error(VALIDATION_RESOURCE, parameter, rule, message, args);
  }

  private record Header(
      Long id,
      Long officeId,
      String officeName,
      String currencyCode,
      Long updatedBy,
      OffsetDateTime updatedOnUtc) {}

  private record Catalog(String identifier, BigDecimal value) {}

  private record PricedLine(String identifier, long quantity, BigDecimal value) {}

  private record Priced(BigDecimal amount, List<CashAllocationHoldingData> denominations) {}

  /** The office and currency have no standard fund to remove. */
  public static class StandardFundNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    public StandardFundNotFoundException() {
      super(
          "error.msg.base.teller.vault.standard.fund.not.found",
          "No standard fund is set for this office and currency.");
    }
  }
}
