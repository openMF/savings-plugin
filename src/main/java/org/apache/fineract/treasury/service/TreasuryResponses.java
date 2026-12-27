/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.treasury.banorte.file.ResponseRecord.Outcome;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.Meaning;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Carries the bank's answers, which the exchange stored record by record, to the movements they
 * belong to. Each answer is applied once, together with its checkpoint. Only what a layout defines
 * and the exchange matched is applied; anything doubtful is left to a person, and nothing here
 * settles a payment or posts an entry.
 */
@Component
@RequiredArgsConstructor
class TreasuryResponses {
  private static final int PAGE = 200;

  /** Statements and proofs answer no file of ours, so their records are kept for reconciliation. */
  private static final Set<ResponseFamily> STATEMENTS =
      EnumSet.of(ResponseFamily.SYM, ResponseFamily.MT942, ResponseFamily.CEP);

  private static final String SELECT =
      "SELECT r.*, f.family, b.id AS batch_id, i.transaction_id, i.processing_status FROM"
          + " m_banorte_h2h_response_record r JOIN m_banorte_h2h_file f ON f.id = r.file_id LEFT"
          + " JOIN m_treasury_batch b ON b.internal_reference = r.batch_reference LEFT JOIN"
          + " m_treasury_transaction t ON t.internal_reference = r.internal_reference LEFT JOIN"
          + " m_treasury_batch_item i ON i.batch_id = b.id AND i.transaction_id = t.id";

  private static final RowMapper<Answer> MAPPER =
      (rs, row) ->
          new Answer(
              rs.getLong("id"),
              rs.getLong("file_id"),
              rs.getInt("line_number"),
              TreasuryJdbc.nullableEnum(ResponseFamily.class, rs.getString("family")),
              TreasuryJdbc.nullableLong(rs, "batch_id"),
              TreasuryJdbc.nullableLong(rs, "transaction_id"),
              rs.getString("external_reference"),
              rs.getString("result_code"),
              Meaning.valueOf(rs.getString("meaning")),
              Outcome.valueOf(rs.getString("outcome")),
              TreasuryJdbc.nullableEnum(
                  TreasuryProcessingStatus.class, rs.getString("processing_status")));

  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryIssues issues;
  private final JdbcTreasuryBatchStore batches;
  private final JdbcTemplate jdbc;

  /**
   * @param current status of the movement in the batch, or null when it is not one of ours
   */
  record Answer(
      long id,
      long fileId,
      int line,
      ResponseFamily family,
      Long batchId,
      Long transactionId,
      String externalReference,
      String resultCode,
      Meaning meaning,
      Outcome outcome,
      TreasuryProcessingStatus current) {}

  enum Effect {
    APPLIED,
    /** The bank is still working on it, or said what was already known. */
    UNCHANGED,
    DUPLICATE,
    /** Older news than what is already recorded. */
    SUPERSEDED,
    /** Kept for matching against statements, which is separate work. */
    RECONCILIATION,
    REVIEW
  }

  /**
   * @param next status to record; only for {@link Effect#APPLIED}
   * @param code why a person must look at it; only for {@link Effect#REVIEW}
   */
  record Decision(Effect effect, TreasuryProcessingStatus next, String code) {
    private static Decision of(Effect effect) {
      return new Decision(effect, null, null);
    }

    static Decision review(String code) {
      return new Decision(Effect.REVIEW, null, code);
    }
  }

  static Decision decide(Answer answer) {
    return switch (answer.outcome()) {
      case DUPLICATE -> Decision.of(Effect.DUPLICATE);
      case MISMATCHED -> Decision.review("AMOUNT_MISMATCH");
      case UNMATCHED ->
          STATEMENTS.contains(answer.family())
              ? Decision.of(Effect.RECONCILIATION)
              : Decision.review("REFERENCE_UNMATCHED");
      case MATCHED ->
          switch (answer.meaning()) {
            case IN_PROCESS -> Decision.of(Effect.UNCHANGED);
            // What the bank does with a cancelled payment is not documented.
            case CANCELLED -> Decision.review("CANCELLED_BY_BANK");
            case UNRECOGNIZED -> Decision.review("RESULT_CODE_UNKNOWN");
            case ACKNOWLEDGED -> decide(answer, TreasuryProcessingStatus.ACKNOWLEDGED);
            case APPLIED -> decide(answer, TreasuryProcessingStatus.ACCEPTED);
            case REJECTED -> decide(answer, TreasuryProcessingStatus.REJECTED);
          };
    };
  }

  private static Decision decide(Answer answer, TreasuryProcessingStatus next) {
    return decide(answer.current(), answer.resultCode(), next);
  }

  /**
   * What an answer changes, by the same rule for every channel.
   *
   * @param current status of the movement in its batch, or null when it is not one of ours
   * @param next what the answer says
   */
  static Decision decide(
      TreasuryProcessingStatus current, String resultCode, TreasuryProcessingStatus next) {
    if (current == null) return Decision.review("REFERENCE_UNMATCHED");
    if (current == next) return Decision.of(Effect.UNCHANGED);
    if (resultCode == null) return Decision.review("RESULT_CODE_MISSING");
    boolean answered =
        current == TreasuryProcessingStatus.ACCEPTED
            || current == TreasuryProcessingStatus.SETTLED
            || current == TreasuryProcessingStatus.REJECTED;
    if (answered && next == TreasuryProcessingStatus.ACKNOWLEDGED
        || current == TreasuryProcessingStatus.SETTLED && next == TreasuryProcessingStatus.ACCEPTED)
      return Decision.of(Effect.SUPERSEDED);
    // Answers can arrive in any order, so a rejection after an acceptance may be the older news.
    // Applying it would allow a second payment.
    if (answered || !current.canTransitionTo(next, TreasuryExecutionMode.HOST_TO_HOST))
      return Decision.review("ANSWER_CONTRADICTS_STATUS");
    return new Decision(Effect.APPLIED, next, null);
  }

  /** Applies the answers nobody applied yet, file by file and in file order. */
  void apply(TreasuryRun run) {
    int left = settings.answersPerRun();
    // The last line is written last, so a file with that checkpoint is finished.
    var files =
        jdbc.queryForList(
            "SELECT f.id FROM m_banorte_h2h_file f WHERE f.direction = 'INBOUND' AND f.status ="
                + " 'ARCHIVED' AND f.record_count > 0 AND NOT EXISTS (SELECT 1 FROM"
                + " m_treasury_response_application a WHERE a.file_id = f.id AND a.line_number ="
                + " f.record_count) ORDER BY f.id",
            Long.class);
    for (long file : files) {
      if (left <= 0) return;
      left -= apply(run, file, left);
    }
  }

  private int apply(TreasuryRun run, long file, int limit) {
    int done = 0;
    int applied = 0;
    int doubtful = 0;
    String problem = null;
    try {
      while (done < limit) {
        var page =
            jdbc.query(
                SELECT
                    + " WHERE r.file_id = ? AND r.line_number > (SELECT COALESCE(MAX(a.line_number),"
                    + " 0) FROM m_treasury_response_application a WHERE a.file_id = ?) ORDER BY"
                    + " r.line_number LIMIT ?",
                MAPPER,
                file,
                file,
                Math.min(PAGE, limit - done));
        if (page.isEmpty()) break;
        for (var answer : page) {
          var decision = apply(run, answer);
          done++;
          if (decision.effect() == Effect.REVIEW) doubtful++;
          if (decision.effect() == Effect.APPLIED) {
            applied++;
            run.transactionsProcessed++;
            if (decision.next() == TreasuryProcessingStatus.REJECTED) run.itemsRejected++;
          }
        }
      }
    } catch (TreasuryRuns.Displaced e) {
      throw e;
    } catch (RuntimeException e) {
      // The next run continues with this answer.
      problem = TreasuryRuns.code(e);
    }
    runs.report(
        run,
        Stage.RESPONSES,
        problem != null
            ? Result.RETRY_SCHEDULED
            : doubtful > 0 ? Result.REVIEW_REQUIRED : Result.SUCCEEDED,
        new Subject(null, null, file),
        applied,
        problem != null ? problem : doubtful > 0 ? "ANSWERS_NEED_REVIEW" : null);
    return done;
  }

  private Decision apply(TreasuryRun run, Answer read) {
    try {
      return steps.commit(
          () -> {
            // Read again, because an earlier line of the same file may concern the same movement.
            var answer = find(read.id());
            var decision = decide(answer);
            if (decision.effect() == Effect.APPLIED) record(answer, decision.next(), null);
            return checkpoint(run, answer, decision);
          });
    } catch (GeneralPlatformDomainRuleException
        | PlatformApiDataValidationException
        | AbstractPlatformResourceNotFoundException e) {
      // The domain refuses this answer, today and tomorrow. It must not block the ones after it.
      return steps.commit(() -> checkpoint(run, read, Decision.review("ANSWER_NOT_ACCEPTED")));
    }
  }

  private Decision checkpoint(TreasuryRun run, Answer answer, Decision decision) {
    runs.beat(run);
    jdbc.update(
        "INSERT INTO m_treasury_response_application(record_id, file_id, line_number, batch_id,"
            + " transaction_id, result, reason_code, execution_id, applied_at) VALUES (?, ?, ?, ?,"
            + " ?, ?, ?, ?, ?)",
        answer.id(),
        answer.fileId(),
        answer.line(),
        answer.batchId(),
        answer.transactionId(),
        decision.effect().name(),
        decision.code(),
        run.id,
        steps.utc());
    if (decision.effect() == Effect.REVIEW)
      issues.raise(
          run,
          IssueKind.RECORD,
          answer.id(),
          answer.batchId(),
          answer.fileId(),
          decision.code(),
          false);
    return decision;
  }

  /** Applies an answer that a person confirmed. The lifecycle of the movement still decides. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void applyReviewed(long recordId, String reason) {
    var answer = find(recordId);
    var next =
        switch (answer.meaning()) {
          case ACKNOWLEDGED -> TreasuryProcessingStatus.ACKNOWLEDGED;
          case APPLIED -> TreasuryProcessingStatus.ACCEPTED;
          case REJECTED -> TreasuryProcessingStatus.REJECTED;
          case IN_PROCESS, CANCELLED, UNRECOGNIZED -> null;
        };
    if (next == null || answer.outcome() != Outcome.MATCHED || answer.current() == null)
      throw refused(
          "answer.not.applicable",
          "Only a defined answer that matches one of our movements can be applied.");
    record(answer, next, reason);
  }

  private void record(Answer answer, TreasuryProcessingStatus next, String reason) {
    batches.recordItemResult(
        answer.batchId(),
        answer.transactionId(),
        new ItemResult(
            next,
            answer.externalReference(),
            answer.resultCode(),
            reason == null && next == TreasuryProcessingStatus.REJECTED
                ? "The bank rejected the operation."
                : reason));
    acknowledge(answer.batchId());
  }

  /**
   * A batch follows its lines by itself once each has a final answer. This is the step before: the
   * bank has answered for all of them, so it has the batch.
   */
  private void acknowledge(long batchId) {
    var batch = batches.get(batchId, true);
    if (batch
            .processingStatus()
            .canTransitionTo(
                TreasuryProcessingStatus.ACKNOWLEDGED, TreasuryExecutionMode.HOST_TO_HOST)
        && jdbc.queryForList(
                "SELECT id FROM m_treasury_batch_item WHERE batch_id = ? AND processing_status IN"
                    + " ('TRANSMITTED', 'UNCERTAIN') LIMIT 1",
                Long.class,
                batchId)
            .isEmpty())
      batches.advance(batchId, batch.version(), TreasuryProcessingStatus.ACKNOWLEDGED, null, null);
  }

  private Answer find(long recordId) {
    List<Answer> found = jdbc.query(SELECT + " WHERE r.id = ?", MAPPER, recordId);
    return found.stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("bank answer", recordId));
  }
}
