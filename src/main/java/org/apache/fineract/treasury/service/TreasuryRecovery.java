/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.banorte.TreasuryBatches;
import org.apache.fineract.treasury.banorte.TreasuryBatches.HandOff;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryIssues.Row;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decisions of a person on what the jobs could not finish.
 *
 * <p>Nobody can send a file or an STP order again from here. A movement that was given up or lost
 * needs a new batch with new signatures, and only after it is certain that the bank, or STP, does
 * not have the first one.
 */
@Service
@RequiredArgsConstructor
public class TreasuryRecovery {
  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryBatches handOffs;
  private final TreasuryResponses responses;
  private final StpDispatch orders;
  private final StpTransactionStatusService statuses;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /**
   * Lets the next run try again, once the cause was corrected. That run applies every rule anew:
   * signatures, limits, layout and keys.
   */
  @Transactional
  public void retry(long id, long expectedVersion, String reason) {
    access.authorizeInstitution(TreasuryAccess.RECOVER_PROCESSING);
    TreasuryInput.reason(reason);
    var issue = lock(id, expectedVersion);
    if (!issue.isRetryable())
      throw refused(
          "issue.not.retryable",
          "Trying again cannot solve " + issue.errorCode() + "; it needs another resolution.");
    if (issue.kind() == IssueKind.BATCH) {
      var batch = batches.get(issue.batchId(), true);
      if (batch.authorizationStatus() != TreasuryAuthorizationStatus.AUTHORIZED
          || batch.processingStatus() != TreasuryProcessingStatus.DRAFT)
        throw new TreasuryErrors.Conflict("The batch is no longer waiting to be sent.");
      batches.requireCurrent(batch);
    }
    var now = steps.utc();
    jdbc.update(
        "UPDATE m_treasury_processing_issue SET status = 'WAITING', attempts = 0, next_attempt_at ="
            + " ?, updated_at = ?, version = version + 1 WHERE id = ?",
        now,
        now,
        id);
    audit.record(entry(issue, Type.RETRY_REQUESTED).to(IssueStatus.WAITING).reason(reason).build());
  }

  /**
   * Closes an issue with a person's decision, which is all that an unknown outcome can end with.
   */
  @Transactional
  public void close(long id, long expectedVersion, Resolution resolution, String reason) {
    long actor = access.authorizeInstitution(TreasuryAccess.RECOVER_PROCESSING);
    TreasuryInput.required("resolution", resolution);
    TreasuryInput.reason(reason);
    var issue = lock(id, expectedVersion);
    switch (resolution) {
      case REVIEWED -> {
        if (issue.isUnknownOutcome())
          throw refused(
              "outcome.unknown",
              issue.kind() == IssueKind.FILE
                  ? "State what the bank confirmed about the file of this batch."
                  : "State what STP confirmed about this order.");
      }
      case ANSWER_APPLIED -> {
        switch (issue.kind()) {
          case RECORD -> responses.applyReviewed(issue.resourceId(), reason);
          case STP_EVENT -> statuses.applyReviewed(issue.resourceId(), reason);
          default -> throw notApplicable(resolution);
        }
      }
      case BANK_HAS_FILE, BANK_NEVER_HAD_FILE -> {
        if (issue.kind() != IssueKind.FILE || !issue.isUnknownOutcome())
          throw notApplicable(resolution);
        var batch = batches.get(issue.batchId(), true);
        if (batch.processingStatus() != TreasuryProcessingStatus.UNCERTAIN)
          throw new TreasuryErrors.Conflict("The outcome of this batch is already known.");
        requireIndependent(batch, actor);
        handOffs.handOffFinished(
            batch.internalReference(),
            resolution == Resolution.BANK_HAS_FILE ? HandOff.PUBLISHED : HandOff.NOT_PUBLISHED);
      }
      case STP_HAS_ORDER, STP_NEVER_HAD_ORDER -> {
        if (issue.kind() != IssueKind.STP_ORDER) throw notApplicable(resolution);
        // Not locked: the agent locks an order before its batch, and who prepared it never changes.
        requireIndependent(batches.get(issue.batchId(), false), actor);
        orders.settle(issue.resourceId(), resolution == Resolution.STP_HAS_ORDER, reason);
      }
      case SUPERSEDED -> throw notApplicable(resolution);
    }
    var now = steps.utc();
    jdbc.update(
        "UPDATE m_treasury_processing_issue SET status = 'CLOSED', resolution = ?, reason = ?,"
            + " next_attempt_at = NULL, closed_by = ?, closed_at = ?, updated_at = ?, version ="
            + " version + 1 WHERE id = ?",
        resolution.name(),
        reason,
        actor,
        now,
        now,
        id);
    audit.record(
        entry(issue, Type.ISSUE_CLOSED)
            .to(IssueStatus.CLOSED)
            .reason(reason)
            .details(Map.of("code", issue.errorCode(), "resolution", resolution))
            .build());
  }

  /**
   * Whoever prepared the payments cannot be the one who declares them unsent, because that lets
   * them be paid again.
   */
  private void requireIndependent(TreasuryBatch batch, long actor) {
    if (!batches.preparedBy(actor, List.of(batch.id())).isEmpty()
        || !jdbc.queryForList(
                "SELECT id FROM m_treasury_authorization WHERE batch_id = ? AND maker_id = ?",
                Long.class,
                batch.id(),
                actor)
            .isEmpty()) {
      audit.recordBlockedAttempt(
          JdbcTreasuryBatchStore.entry(batch, Type.ATTEMPT_BLOCKED)
              .reason("A user who took part in the batch tried to settle its unknown outcome.")
              .build());
      throw refused(
          "self.approval", "The outcome must be settled by a user who took no part in the batch.");
    }
  }

  private Row lock(long id, long expectedVersion) {
    var issue =
        jdbc
            .query(
                "SELECT * FROM m_treasury_processing_issue WHERE id = ? FOR UPDATE",
                TreasuryIssues.MAPPER,
                id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new TreasuryErrors.NotFound("processing issue", id));
    TreasuryJdbc.requireVersion(issue.version(), expectedVersion);
    if (issue.status() == IssueStatus.CLOSED)
      throw refused("issue.closed", "The issue is already closed.");
    return issue;
  }

  private static RuntimeException notApplicable(Resolution resolution) {
    return refused(
        "resolution.not.applicable", resolution + " is not a resolution for this issue.");
  }

  private static Entry.EntryBuilder entry(Row issue, Type type) {
    return Entry.builder()
        .type(type)
        .resource(Resource.ISSUE)
        .resourceId(issue.id())
        .reference(issue.kind() + "-" + issue.resourceId())
        .from(issue.status());
  }
}
