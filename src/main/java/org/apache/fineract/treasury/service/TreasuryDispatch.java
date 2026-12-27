/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.file.H2hFile;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.service.TreasuryExchange.Connection;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hands authorized batches to the file exchange and collects the bank's files from it. The exchange
 * checks signatures, content, layout and keys again, writes at most one file per batch for ever,
 * and resumes the ones that were interrupted. A published file says nothing about its payments.
 */
@Component
@RequiredArgsConstructor
class TreasuryDispatch {
  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryIssues issues;
  private final JdbcTemplate jdbc;

  record Candidate(long id, String reference, String serviceCode, int transactions) {}

  void send(TreasuryRun run, Connection exchange) {
    for (var file : exchange.outbound().resume(exchange.profile())) {
      run.retries++;
      sent(run, candidate(file.batchReference()), file);
    }
    var candidates = candidates(run, TreasuryChannel.BANORTE);
    run.batchesDiscovered += candidates.size();
    for (var batch : candidates) {
      steps.commit(
          () -> {
            runs.beat(run);
            return null;
          });
      try {
        var file = exchange.outbound().send(exchange.profile(), batch.reference(), "run-" + run.id);
        sent(run, batch, file);
      } catch (H2hException e) {
        refused(run, batch, e, TreasuryIssues.isTransient(e.error()));
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        // One batch must not stop the others.
        refused(run, batch, e, true);
      }
    }
  }

  void collect(TreasuryRun run, Connection exchange) {
    for (long id : issues.dueFiles()) {
      run.retries++;
      try {
        received(run, exchange.inbound().reprocess(exchange.profile(), id), true);
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        String code = TreasuryRuns.code(e);
        boolean again = issues.raise(run, IssueKind.FILE, id, null, id, code, true);
        runs.report(run, Stage.INBOUND, result(again), new Subject(null, null, id), 0, code);
      }
    }
    for (var file : exchange.inbound().collect(exchange.profile())) received(run, file, false);
  }

  /**
   * Batches of a channel with every signature for this day and configuration, that did not start to
   * leave yet. A batch of the daily preparation leaves at the daily transmission time; any other
   * one in the next run.
   */
  List<Candidate> candidates(TreasuryRun run, TreasuryChannel channel) {
    var daily = run.configuration().dailyBatch();
    boolean beforeTransmission =
        daily.transmissionTime() != null && steps.now().isBefore(run.at(daily.transmissionTime()));
    return jdbc.query(
        "SELECT b.id, b.internal_reference, b.service_code, b.transaction_count FROM"
            + " m_treasury_batch b LEFT JOIN m_treasury_processing_issue i ON i.kind = 'BATCH' AND"
            + " i.resource_id = b.id WHERE"
            + TreasuryProcessingMonitor.AWAITING_TRANSMISSION
            + " AND b.channel = ? AND b.business_date = ? AND b.configuration_version = ? AND NOT"
            + " EXISTS (SELECT 1"
            + " FROM m_banorte_h2h_file f WHERE f.batch_reference = b.internal_reference) AND (i.id"
            + " IS NULL OR (i.status = 'WAITING' AND i.next_attempt_at <= ?))"
            + (beforeTransmission
                ? " AND NOT EXISTS (SELECT 1 FROM m_treasury_daily_batch d WHERE d.batch_id = b.id)"
                : "")
            + " ORDER BY b.id LIMIT ?",
        (rs, row) ->
            new Candidate(
                rs.getLong("id"),
                rs.getString("internal_reference"),
                rs.getString("service_code"),
                rs.getInt("transaction_count")),
        channel.name(),
        run.businessDate,
        run.version.version(),
        steps.utc(),
        settings.batchesPerRun());
  }

  private Candidate candidate(String reference) {
    return jdbc.queryForObject(
        "SELECT id, service_code, transaction_count FROM m_treasury_batch WHERE internal_reference"
            + " = ?",
        (rs, row) ->
            new Candidate(
                rs.getLong("id"),
                reference,
                rs.getString("service_code"),
                rs.getInt("transaction_count")),
        reference);
  }

  private void sent(TreasuryRun run, Candidate batch, H2hFile file) {
    var result =
        switch (file.status()) {
          case PUBLISHED -> Result.SUCCEEDED;
          case OUTCOME_UNKNOWN -> Result.REVIEW_REQUIRED;
          case FAILED -> Result.FAILED;
          default -> Result.RETRY_SCHEDULED;
        };
    if (result == Result.SUCCEEDED) {
      run.batchesProcessed++;
      run.transactionsProcessed += batch.transactions();
    }
    String code =
        file.error() != null
            ? file.error().name()
            : result == Result.SUCCEEDED ? null : file.status().name();
    runs.report(
        run,
        Stage.OUTBOUND,
        result,
        new Subject(batch.serviceCode(), batch.id(), file.id()),
        batch.transactions(),
        code);
  }

  /** Nothing of the batch left, so only its own issue keeps the pace of the next attempts. */
  void refused(TreasuryRun run, Candidate batch, RuntimeException e, boolean passes) {
    String code = TreasuryRuns.code(e);
    boolean again = issues.raise(run, IssueKind.BATCH, batch.id(), batch.id(), null, code, passes);
    runs.report(
        run,
        Stage.OUTBOUND,
        result(again),
        new Subject(batch.serviceCode(), batch.id(), null),
        batch.transactions(),
        code);
  }

  private void received(TreasuryRun run, H2hFile file, boolean repeated) {
    var subject = new Subject(file.serviceCode(), null, file.id());
    int records = file.recordCount() == null ? 0 : file.recordCount();
    if (file.error() == null) {
      runs.report(run, Stage.INBOUND, Result.SUCCEEDED, subject, records, null);
      return;
    }
    // A new file gets its issue when the run looks for stopped files; a repeated one has it.
    boolean passes = TreasuryIssues.isTransient(file.error());
    if (repeated)
      passes =
          issues.raise(
              run, IssueKind.FILE, file.id(), null, file.id(), file.error().name(), passes);
    runs.report(run, Stage.INBOUND, result(passes), subject, records, file.error().name());
  }

  private static Result result(boolean again) {
    return again ? Result.RETRY_SCHEDULED : Result.REVIEW_REQUIRED;
  }
}
