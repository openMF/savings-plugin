/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorization;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Decision;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Signature;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Collects the signatures of a batch. Every signer is a different person who took no part in
 * preparing its content, whatever their permissions, and signs one exact content hash.
 */
@Service
@RequiredArgsConstructor
public class TreasuryAuthorizationService {
  private static final RowMapper<TreasuryAuthorization> MAPPER =
      (rs, row) ->
          new TreasuryAuthorization(
              rs.getLong("id"),
              rs.getLong("batch_id"),
              rs.getLong("batch_version"),
              rs.getString("content_hash"),
              rs.getLong("configuration_version"),
              rs.getString("policy_reference"),
              Requirement.valueOf(rs.getString("requirement")),
              TreasuryAuthorizationStatus.valueOf(rs.getString("status")),
              rs.getLong("maker_id"),
              TreasuryJdbc.instant(rs, "submitted_at"),
              signature(rs, "checker_id", "checker_decision", "checker_reason", "checked_at"),
              signature(
                  rs,
                  "exception_approver_id",
                  "exception_decision",
                  "exception_reason",
                  "exception_decided_at"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryAuthorizationPolicy policy;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /** Submits a draft for signature, with the signatures its limits require. */
  @Transactional
  public TreasuryAuthorization submit(long batchId, long expectedVersion) {
    long maker = access.authorize(TreasuryAccess.CREATE_BATCH);
    var batch = batches.get(batchId, true);
    TreasuryJdbc.requireVersion(batch.version(), expectedVersion);
    batches.requireCurrent(batch);
    var version = configurations.requireEnabled();
    var evaluation =
        policy.evaluate(
            version.configuration(),
            new TreasuryAuthorizationPolicy.Figures(
                batch.serviceCode(),
                batch.transactionCount(),
                batch.totalAmount(),
                jdbc.queryForObject(
                    "SELECT MAX(amount) FROM m_treasury_batch_item WHERE batch_id = ?",
                    BigDecimal.class,
                    batchId)));
    if (!evaluation.permitted())
      throw refused(
          "limit.exceeded",
          "The batch cannot be submitted: " + String.join(", ", evaluation.reasons()) + ".");
    String policyReference = version.configuration().authorization().policyReference();
    var submitted =
        batches.move(
            batch,
            batch.processingStatus(),
            TreasuryAuthorizationStatus.PENDING_CHECKER,
            null,
            null,
            Map.of(
                "requirement", evaluation.requirement(),
                "reasons", evaluation.reasons(),
                "policy", policyReference));
    TreasuryJdbc.insert(
        jdbc,
        "INSERT INTO m_treasury_authorization(batch_id, batch_version, content_hash,"
            + " configuration_version, policy_reference, requirement, status, maker_id,"
            + " submitted_at) VALUES (?, ?, ?, ?, ?, ?, 'PENDING_CHECKER', ?, ?)",
        batchId,
        submitted.version(),
        batch.contentHash(),
        version.version(),
        policyReference,
        evaluation.requirement().name(),
        maker,
        TreasuryAccess.now());
    return get(batchId, false);
  }

  /**
   * Checker's decision. An approved batch over a limit still waits for the exception approver.
   *
   * @param contentHash content the checker reviewed
   * @param reason required to reject, and to approve anything beyond the standard requirement
   */
  @Transactional
  public TreasuryAuthorization decide(
      long batchId, String contentHash, boolean approve, String reason) {
    long checker = access.authorize(TreasuryAccess.APPROVE_BATCH);
    var batch = batches.get(batchId, true);
    var authorization =
        pending(batch, TreasuryAuthorizationStatus.PENDING_CHECKER, contentHash, approve);
    if (!approve || reason != null || authorization.requirement() != Requirement.STANDARD)
      TreasuryInput.reason(reason);
    requireIndependent(batch, authorization, checker);
    var next =
        !approve
            ? TreasuryAuthorizationStatus.REJECTED
            : authorization.requirement() == Requirement.EXCEPTION
                ? TreasuryAuthorizationStatus.PENDING_EXCEPTION
                : TreasuryAuthorizationStatus.AUTHORIZED;
    sign(
        "UPDATE m_treasury_authorization SET status = ?, checker_id = ?, checker_decision = ?,"
            + " checker_reason = ?, checked_at = ? WHERE id = ? AND status = 'PENDING_CHECKER'",
        authorization,
        next,
        checker,
        approve,
        reason);
    return conclude(batch, next, reason);
  }

  /** Decision of the exception approver, always with a reason. */
  @Transactional
  public TreasuryAuthorization decideException(
      long batchId, String contentHash, boolean approve, String reason) {
    long approver = access.authorize(TreasuryAccess.APPROVE_EXCEPTION);
    TreasuryInput.reason(reason);
    var batch = batches.get(batchId, true);
    var authorization =
        pending(batch, TreasuryAuthorizationStatus.PENDING_EXCEPTION, contentHash, approve);
    requireIndependent(batch, authorization, approver);
    var next =
        approve ? TreasuryAuthorizationStatus.AUTHORIZED : TreasuryAuthorizationStatus.REJECTED;
    sign(
        "UPDATE m_treasury_authorization SET status = ?, exception_approver_id = ?,"
            + " exception_decision = ?, exception_reason = ?, exception_decided_at = ? WHERE id = ?"
            + " AND status = 'PENDING_EXCEPTION'",
        authorization,
        next,
        approver,
        approve,
        reason);
    return conclude(batch, next, reason);
  }

  @Transactional(readOnly = true)
  public TreasuryAuthorization find(long batchId) {
    access.authorize(TreasuryAccess.READ);
    batches.get(batchId, false);
    return get(batchId, false);
  }

  /** A stale batch can still be rejected, but never approved. */
  private TreasuryAuthorization pending(
      TreasuryBatch batch,
      TreasuryAuthorizationStatus expected,
      String contentHash,
      boolean approve) {
    var authorization = get(batch.id(), true);
    if (authorization.status() != expected || batch.authorizationStatus() != expected)
      throw new TreasuryErrors.Conflict("The batch is not waiting for this decision.");
    if (!authorization.contentHash().equals(contentHash)
        || !batch.contentHash().equals(contentHash))
      throw new TreasuryErrors.Conflict("The reviewed content is not the submitted content.");
    if (approve) batches.requireCurrent(batch);
    return authorization;
  }

  private void requireIndependent(
      TreasuryBatch batch, TreasuryAuthorization authorization, long signer) {
    boolean involved =
        signer == authorization.makerId()
            || signer == batch.createdBy()
            || (authorization.checker() != null && authorization.checker().userId() == signer)
            || jdbc.queryForObject(
                    "SELECT COUNT(*) FROM m_treasury_batch_item i JOIN m_treasury_transaction t ON"
                        + " t.id = i.transaction_id JOIN m_treasury_audit_event e ON"
                        + " (e.resource_type = 'TRANSACTION' AND e.resource_id = t.id AND"
                        + " e.event_type IN ('TRANSACTION_RECORDED', 'TRANSACTION_CLASSIFIED')) OR"
                        + " (e.resource_type = 'ACCESSORY' AND e.resource_id = t.accessory_id AND"
                        + " e.event_type = 'ACCESSORY_GENERATED') WHERE i.batch_id = ? AND"
                        + " e.actor_id = ?",
                    Long.class,
                    batch.id(),
                    signer)
                > 0;
    if (!involved) return;
    audit.recordBlockedAttempt(
        JdbcTreasuryBatchStore.entry(batch, Type.ATTEMPT_BLOCKED)
            .reason("A user who took part in the batch tried to sign it.")
            .build());
    throw refused(
        "self.approval", "Each signature must come from a user who took no part in the batch.");
  }

  private void sign(
      String sql,
      TreasuryAuthorization authorization,
      TreasuryAuthorizationStatus next,
      long signer,
      boolean approve,
      String reason) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            sql,
            next.name(),
            signer,
            (approve ? Decision.APPROVED : Decision.REJECTED).name(),
            reason,
            TreasuryAccess.now(),
            authorization.id()));
  }

  /** A rejected batch leaves the process and releases its transactions for correction. */
  private TreasuryAuthorization conclude(
      TreasuryBatch batch, TreasuryAuthorizationStatus next, String reason) {
    batches.move(
        batch,
        next == TreasuryAuthorizationStatus.REJECTED
            ? TreasuryProcessingStatus.CANCELLED
            : batch.processingStatus(),
        next,
        null,
        reason,
        null);
    return get(batch.id(), false);
  }

  private TreasuryAuthorization get(long batchId, boolean lock) {
    List<TreasuryAuthorization> rows =
        jdbc.query(
            "SELECT * FROM m_treasury_authorization WHERE batch_id = ?"
                + (lock ? " FOR UPDATE" : ""),
            MAPPER,
            batchId);
    if (rows.isEmpty()) throw new TreasuryErrors.NotFound("authorization of batch", batchId);
    return rows.getFirst();
  }

  private static Signature signature(
      ResultSet rs, String user, String decision, String reason, String decidedAt)
      throws SQLException {
    Long id = TreasuryJdbc.nullableLong(rs, user);
    return id == null
        ? null
        : new Signature(
            id,
            Decision.valueOf(rs.getString(decision)),
            rs.getString(reason),
            TreasuryJdbc.instant(rs, decidedAt));
  }
}
