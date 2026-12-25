/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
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
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Collects the signatures of a batch. Every signer is a different person who took no part in
 * preparing its content, whatever their permissions, and signs one exact content hash. Signatures
 * never send anything: they only allow a file to be prepared.
 *
 * <p>The commands take an optional idempotency key. Repeating a command under the same key returns
 * the current state instead of a conflict, so a caller can safely retry after a lost answer.
 */
@Service
@RequiredArgsConstructor
public class TreasuryAuthorizationService {
  static final RowMapper<TreasuryAuthorization> MAPPER =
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
  private final TreasuryLimits limits;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /** What the limits say about a batch if it were submitted now. Nothing is reserved. */
  @Transactional(readOnly = true)
  public TreasuryLimitEvaluation evaluate(long batchId) {
    access.authorize(TreasuryAccess.READ);
    return limits.evaluate(
        configurations.requireEnabled().configuration(), batches.get(batchId, false));
  }

  @Transactional
  public TreasuryAuthorization submit(long batchId, long expectedVersion) {
    return submit(batchId, expectedVersion, null, null);
  }

  /**
   * Submits a draft for signature, with the signatures its limits require. From here until it is
   * rejected or cancelled the batch uses the limits of its business date.
   *
   * @param exceptionReason why a limit must be exceeded. Required then, and not recorded otherwise
   */
  @Transactional
  public TreasuryAuthorization submit(
      long batchId, long expectedVersion, String exceptionReason, String idempotencyKey) {
    long maker = access.authorize(TreasuryAccess.CREATE_BATCH);
    if (exceptionReason != null) TreasuryInput.reason("exceptionReason", exceptionReason);
    var batch = batches.get(batchId, true);
    String requestHash =
        TreasuryInput.fingerprint("SUBMIT", maker, expectedVersion, exceptionReason);
    if (audit.wasApplied(batchId, idempotencyKey, requestHash)) return get(batchId, false);
    TreasuryJdbc.requireVersion(batch.version(), expectedVersion);
    batches.requireCurrent(batch);
    var version = configurations.requireEnabled();
    long position = limits.nextPosition(batch);
    var evaluation = limits.evaluate(version.configuration(), batch);
    if (!evaluation.permitted()) throw blocked(batch, evaluation);
    boolean exception = evaluation.requirement() == Requirement.EXCEPTION;
    if (exception) TreasuryInput.reason("exceptionReason", exceptionReason);

    String policyReference = version.configuration().authorization().policyReference();
    var details = details(batch, evaluation.requirement(), policyReference, evaluation);
    details.put("reasons", evaluation.reasons());
    var submitted =
        batches.move(
            batch,
            batch.processingStatus(),
            TreasuryAuthorizationStatus.PENDING_CHECKER,
            null,
            exception ? exceptionReason : null,
            identified(details, idempotencyKey, requestHash));
    long id =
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
    limits.record(id, batch, position, evaluation, exception ? exceptionReason : null);
    return get(batchId, false);
  }

  @Transactional
  public TreasuryAuthorization decide(
      long batchId, String contentHash, boolean approve, String reason) {
    return decide(batchId, contentHash, approve, reason, null);
  }

  /**
   * Checker's decision. An approved batch over a limit still waits for the exception approver.
   *
   * @param contentHash content the checker reviewed
   * @param reason required to reject, and to approve anything beyond the standard requirement
   */
  @Transactional
  public TreasuryAuthorization decide(
      long batchId, String contentHash, boolean approve, String reason, String idempotencyKey) {
    long checker = access.authorize(TreasuryAccess.APPROVE_BATCH);
    var batch = batches.get(batchId, true);
    String requestHash = TreasuryInput.fingerprint("CHECK", checker, contentHash, approve, reason);
    if (audit.wasApplied(batchId, idempotencyKey, requestHash)) return get(batchId, false);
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
    return conclude(batch, authorization, next, reason, idempotencyKey, requestHash);
  }

  @Transactional
  public TreasuryAuthorization decideException(
      long batchId, String contentHash, boolean approve, String reason) {
    return decideException(batchId, contentHash, approve, reason, null);
  }

  /** Decision of the exception approver, always with a reason. */
  @Transactional
  public TreasuryAuthorization decideException(
      long batchId, String contentHash, boolean approve, String reason, String idempotencyKey) {
    long approver = access.authorize(TreasuryAccess.APPROVE_EXCEPTION);
    TreasuryInput.reason(reason);
    var batch = batches.get(batchId, true);
    String requestHash =
        TreasuryInput.fingerprint("EXCEPTION", approver, contentHash, approve, reason);
    if (audit.wasApplied(batchId, idempotencyKey, requestHash)) return get(batchId, false);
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
    return conclude(batch, authorization, next, reason, idempotencyKey, requestHash);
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
    if (approve) {
      batches.requireCurrent(batch);
      if (limits.recorded(batch.id()).isEmpty())
        throw refused(
            "limits.not.evaluated",
            "The batch was submitted without a limit evaluation; cancel it and create a new one.");
    }
    return authorization;
  }

  private void requireIndependent(
      TreasuryBatch batch, TreasuryAuthorization authorization, long signer) {
    boolean involved =
        signer == authorization.makerId()
            || signer == batch.createdBy()
            || (authorization.checker() != null && authorization.checker().userId() == signer)
            || !batches.preparedBy(signer, List.of(batch.id())).isEmpty();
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

  /** The refusal is kept, because a maker who tries to exceed a final limit must be visible. */
  private RuntimeException blocked(TreasuryBatch batch, TreasuryLimitEvaluation evaluation) {
    String reasons = String.join(", ", evaluation.reasons());
    boolean unavailable = evaluation.risk() == TreasuryRisk.UNAVAILABLE;
    audit.recordBlockedAttempt(
        JdbcTreasuryBatchStore.entry(batch, Type.ATTEMPT_BLOCKED)
            .reason(
                unavailable
                    ? "The batch was submitted without every limit configured."
                    : "The batch was submitted over a limit that cannot be overridden.")
            .details(
                Map.of(
                    "reasons", evaluation.reasons(),
                    "configurationVersion", batch.configurationVersion(),
                    "amount", batch.totalAmount(),
                    "currency", batch.currencyCode()))
            .build());
    return refused(
        unavailable ? "limit.not.configured" : "limit.exceeded",
        "The batch cannot be submitted: " + reasons + ".");
  }

  /** A rejected batch leaves the process and releases its transactions for correction. */
  private TreasuryAuthorization conclude(
      TreasuryBatch batch,
      TreasuryAuthorization authorization,
      TreasuryAuthorizationStatus next,
      String reason,
      String idempotencyKey,
      String requestHash) {
    var evaluation =
        limits.recorded(batch.id()).map(TreasuryLimits.Recorded::evaluation).orElse(null);
    batches.move(
        batch,
        next == TreasuryAuthorizationStatus.REJECTED
            ? TreasuryProcessingStatus.CANCELLED
            : batch.processingStatus(),
        next,
        null,
        reason,
        identified(
            details(
                batch, authorization.requirement(), authorization.policyReference(), evaluation),
            idempotencyKey,
            requestHash));
    return get(batch.id(), false);
  }

  /** What a signature referred to, so that the history can be read on its own. */
  private static Map<String, Object> details(
      TreasuryBatch batch,
      Requirement requirement,
      String policyReference,
      TreasuryLimitEvaluation evaluation) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("batchVersion", batch.version());
    details.put("configurationVersion", batch.configurationVersion());
    details.put("policy", policyReference);
    details.put("requirement", requirement);
    details.put("risk", evaluation == null ? null : evaluation.risk());
    details.put("amount", batch.totalAmount());
    details.put("currency", batch.currencyCode());
    return details;
  }

  private static Map<String, Object> identified(
      Map<String, Object> details, String idempotencyKey, String requestHash) {
    if (idempotencyKey != null) {
      details.put(TreasuryAuditTrail.KEY, idempotencyKey);
      details.put(TreasuryAuditTrail.REQUEST_HASH, requestHash);
    }
    return details;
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
