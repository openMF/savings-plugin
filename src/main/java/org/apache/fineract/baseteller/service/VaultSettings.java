/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * What the vault settings of WEB-1747 share: the vault limit, the standard fund and the funding
 * sources are administered under one permission pair, kept apart from the cash allocation
 * permissions tellers hold, and office settings are scoped to the user's office hierarchy.
 */
public final class VaultSettings {

  /** Permission entity of every vault setting. */
  public static final String RESOURCE = "BASE_TELLER_VAULT_SETTINGS";

  public static final String UPDATE_PERMISSION = "UPDATE_" + RESOURCE;

  /** Matches {@code decimal(19,6)}. */
  static final int STORED_INTEGER_DIGITS = 13;

  private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

  private VaultSettings() {}

  /** The LIKE pattern of the offices the user may see. */
  static String hierarchy(final AppUser user) {
    if (user.getOffice() == null) throw new OfficeNotFoundException();
    return user.getOffice().getHierarchy() + "%";
  }

  /**
   * Locks the office, or reports it missing when it is outside the user's hierarchy. A vault
   * opening locks the same row, so a settings change and an opening of the office never interleave.
   */
  static void lockOffice(
      final NamedParameterJdbcTemplate jdbc, final Long officeId, final AppUser user) {
    if (officeId == null) throw new OfficeNotFoundException();
    final List<Long> rows =
        jdbc.query(
            "SELECT id FROM m_office WHERE id=:officeId AND hierarchy LIKE :hierarchy FOR UPDATE",
            Map.of("officeId", officeId, "hierarchy", hierarchy(user)),
            (rs, row) -> rs.getLong(1));
    if (rows.isEmpty()) throw new OfficeNotFoundException();
  }

  /** The stricter of the organization and native currency precision, or null when not enabled. */
  static Integer decimalPlaces(final NamedParameterJdbcTemplate jdbc, final String currency) {
    final List<Integer> rows =
        jdbc.query(
            "SELECT o.decimal_places organisation_places,c.decimal_places currency_places"
                + " FROM m_organisation_currency o JOIN m_currency c ON c.code=o.code"
                + " WHERE o.code=:currency",
            Map.of("currency", currency),
            (rs, row) -> Math.min(rs.getInt("organisation_places"), rs.getInt("currency_places")));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  /** Normalizes a currency code, or fails validation under the given resource. */
  static String currency(final String resource, final String value) {
    final String currency = StringUtils.trimToEmpty(value).toUpperCase(Locale.ROOT);
    if (!CURRENCY_PATTERN.matcher(currency).matches()) {
      throw failure(
          List.of(
              error(resource, "currencyCode", "invalid", "Currency must be a three-letter code.")));
    }
    return currency;
  }

  static ApiParameterError notEnabled(final String resource, final String currency) {
    return error(
        resource,
        "currencyCode",
        "not.enabled",
        "Currency is not enabled for this organization.",
        currency);
  }

  public static ApiParameterError error(
      final String resource,
      final String parameter,
      final String rule,
      final String message,
      final Object... args) {
    return ApiParameterError.parameterError(
        "validation.msg." + resource + "." + parameter + "." + rule, message, parameter, args);
  }

  public static PlatformApiDataValidationException failure(final List<ApiParameterError> errors) {
    return new PlatformApiDataValidationException(
        "validation.msg.validation.errors.exist", "Validation errors exist.", errors);
  }

  static OffsetDateTime offset(final Timestamp value) {
    return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
  }

  /** The office does not exist or is outside the user's hierarchy. */
  public static class OfficeNotFoundException extends AbstractPlatformResourceNotFoundException {
    public OfficeNotFoundException() {
      super("error.msg.base.teller.vault.settings.office.not.found", "Office was not found.");
    }
  }
}
