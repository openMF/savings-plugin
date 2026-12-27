/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * What the jobs could not finish. A cause that can pass by itself is tried again a limited number
 * of times; everything else, and whatever keeps failing, waits for a person ({@link
 * TreasuryRecovery}).
 */
@Component
@RequiredArgsConstructor
class TreasuryIssues {
  /**
   * Causes that pass without a decision. Missing layouts, wrong keys or unsafe folders do not: they
   * need somebody to correct them first.
   */
  private static final Set<H2hError> TRANSIENT =
      EnumSet.of(H2hError.TREASURY_UNAVAILABLE, H2hError.KEY_UNAVAILABLE, H2hError.STORAGE_FAILED);

  static final String UNKNOWN_OUTCOME = "OUTCOME_UNKNOWN";

  static final RowMapper<Row> MAPPER =
      (rs, row) ->
          new Row(
              rs.getLong("id"),
              IssueKind.valueOf(rs.getString("kind")),
              rs.getLong("resource_id"),
              TreasuryJdbc.nullableLong(rs, "batch_id"),
              TreasuryJdbc.nullableLong(rs, "file_id"),
              rs.getString("error_code"),
              IssueStatus.valueOf(rs.getString("status")),
              rs.getInt("attempts"),
              rs.getLong("version"));

  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final JdbcTemplate jdbc;

  record Row(
      long id,
      IssueKind kind,
      long resourceId,
      Long batchId,
      Long fileId,
      String errorCode,
      IssueStatus status,
      int attempts,
      long version) {

    boolean isUnknownOutcome() {
      return (kind == IssueKind.FILE || kind == IssueKind.STP_ORDER)
          && UNKNOWN_OUTCOME.equals(errorCode);
    }

    boolean isRetryable() {
      return TreasuryIssues.isRetryable(kind, batchId, errorCode);
    }
  }

  static boolean isTransient(H2hError error) {
    return TRANSIENT.contains(error);
  }

  /**
   * Whether the same thing may be tried again once its cause was corrected. A payment file or an
   * STP order never is: a movement that did not leave needs a new batch with new signatures.
   */
  static boolean isRetryable(IssueKind kind, Long batchId, String errorCode) {
    return switch (kind) {
      case BATCH -> true;
      case FILE ->
          batchId == null
              && Arrays.stream(H2hError.values())
                  .anyMatch(error -> error.name().equals(errorCode) && error.isRecoverable());
      case RECORD, STP_ORDER -> false;
      case STP_EVENT -> StpInboundTransactionService.CORRECTABLE.contains(errorCode);
    };
  }

  /** Records a failure, and returns whether it will be tried again without a person. */
  boolean raise(
      TreasuryRun run,
      IssueKind kind,
      long resourceId,
      Long batchId,
      Long fileId,
      String errorCode,
      boolean passes) {
    return steps.commit(
        () -> {
          var earlier =
              jdbc.query(
                  "SELECT * FROM m_treasury_processing_issue WHERE kind = ? AND resource_id = ? FOR"
                      + " UPDATE",
                  MAPPER,
                  kind.name(),
                  resourceId);
          int attempts = earlier.isEmpty() ? 1 : earlier.getFirst().attempts() + 1;
          boolean again = passes && attempts < settings.maximumAttempts();
          var status = again ? IssueStatus.WAITING : IssueStatus.OPEN;
          var now = steps.now();
          var next = again ? TreasurySteps.utc(now.plus(settings.delayAfter(attempts))) : null;
          if (earlier.isEmpty())
            TreasuryJdbc.insert(
                jdbc,
                "INSERT INTO m_treasury_processing_issue(kind, resource_id, batch_id, file_id,"
                    + " error_code, status, attempts, next_attempt_at, execution_id, created_at,"
                    + " updated_at, version) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)",
                kind.name(),
                resourceId,
                batchId,
                fileId,
                errorCode,
                status.name(),
                attempts,
                next,
                run.id,
                TreasurySteps.utc(now),
                TreasurySteps.utc(now));
          else
            jdbc.update(
                "UPDATE m_treasury_processing_issue SET error_code = ?, status = ?, attempts = ?,"
                    + " next_attempt_at = ?, execution_id = ?, updated_at = ?, resolution = NULL,"
                    + " reason = NULL, closed_by = NULL, closed_at = NULL, version = version + 1"
                    + " WHERE id = ?",
                errorCode,
                status.name(),
                attempts,
                next,
                run.id,
                TreasurySteps.utc(now),
                earlier.getFirst().id());
          return again;
        });
  }

  /**
   * Finds files and orders that stopped, whichever run or interruption left them so, and closes
   * what ended by itself: a file the bank answered, or a batch that was withdrawn.
   */
  void refresh(TreasuryRun run) {
    var stopped =
        jdbc.queryForList(
            "SELECT f.id, f.status, f.error_code, b.id AS batch_id FROM m_banorte_h2h_file f LEFT"
                + " JOIN m_treasury_batch b ON b.internal_reference = f.batch_reference WHERE"
                + " f.status IN ('FAILED', 'OUTCOME_UNKNOWN', 'QUARANTINED') AND NOT EXISTS (SELECT"
                + " 1 FROM m_treasury_processing_issue i WHERE i.kind = 'FILE' AND i.resource_id ="
                + " f.id) ORDER BY f.id");
    for (var file : stopped) {
      long id = ((Number) file.get("id")).longValue();
      var batch = (Number) file.get("batch_id");
      String error = (String) file.get("error_code");
      raise(
          run,
          IssueKind.FILE,
          id,
          batch == null ? null : batch.longValue(),
          id,
          error == null ? (String) file.get("status") : error,
          "QUARANTINED".equals(file.get("status")) && isTransient(H2hError.valueOf(error)));
    }
    raiseStp(
        run,
        IssueKind.STP_ORDER,
        "SELECT o.id, o.batch_id, '"
            + UNKNOWN_OUTCOME
            + "' AS code FROM m_treasury_stp_order o WHERE o.status = 'UNKNOWN' AND NOT EXISTS"
            + " (SELECT 1 FROM m_treasury_processing_issue i WHERE i.kind = 'STP_ORDER' AND"
            + " i.resource_id = o.id) ORDER BY o.id");
    // An event that gets another reason after its issue was closed needs a person again.
    raiseStp(
        run,
        IssueKind.STP_EVENT,
        "SELECT e.id, o.batch_id, e.reason_code AS code FROM m_treasury_stp_event e LEFT JOIN"
            + " m_treasury_stp_order o ON o.id = e.order_id WHERE e.status = 'REVIEW' AND NOT"
            + " EXISTS (SELECT 1 FROM m_treasury_processing_issue i WHERE i.kind = 'STP_EVENT' AND"
            + " i.resource_id = e.id AND i.error_code = e.reason_code) ORDER BY e.id");
    var now = steps.utc();
    jdbc.update(
        "UPDATE m_treasury_processing_issue SET status = 'CLOSED', resolution = 'SUPERSEDED',"
            + " next_attempt_at = NULL, closed_at = ?, updated_at = ?, version = version + 1 WHERE"
            + " status <> 'CLOSED' AND ((kind = 'FILE' AND (EXISTS (SELECT 1 FROM"
            + " m_banorte_h2h_file f WHERE f.id = resource_id AND f.status IN ('PUBLISHED',"
            + " 'ARCHIVED')) OR EXISTS (SELECT 1 FROM m_treasury_batch b WHERE b.id = batch_id AND"
            + " b.processing_status = 'CANCELLED'))) OR (kind = 'BATCH' AND EXISTS (SELECT 1 FROM"
            + " m_treasury_batch b WHERE b.id = batch_id AND b.processing_status NOT IN ('DRAFT',"
            + " 'READY_FOR_TRANSMISSION'))) OR (kind = 'STP_ORDER' AND EXISTS (SELECT 1 FROM"
            + " m_treasury_stp_order o WHERE o.id = resource_id AND o.status <> 'UNKNOWN')) OR"
            + " (kind = 'STP_EVENT' AND EXISTS (SELECT 1 FROM m_treasury_stp_event e WHERE e.id ="
            + " resource_id AND e.status <> 'REVIEW')))",
        now,
        now);
  }

  private void raiseStp(TreasuryRun run, IssueKind kind, String query) {
    for (var found : jdbc.queryForList(query)) {
      var batch = (Number) found.get("batch_id");
      raise(
          run,
          kind,
          ((Number) found.get("id")).longValue(),
          batch == null ? null : batch.longValue(),
          null,
          (String) found.get("code"),
          false);
    }
  }

  /** Quarantined files whose next attempt is due. */
  List<Long> dueFiles() {
    return jdbc.queryForList(
        "SELECT resource_id FROM m_treasury_processing_issue WHERE kind = 'FILE' AND status ="
            + " 'WAITING' AND next_attempt_at <= ? ORDER BY id",
        Long.class,
        steps.utc());
  }
}
