/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Service;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Builds the batches of a day: per contracted service, which fixes the group of money, the currency
 * and the account, everything that was ready at the cutoff. Later payments wait for the next day.
 *
 * <p>The batches are drafts. A person still submits each one and others sign it. A service gets one
 * batch however large it is, because cutting it would bring the parts below limits that the whole
 * exceeds. Only the technical maximum of a batch splits it.
 *
 * <p>What was ready at the cutoff does not change afterwards, so repeating this finds only what an
 * interrupted run left behind. A batch that is withdrawn or rejected is not built again that day.
 */
@Component
@RequiredArgsConstructor
class TreasuryDailyPreparation {
  static final String AMBIGUOUS = "SERVICE_AMBIGUOUS";

  /** Payments nobody batched. Classification and eligibility are checked again when batching. */
  private static final String WAITING =
      " FROM m_treasury_transaction t WHERE t.processing_status = 'DRAFT' AND"
          + " t.authorization_status = 'UNSUBMITTED' AND t.execution_mode <> 'EXTERNAL' AND"
          + " t.channel = ? AND t.classification = ? AND t.currency_code = ? AND"
          + " t.source_account_reference = ? AND t.business_date <= ? AND NOT EXISTS (SELECT 1"
          + " FROM m_treasury_batch_item i WHERE i.active_transaction_id = t.id) AND"
          + " t.transaction_type IN (";

  private final TreasurySteps steps;
  private final TreasuryRuns runs;
  private final JdbcTreasuryBatchStore batches;
  private final JdbcTemplate jdbc;

  /** Whether the daily batch is enabled and its cutoff on the given date has passed. */
  boolean isDue(TreasuryConfiguration configuration, LocalDate businessDate) {
    var daily = configuration.dailyBatch();
    return daily.enabled()
        && !steps.now().isBefore(TreasuryRun.at(configuration, businessDate, daily.cutoffTime()));
  }

  void prepare(TreasuryRun run) {
    var cutoff = run.at(run.configuration().dailyBatch().cutoffTime());
    for (var service : run.configuration().services()) {
      var subject = new Subject(service.code(), null, null);
      try {
        prepare(run, service, cutoff);
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        // One service must not stop the others. What it left is found again by the next run.
        runs.report(
            run, Stage.PREPARATION, Result.RETRY_SCHEDULED, subject, 0, TreasuryRuns.code(e));
      }
    }
  }

  private void prepare(TreasuryRun run, Service service, Instant cutoff) {
    while (true) {
      var ready =
          jdbc.queryForList(
              "SELECT t.id" + waiting(service) + " AND t.updated_at < ? ORDER BY t.id LIMIT ?",
              Long.class,
              arguments(
                  run.configuration(),
                  service,
                  run.businessDate,
                  TreasurySteps.utc(cutoff),
                  JdbcTreasuryBatchStore.MAXIMUM_ITEMS));
      if (ready.isEmpty()) return;
      if (isAmbiguous(run.configuration(), service)) {
        runs.report(
            run,
            Stage.PREPARATION,
            Result.REVIEW_REQUIRED,
            new Subject(service.code(), null, null),
            ready.size(),
            AMBIGUOUS);
        return;
      }
      var batch = steps.commit(() -> create(run, service, cutoff, ready));
      run.batchesDiscovered++;
      run.batchesProcessed++;
      run.transactionsProcessed += batch.transactionCount();
      runs.report(
          run,
          Stage.PREPARATION,
          Result.SUCCEEDED,
          new Subject(service.code(), batch.id(), null),
          batch.transactionCount(),
          null);
      if (ready.size() < JdbcTreasuryBatchStore.MAXIMUM_ITEMS) return;
    }
  }

  private TreasuryBatch create(TreasuryRun run, Service service, Instant cutoff, List<Long> ready) {
    int position =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(day_position), 0) + 1 FROM m_treasury_daily_batch WHERE"
                + " business_date = ? AND service_code = ?",
            Integer.class,
            run.businessDate,
            service.code());
    var batch =
        batches.create(
            new NewBatch(
                service.code(), "DAILY:" + run.businessDate + ":" + position, List.copyOf(ready)));
    jdbc.update(
        "INSERT INTO m_treasury_daily_batch(batch_id, business_date, service_code, day_position,"
            + " cutoff_at, execution_id) VALUES (?, ?, ?, ?, ?, ?)",
        batch.id(),
        run.businessDate,
        service.code(),
        position,
        TreasurySteps.utc(cutoff),
        run.id);
    return batch;
  }

  /**
   * Payments waiting for a batch.
   *
   * @param ready whether they were ready at the cutoff of the business date, or came later
   */
  int waiting(TreasuryConfiguration configuration, LocalDate businessDate, boolean ready) {
    if (!configuration.dailyBatch().enabled()) return 0;
    var cutoff =
        TreasuryRun.at(configuration, businessDate, configuration.dailyBatch().cutoffTime());
    // Counted per movement, because several services may fit the same one.
    var ids = new HashSet<Long>();
    for (var service : configuration.services())
      ids.addAll(
          jdbc.queryForList(
              "SELECT t.id" + waiting(service) + " AND t.updated_at " + (ready ? "<" : ">=") + " ?",
              Long.class,
              arguments(configuration, service, businessDate, TreasurySteps.utc(cutoff))));
    return ids.size();
  }

  /** Whether the same payment could travel under another service too. A person must choose. */
  private static boolean isAmbiguous(TreasuryConfiguration configuration, Service service) {
    return configuration.services().stream()
        .anyMatch(
            other ->
                !other.code().equals(service.code())
                    && other.classification() == service.classification()
                    && Objects.equals(other.accountReference(), service.accountReference())
                    && !Collections.disjoint(other.transactionTypes(), service.transactionTypes()));
  }

  private static String waiting(Service service) {
    return WAITING
        + String.join(", ", Collections.nCopies(service.transactionTypes().size(), "?"))
        + ")";
  }

  private static Object[] arguments(
      TreasuryConfiguration configuration,
      Service service,
      LocalDate businessDate,
      Object... others) {
    List<Object> arguments = new ArrayList<>();
    arguments.add(service.channel().name());
    arguments.add(service.classification().name());
    arguments.add(configuration.account(service.accountReference()).currencyCode());
    arguments.add(service.accountReference());
    arguments.add(businessDate);
    service.transactionTypes().forEach(type -> arguments.add(type.name()));
    arguments.addAll(List.of(others));
    return arguments.toArray();
  }
}
