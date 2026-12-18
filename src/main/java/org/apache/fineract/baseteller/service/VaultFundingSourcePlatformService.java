/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.data.CashAllocationFundingSourceData;
import org.apache.fineract.baseteller.data.VaultFundingSourceData;
import org.apache.fineract.baseteller.data.VaultFundingSourceRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Administration of vault funding sources (WEB-1747): where a vault opening's cash comes from. A
 * vault opening funded from a source credits the source's GL account instead of the opening
 * balances contra mapping; an opening without a source keeps using that mapping.
 *
 * <p>Sources are tenant-wide, like GL accounts. They are deactivated rather than deleted because
 * openings refer to them, and an opening keeps the name and account it used, so later changes never
 * rewrite a receipt. The account must accept manual journal entries, the rule Fineract applies when
 * the opening posts.
 */
@Service
@RequiredArgsConstructor
public class VaultFundingSourcePlatformService {

  public static final String VALIDATION_RESOURCE = "baseTeller.vaultFundingSource";

  /** Matches {@code varchar(100)} in migration 124. */
  static final int NAME_MAX_LENGTH = 100;

  private static final String SELECT =
      "SELECT s.id,s.name,s.gl_account_id,g.name gl_account_name,g.gl_code,s.active,s.created_by,"
          + "s.created_on_utc,s.updated_by,s.updated_on_utc FROM m_cash_allocation_funding_source s"
          + " JOIN acc_gl_account g ON g.id=s.gl_account_id";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;

  /** Lists every source, active or not. */
  @Transactional(readOnly = true)
  public List<VaultFundingSourceData> retrieve() {
    context.authenticatedUser().validateHasReadPermission(VaultSettings.RESOURCE);
    return jdbc.query(
        SELECT + " ORDER BY s.name,s.id", Map.of(), VaultFundingSourcePlatformService::row);
  }

  @Transactional
  public VaultFundingSourceData create(final VaultFundingSourceRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final List<ApiParameterError> errors = new ArrayList<>();
    final String name = name(request == null ? null : request.name(), true, errors);
    final Long account = request == null ? null : request.glAccountId();
    validateAccount(account, true, errors);
    if (!errors.isEmpty()) throw VaultSettings.failure(errors);
    rejectDuplicateName(name, null);

    final Map<String, Object> values = new HashMap<>();
    values.put("name", name);
    values.put("account", account);
    values.put("active", request.active() == null || request.active());
    values.put("user", user.getId());
    try {
      jdbc.update(
          "INSERT INTO m_cash_allocation_funding_source"
              + " (name,gl_account_id,active,created_by,created_on_utc,updated_by,updated_on_utc)"
              + " VALUES (:name,:account,:active,:user,CURRENT_TIMESTAMP,:user,CURRENT_TIMESTAMP)",
          values);
    } catch (DuplicateKeyException concurrent) {
      throw duplicateName();
    }
    return find("s.name=:name", Map.of("name", name));
  }

  /** Changes the fields given; the others keep their value. */
  @Transactional
  public VaultFundingSourceData update(final Long id, final VaultFundingSourceRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    final List<Long> locked =
        jdbc.query(
            "SELECT id FROM m_cash_allocation_funding_source WHERE id=:id FOR UPDATE",
            Map.of("id", id == null ? -1L : id),
            (rs, row) -> rs.getLong(1));
    if (locked.isEmpty()) throw new FundingSourceNotFoundException();
    final List<ApiParameterError> errors = new ArrayList<>();
    if (request == null
        || (request.name() == null && request.glAccountId() == null && request.active() == null)) {
      errors.add(
          error("request", "empty", "Give at least one of name, glAccountId and active."));
      throw VaultSettings.failure(errors);
    }
    final String name = name(request.name(), false, errors);
    validateAccount(request.glAccountId(), false, errors);
    if (!errors.isEmpty()) throw VaultSettings.failure(errors);
    if (name != null) rejectDuplicateName(name, id);

    final Map<String, Object> values = new HashMap<>();
    values.put("id", id);
    values.put("user", user.getId());
    final StringBuilder set = new StringBuilder("updated_by=:user,updated_on_utc=CURRENT_TIMESTAMP");
    if (name != null) {
      set.append(",name=:name");
      values.put("name", name);
    }
    if (request.glAccountId() != null) {
      set.append(",gl_account_id=:account");
      values.put("account", request.glAccountId());
    }
    if (request.active() != null) {
      set.append(",active=:active");
      values.put("active", request.active());
    }
    try {
      jdbc.update(
          "UPDATE m_cash_allocation_funding_source SET " + set + " WHERE id=:id", values);
    } catch (DuplicateKeyException concurrent) {
      throw duplicateName();
    }
    return find("s.id=:id", Map.of("id", id));
  }

  /** The active sources the cash allocation context offers, by name. */
  public List<CashAllocationFundingSourceData> active() {
    return jdbc.query(
        "SELECT id,name FROM m_cash_allocation_funding_source WHERE active=true ORDER BY name,id",
        Map.of(),
        (rs, row) -> new CashAllocationFundingSourceData(rs.getLong(1), rs.getString(2)));
  }

  /**
   * The source a vault opening is funded from, with whether its account can still be posted to;
   * null when it does not exist or is inactive. It checks no permission.
   */
  public Snapshot forOpening(final Long id) {
    final List<Snapshot> rows =
        jdbc.query(
            "SELECT s.id,s.name,s.gl_account_id,g.disabled,g.manual_journal_entries_allowed"
                + " FROM m_cash_allocation_funding_source s"
                + " JOIN acc_gl_account g ON g.id=s.gl_account_id"
                + " WHERE s.id=:id AND s.active=true",
            Map.of("id", id),
            (rs, row) ->
                new Snapshot(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getLong("gl_account_id"),
                    !rs.getBoolean("disabled") && rs.getBoolean("manual_journal_entries_allowed")));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private String name(
      final String value, final boolean required, final List<ApiParameterError> errors) {
    if (value == null && !required) return null;
    final String name = StringUtils.trimToEmpty(value);
    if (name.isEmpty()) {
      errors.add(error("name", "required", "The funding source name is required."));
    } else if (name.length() > NAME_MAX_LENGTH) {
      errors.add(
          error(
              "name",
              "too.long",
              "The funding source name must not exceed 100 characters.",
              NAME_MAX_LENGTH));
    }
    return name;
  }

  /** The account must exist, be enabled and accept manual journal entries. */
  private void validateAccount(
      final Long account, final boolean required, final List<ApiParameterError> errors) {
    if (account == null) {
      if (required) {
        errors.add(error("glAccountId", "required", "The GL account to credit is required."));
      }
      return;
    }
    final List<Boolean> usable =
        jdbc.query(
            "SELECT disabled,manual_journal_entries_allowed FROM acc_gl_account WHERE id=:id",
            Map.of("id", account),
            (rs, row) ->
                !rs.getBoolean("disabled") && rs.getBoolean("manual_journal_entries_allowed"));
    if (usable.isEmpty()) {
      errors.add(error("glAccountId", "not.found", "The GL account does not exist.", account));
    } else if (!usable.getFirst()) {
      errors.add(
          error(
              "glAccountId",
              "not.postable",
              "The GL account must be enabled and allow manual journal entries.",
              account));
    }
  }

  private void rejectDuplicateName(final String name, final Long exceptId) {
    final Integer count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_cash_allocation_funding_source WHERE LOWER(name)=LOWER(:name)"
                + " AND id<>:id",
            Map.of("name", name, "id", exceptId == null ? -1L : exceptId),
            Integer.class);
    if (count != null && count > 0) throw duplicateName();
  }

  private VaultFundingSourceData find(final String condition, final Map<String, Object> params) {
    return jdbc.query(SELECT + " WHERE " + condition, params, VaultFundingSourcePlatformService::row)
        .getFirst();
  }

  private static RuntimeException duplicateName() {
    return VaultSettings.failure(
        List.of(error("name", "duplicate", "A funding source with this name already exists.")));
  }

  private static VaultFundingSourceData row(final ResultSet rs, final int row)
      throws SQLException {
    return new VaultFundingSourceData(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getLong("gl_account_id"),
        rs.getString("gl_account_name"),
        rs.getString("gl_code"),
        rs.getBoolean("active"),
        rs.getLong("created_by"),
        VaultSettings.offset(rs.getTimestamp("created_on_utc")),
        rs.getLong("updated_by"),
        VaultSettings.offset(rs.getTimestamp("updated_on_utc")));
  }

  private static ApiParameterError error(
      final String parameter, final String rule, final String message, final Object... args) {
    return VaultSettings.error(VALIDATION_RESOURCE, parameter, rule, message, args);
  }

  /** A funding source as a vault opening uses it. */
  public record Snapshot(Long id, String name, Long glAccountId, boolean accountPostable) {}

  /** The requested funding source does not exist. */
  public static class FundingSourceNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    public FundingSourceNotFoundException() {
      super("error.msg.base.teller.vault.funding.source.not.found", "Funding source was not found.");
    }
  }
}
