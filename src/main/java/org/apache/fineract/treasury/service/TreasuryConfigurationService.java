/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.HostToHost;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Stp;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion.Status;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Versioned tenant configuration under mandatory dual control: one user proposes and another
 * decides. Like the savings product policy review, this does not depend on the optional native
 * maker-checker setting, which can be switched off and which superusers can bypass.
 */
@Service
@RequiredArgsConstructor
public class TreasuryConfigurationService implements TreasuryConfigurationProvider {
  private static final int MAXIMUM_LENGTH = 65_536;

  private static final RowMapper<TreasuryConfigurationVersion> MAPPER =
      (rs, row) ->
          new TreasuryConfigurationVersion(
              rs.getLong("version"),
              Status.valueOf(rs.getString("status")),
              intact(rs.getString("configuration_json"), rs.getString("configuration_hash")),
              rs.getString("configuration_hash"),
              rs.getLong("maker_id"),
              TreasuryJdbc.instant(rs, "submitted_at"),
              TreasuryJdbc.nullableLong(rs, "checker_id"),
              TreasuryJdbc.instant(rs, "decided_at"),
              rs.getString("reason"));

  private final TreasuryAccess access;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional(readOnly = true)
  public Optional<TreasuryConfigurationVersion> active() {
    return jdbc
        .query(
            "SELECT * FROM m_treasury_configuration_version WHERE status = 'APPROVED'"
                + " ORDER BY version DESC LIMIT 1",
            MAPPER)
        .stream()
        .findFirst();
  }

  @Override
  @Transactional(readOnly = true)
  public TreasuryConfigurationVersion requireEnabled() {
    return active()
        .filter(version -> version.configuration().treasuryEnabled())
        .orElseThrow(
            () -> refused("not.enabled", "Treasury operations are not enabled for this tenant."));
  }

  @Transactional(readOnly = true)
  public TreasuryConfigurationVersion find(long version) {
    access.authorize(TreasuryAccess.READ);
    return get(version, false);
  }

  /** All versions, newest first. */
  @Transactional(readOnly = true)
  public List<TreasuryConfigurationVersion> versions() {
    access.authorize(TreasuryAccess.READ);
    return jdbc.query(
        "SELECT * FROM m_treasury_configuration_version ORDER BY version DESC", MAPPER);
  }

  /** The version without its key and transport references, for users who do not manage them. */
  public TreasuryConfigurationVersion masked(TreasuryConfigurationVersion version) {
    if (access.can(TreasuryAccess.UPDATE_CONFIGURATION)
        || access.can(TreasuryAccess.APPROVE_CONFIGURATION)) return version;
    var c = version.configuration();
    var h2h = c.hostToHost();
    return new TreasuryConfigurationVersion(
        version.version(),
        version.status(),
        new TreasuryConfiguration(
            c.schemaVersion(),
            c.treasuryEnabled(),
            c.businessTimezone(),
            c.currencies(),
            new HostToHost(
                h2h.enabled(),
                h2h.environment(),
                h2h.agentIntervalMinutes(),
                h2h.fileRetentionDays(),
                null,
                null,
                null,
                null),
            c.dailyBatch(),
            c.accounts(),
            c.services(),
            c.classificationRules(),
            c.dailyLimits(),
            c.authorization(),
            new Stp(
                c.stp().enabled(),
                c.stp().environment(),
                null,
                c.stp().contractVersion(),
                c.stp().accountIdentifier()),
            c.reconciliation()),
        version.configurationHash(),
        version.makerId(),
        version.submittedAt(),
        version.checkerId(),
        version.decidedAt(),
        version.reason());
  }

  /**
   * Proposes a complete replacement. Unknown fields are refused, so credentials cannot be stored by
   * accident.
   *
   * @param baseVersion version the proposal was edited from, or 0 when there is none in force
   */
  @Transactional
  public TreasuryConfigurationVersion propose(long baseVersion, String json) {
    long maker = access.authorize(TreasuryAccess.UPDATE_CONFIGURATION);
    var configuration =
        CreditProductJson.parse(
            json, TreasuryConfiguration.class, MAXIMUM_LENGTH, TreasuryErrors::invalid);
    validate(configuration);
    TreasuryJdbc.requireVersion(
        active().map(TreasuryConfigurationVersion::version).orElse(0L), baseVersion);
    if (count("status = 'PENDING_APPROVAL'") > 0)
      throw refused("configuration.pending", "Decide the pending proposal first.");
    long version = count("version > 0") + 1;
    String canonical = CreditProductJson.JSON.toJson(configuration);
    String hash = CreditProductJson.sha256(canonical);
    try {
      jdbc.update(
          "INSERT INTO m_treasury_configuration_version(version, status, configuration_json,"
              + " configuration_hash, maker_id, submitted_at) VALUES (?, 'PENDING_APPROVAL', ?, ?,"
              + " ?, ?)",
          version,
          canonical,
          hash,
          maker,
          TreasuryAccess.now());
    } catch (DuplicateKeyException e) {
      throw new TreasuryErrors.Conflict("Another proposal was submitted at the same time.");
    }
    audit(Type.CONFIGURATION_PROPOSED, version, null, Status.PENDING_APPROVAL, null, hash);
    return get(version, false);
  }

  /** Approval puts the version in force immediately. Rejection requires a reason. */
  @Transactional
  public TreasuryConfigurationVersion decide(long version, boolean approve, String reason) {
    long checker = access.authorize(TreasuryAccess.APPROVE_CONFIGURATION);
    if (!approve || reason != null) TreasuryInput.reason(reason);
    var proposal = get(version, true);
    if (proposal.status() != Status.PENDING_APPROVAL)
      throw new TreasuryErrors.Conflict("The proposal was already decided.");
    if (proposal.makerId() == checker) {
      audit.recordBlockedAttempt(
          entry(Type.ATTEMPT_BLOCKED, version)
              .reason("The proposer tried to decide the proposal.")
              .contentHash(proposal.configurationHash())
              .build());
      throw refused("self.approval", "A proposal must be decided by a different user.");
    }
    // The organisation's currencies or timezone may have changed since the proposal.
    if (approve) validate(proposal.configuration());
    var status = approve ? Status.APPROVED : Status.REJECTED;
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_configuration_version SET status = ?, checker_id = ?, decided_at ="
                + " ?, reason = ? WHERE version = ? AND status = 'PENDING_APPROVAL'",
            status.name(),
            checker,
            TreasuryAccess.now(),
            reason,
            version));
    audit(
        approve ? Type.CONFIGURATION_APPROVED : Type.CONFIGURATION_REJECTED,
        version,
        Status.PENDING_APPROVAL,
        status,
        reason,
        proposal.configurationHash());
    return get(version, false);
  }

  private void validate(TreasuryConfiguration configuration) {
    Map<String, Integer> digits = new HashMap<>();
    for (String currency : configuration.currencies()) {
      Integer value = access.currencyDigits(currency);
      if (value != null) digits.put(currency, value);
    }
    TreasuryConfigurationValidator.validate(
        configuration, ThreadLocalContextUtil.getTenant().getTimezoneId(), digits);
  }

  private TreasuryConfigurationVersion get(long version, boolean lock) {
    return jdbc
        .query(
            "SELECT * FROM m_treasury_configuration_version WHERE version = ?"
                + (lock ? " FOR UPDATE" : ""),
            MAPPER,
            version)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("configuration version", version));
  }

  private long count(String condition) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM m_treasury_configuration_version WHERE " + condition, Long.class);
  }

  private void audit(Type type, long version, Status from, Status to, String reason, String hash) {
    audit.record(entry(type, version).from(from).to(to).reason(reason).contentHash(hash).build());
  }

  private static Entry.EntryBuilder entry(Type type, long version) {
    return Entry.builder().type(type).resource(Resource.CONFIGURATION).resourceId(version);
  }

  /** Refuses to operate under a stored configuration that was altered. */
  private static TreasuryConfiguration intact(String json, String hash) {
    if (!CreditProductJson.sha256(json).equals(hash))
      throw refused(
          "configuration.altered", "The stored treasury configuration failed its integrity check.");
    return CreditProductJson.JSON.fromJson(json, TreasuryConfiguration.class);
  }
}
