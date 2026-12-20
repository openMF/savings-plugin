/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.data.VaultLimitData;
import org.apache.fineract.baseteller.data.VaultLimitRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Administration of vault limits (WEB-1747): the most cash an office's vault may be opened with in
 * one currency. An office and currency without a limit are not limited.
 *
 * <p>Cash allocation reads the limit when the vault is opened ({@link #limit}). Writes lock the
 * office row, which a vault opening also locks, so a limit change and an opening of the same office
 * never interleave. A change applies to later openings only: today's opening keeps the limit it was
 * checked against.
 */
@Service
@RequiredArgsConstructor
public class VaultLimitPlatformService {

  public static final String VALIDATION_RESOURCE = "baseTeller.vaultLimit";

  private static final String SELECT =
      "SELECT l.office_id,o.name office_name,l.currency_code,l.limit_amount,l.updated_by,"
          + "l.updated_on_utc FROM m_cash_allocation_vault_limit l"
          + " JOIN m_office o ON o.id=l.office_id";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;

  /**
   * Lists the limits of the offices in the user's hierarchy, optionally for one office or currency.
   */
  @Transactional(readOnly = true)
  public List<VaultLimitData> retrieve(final Long officeId, final String currencyCode) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(VaultSettings.RESOURCE);
    final Map<String, Object> params = new HashMap<>();
    params.put("hierarchy", VaultSettings.hierarchy(user));
    final StringBuilder sql = new StringBuilder(SELECT).append(" WHERE o.hierarchy LIKE :hierarchy");
    if (officeId != null) {
      sql.append(" AND l.office_id=:officeId");
      params.put("officeId", officeId);
    }
    if (StringUtils.isNotBlank(currencyCode)) {
      sql.append(" AND l.currency_code=:currency");
      params.put("currency", VaultSettings.currency(VALIDATION_RESOURCE, currencyCode));
    }
    sql.append(" ORDER BY o.hierarchy,l.currency_code");
    return jdbc.query(sql.toString(), params, VaultLimitPlatformService::row);
  }

  /** Creates or replaces the limit of an office and currency. */
  @Transactional
  public VaultLimitData set(
      final Long officeId, final String currencyCode, final VaultLimitRequest request) {
    final AppUser user = context.authenticatedUser();
    // Exact permission: validateHasUpdatePermission would also accept ALL_FUNCTIONS.
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final String currency = VaultSettings.currency(VALIDATION_RESOURCE, currencyCode);
    final BigDecimal amount = request == null ? null : request.limitAmount();
    final List<ApiParameterError> errors = new ArrayList<>();
    if (amount == null) {
      errors.add(error("limitAmount", "required", "The vault limit amount is required."));
    } else if (amount.signum() <= 0) {
      errors.add(error("limitAmount", "positive", "The vault limit must be greater than zero."));
    } else if (integerDigits(amount) > VaultSettings.STORED_INTEGER_DIGITS) {
      errors.add(
          error("limitAmount", "precision.invalid", "The vault limit exceeds the supported size."));
    }
    final Integer decimalPlaces = VaultSettings.decimalPlaces(jdbc, currency);
    if (decimalPlaces == null) {
      errors.add(VaultSettings.notEnabled(VALIDATION_RESOURCE, currency));
    } else if (amount != null && scale(amount) > decimalPlaces) {
      errors.add(
          error(
              "limitAmount",
              "precision.invalid",
              "The vault limit must not exceed the currency decimal places.",
              decimalPlaces));
    }
    if (!errors.isEmpty()) throw VaultSettings.failure(errors);

    VaultSettings.lockOffice(jdbc, officeId, user);
    final Map<String, Object> values = new HashMap<>();
    values.put("officeId", officeId);
    values.put("currency", currency);
    values.put("amount", amount);
    values.put("user", user.getId());
    final int updated =
        jdbc.update(
            "UPDATE m_cash_allocation_vault_limit SET limit_amount=:amount,updated_by=:user,"
                + "updated_on_utc=CURRENT_TIMESTAMP WHERE office_id=:officeId"
                + " AND currency_code=:currency",
            values);
    if (updated == 0) {
      // The office row lock serializes writers, so no other insert can race this one.
      jdbc.update(
          "INSERT INTO m_cash_allocation_vault_limit"
              + " (office_id,currency_code,limit_amount,updated_by,updated_on_utc)"
              + " VALUES (:officeId,:currency,:amount,:user,CURRENT_TIMESTAMP)",
          values);
    }
    return find(officeId, currency);
  }

  /** Removes the limit of an office and currency, so its vault is no longer limited. */
  @Transactional
  public void delete(final Long officeId, final String currencyCode) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final String currency = VaultSettings.currency(VALIDATION_RESOURCE, currencyCode);
    VaultSettings.lockOffice(jdbc, officeId, user);
    final int deleted =
        jdbc.update(
            "DELETE FROM m_cash_allocation_vault_limit WHERE office_id=:officeId"
                + " AND currency_code=:currency",
            Map.of("officeId", officeId, "currency", currency));
    if (deleted == 0) throw new VaultLimitNotFoundException();
  }

  /**
   * The limit cash allocation checks a vault opening against, or null when there is none. It checks
   * no permission: the caller has already authorized the allocation and its office.
   */
  public BigDecimal limit(final Long officeId, final String currencyCode) {
    final List<BigDecimal> rows =
        jdbc.query(
            "SELECT limit_amount FROM m_cash_allocation_vault_limit WHERE office_id=:officeId"
                + " AND UPPER(currency_code)=:currency",
            Map.of("officeId", officeId, "currency", currencyCode.toUpperCase(Locale.ROOT)),
            (rs, row) -> rs.getBigDecimal(1));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private VaultLimitData find(final Long officeId, final String currency) {
    return jdbc.query(
            SELECT + " WHERE l.office_id=:officeId AND l.currency_code=:currency",
            Map.of("officeId", officeId, "currency", currency),
            VaultLimitPlatformService::row)
        .getFirst();
  }

  private static VaultLimitData row(final ResultSet rs, final int row) throws SQLException {
    return new VaultLimitData(
        rs.getLong("office_id"),
        rs.getString("office_name"),
        rs.getString("currency_code"),
        rs.getBigDecimal("limit_amount"),
        rs.getLong("updated_by"),
        VaultSettings.offset(rs.getTimestamp("updated_on_utc")));
  }

  private static int scale(final BigDecimal value) {
    return Math.max(0, value.stripTrailingZeros().scale());
  }

  private static int integerDigits(final BigDecimal value) {
    final BigDecimal stripped = value.stripTrailingZeros();
    return Math.max(0, stripped.precision() - stripped.scale());
  }

  private static ApiParameterError error(
      final String parameter, final String rule, final String message, final Object... args) {
    return VaultSettings.error(VALIDATION_RESOURCE, parameter, rule, message, args);
  }

  /** The office and currency have no vault limit to remove. */
  public static class VaultLimitNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    public VaultLimitNotFoundException() {
      super(
          "error.msg.base.teller.vault.limit.not.found",
          "No vault limit is set for this office and currency.");
    }
  }
}
