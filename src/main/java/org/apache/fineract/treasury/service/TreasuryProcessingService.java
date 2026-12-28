/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Trigger;
import org.apache.fineract.treasury.service.TreasuryRuns.Claim;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.stereotype.Service;

/**
 * Runs the treasury jobs of the current tenant, one at a time.
 *
 * <p>A run prepares, sends and collects with the permissions of its user, which for scheduled runs
 * is the tenant's system user. It never submits or signs a batch, so nothing leaves without the
 * signatures of people. It settles a payment only when a bank statement confirms it, and books it
 * only by the accounting rule that the tenant approved. It neither closes cash registers nor moves
 * the business date.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TreasuryProcessingService {
  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasurySteps steps;
  private final TreasuryRuns runs;
  private final TreasuryExchange exchange;
  private final TreasuryDailyPreparation preparation;
  private final TreasuryDispatch dispatch;
  private final TreasuryResponses responses;
  private final StpIntegrationService stp;
  private final StpDispatch orders;
  private final StpTransactionStatusService statuses;
  private final TreasuryIssues issues;
  private final TreasuryReconciliation reconciliation;
  private final TreasurySettlement settlement;
  private final TreasuryDayClose dayClose;

  /** Why a scheduled run did not start. */
  public enum Skipped {
    /** Not enabled in this tenant, which is the normal state of most of them. */
    NOT_ENABLED,
    /** Enabled, but this server can neither exchange files nor reach STP as approved. */
    MISCONFIGURED,
    /** This interval, or this day, already had its run. */
    ALREADY_RAN,
    ANOTHER_RUN_IN_PROGRESS
  }

  /**
   * @param skipped null when the run took place
   * @param problem code of the misconfiguration, or null
   */
  public record Attempt(Run run, Skipped skipped, String problem) {}

  /**
   * One scheduled run. The scheduler decides how often it is called; the agent runs once per
   * interval of the approved configuration, and the end of day once per business date.
   */
  public Attempt runScheduled(Job job) {
    TreasurySteps.requireNoTransaction();
    var version = configurations.active().orElse(null);
    if (version == null || !version.configuration().treasuryEnabled())
      return new Attempt(null, Skipped.NOT_ENABLED, null);
    var today = TreasuryAccess.today();
    String slot = job + "/" + today;
    if (job == Job.AGENT_CYCLE) {
      String problem = problem(version);
      if (TreasuryExchange.DISABLED.equals(problem))
        return new Attempt(null, Skipped.NOT_ENABLED, null);
      if (problem != null) return new Attempt(null, Skipped.MISCONFIGURED, problem);
      int minutes = version.configuration().hostToHost().agentIntervalMinutes();
      slot = job + "/" + minutes + "/" + steps.now().getEpochSecond() / 60 / minutes;
    }
    access.authorizeInstitution(TreasuryAccess.PROCESS_BATCH);
    if (runs.isTaken(slot)) return new Attempt(null, Skipped.ALREADY_RAN, null);
    var run = runs.start(new Claim(job, Trigger.SCHEDULED, slot, null, null, today, version));
    if (run.isPresent()) return new Attempt(execute(run.get()), null, null);
    return new Attempt(
        null, runs.isTaken(slot) ? Skipped.ALREADY_RAN : Skipped.ANOTHER_RUN_IN_PROGRESS, null);
  }

  /**
   * One run on request, under the same rules as a scheduled one. Repeating the request under the
   * same key returns its run instead of starting another.
   *
   * @param businessDate today when null. The end of day also accepts an earlier date: it then
   *     collects answers and summarizes that day again, and neither prepares nor sends anything
   */
  public Run runManually(Job job, LocalDate businessDate, String idempotencyKey) {
    access.authorizeInstitution(TreasuryAccess.EXECUTE_PROCESSING);
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    TreasurySteps.requireNoTransaction();
    TreasuryInput.required("job", job);
    TreasuryInput.idempotencyKey(idempotencyKey);
    var today = TreasuryAccess.today();
    var date = businessDate == null ? today : businessDate;
    if (date.isAfter(today) || (job != Job.END_OF_DAY && date.isBefore(today)))
      throw invalid(
          "businessDate", "Only the end of day accepts another date, and only a past one.");
    String requestHash = TreasuryInput.fingerprint(job, date);
    var earlier = runs.requested(idempotencyKey, requestHash);
    if (earlier.isPresent()) return earlier.get();
    var version = configurations.requireEnabled();
    requirePossible(job, version, date);
    var run =
        runs.start(
            new Claim(job, Trigger.MANUAL, null, idempotencyKey, requestHash, date, version));
    if (run.isPresent()) return execute(run.get());
    return runs.requested(idempotencyKey, requestHash)
        .orElseThrow(
            () -> new TreasuryErrors.Conflict("Another run is in progress; try again after it."));
  }

  /** Why the agent has nothing to work with, or null when files or STP are available. */
  private String problem(TreasuryConfigurationVersion version) {
    String files = exchange.problem(version.configuration());
    if (files == null) return null;
    String orders = stp.problem(version.configuration());
    if (orders == null) return null;
    return TreasuryExchange.DISABLED.equals(files) && !StpIntegrationService.DISABLED.equals(orders)
        ? orders
        : files;
  }

  private void requirePossible(Job job, TreasuryConfigurationVersion version, LocalDate date) {
    if (job == Job.AGENT_CYCLE) {
      String problem = problem(version);
      if (problem != null)
        throw refused(
            "exchange.not.available",
            "Neither files nor STP orders can be exchanged: " + problem + ".");
    }
    if (job == Job.STP_STATUS) {
      String problem = stp.problem(version.configuration());
      if (problem != null)
        throw refused("stp.not.available", "STP cannot be asked: " + problem + ".");
    }
    if (job != Job.DAILY_BATCH) return;
    if (!version.configuration().dailyBatch().enabled())
      throw refused("daily.batch.disabled", "The daily batch is not enabled.");
    if (!preparation.isDue(version.configuration(), date))
      throw refused("cutoff.not.reached", "The daily batch is built after its cutoff.");
  }

  private Run execute(TreasuryRun run) {
    try {
      boolean today = run.businessDate.equals(TreasuryAccess.today());
      boolean files = run.job != Job.STP_STATUS;
      if (files && today && preparation.isDue(run.configuration(), run.businessDate))
        stage(run, Stage.PREPARATION, () -> preparation.prepare(run));
      if (run.job != Job.DAILY_BATCH) {
        if (files) exchangeFiles(run, today);
        exchangeOrders(run, today && files);
        if (files) stage(run, Stage.RESPONSES, () -> responses.apply(run));
        stage(run, Stage.RESPONSES, () -> statuses.process(run));
        stage(run, Stage.RESPONSES, () -> orders.releaseFunds(run));
        stage(run, Stage.RESPONSES, () -> issues.refresh(run));
        if (files) {
          stage(run, Stage.RECONCILIATION, () -> reconciliation.reconcile(run));
          stage(run, Stage.RECONCILIATION, () -> settlement.settle(run));
        }
      }
      if (run.job == Job.END_OF_DAY) stage(run, Stage.DAY_SUMMARY, () -> dayClose.summarize(run));
      return runs.finish(run);
    } catch (TreasuryRuns.Displaced e) {
      log.warn("Treasury run {} stopped: another one took over.", run.id);
      return runs.get(run.id);
    }
  }

  private void exchangeFiles(TreasuryRun run, boolean send) {
    String problem = exchange.problem(run.configuration());
    if (problem == null) {
      var connection = exchange.connect(run.configuration());
      if (send) stage(run, Stage.OUTBOUND, () -> dispatch.send(run, connection));
      stage(run, Stage.INBOUND, () -> dispatch.collect(run, connection));
    } else {
      runs.report(run, Stage.OUTBOUND, Result.NOT_RUN, Subject.NONE, 0, problem);
      runs.report(run, Stage.INBOUND, Result.NOT_RUN, Subject.NONE, 0, problem);
    }
  }

  /** What was left behind is settled even without STP. A tenant that does not use it is quiet. */
  private void exchangeOrders(TreasuryRun run, boolean send) {
    stage(run, Stage.OUTBOUND, () -> orders.recover(run));
    String problem = stp.problem(run.configuration());
    if (problem == null) {
      var connection = stp.connect(run.configuration());
      if (send) stage(run, Stage.OUTBOUND, () -> orders.send(run, connection));
      stage(run, Stage.INBOUND, () -> orders.ask(run, connection));
    } else if (!StpIntegrationService.DISABLED.equals(problem)) {
      if (send) runs.report(run, Stage.OUTBOUND, Result.NOT_RUN, Subject.NONE, 0, problem);
      runs.report(run, Stage.INBOUND, Result.NOT_RUN, Subject.NONE, 0, problem);
    }
  }

  /** A stage that breaks off does not stop the others, but the run counts as failed. */
  private void stage(TreasuryRun run, Stage stage, Runnable work) {
    try {
      work.run();
    } catch (TreasuryRuns.Displaced e) {
      throw e;
    } catch (RuntimeException e) {
      String code = TreasuryRuns.code(e);
      // Only the exchange promises messages without data. Others could quote some.
      String detail = e instanceof H2hException known ? known.getMessage() : e.getClass().getName();
      log.error("Treasury run {}: {} broke off: {} {}", run.id, stage, code, detail);
      if (run.failure == null) run.failure = code;
      runs.report(run, stage, Result.FAILED, Subject.NONE, 0, code);
    }
  }
}
