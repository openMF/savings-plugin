/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Attempt;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Skipped;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** When the agent runs, what it sends, and how it recovers. */
class TreasuryAgentIntegrationTest extends TreasuryProcessingSupport {
  @Test
  void theAgentRunsOncePerConfiguredInterval() {
    time("09:01");
    assertEquals(RunStatus.COMPLETED, agent().status());
    time("09:14");
    assertEquals(Skipped.ALREADY_RAN, attempt(Job.AGENT_CYCLE).skipped());
    time("09:15");
    agent();
    enable(Map.of("hostToHost.agentIntervalMinutes", 5));
    time("09:20");
    agent();
    time("09:24");
    assertEquals(Skipped.ALREADY_RAN, attempt(Job.AGENT_CYCLE).skipped());
    time("09:25");
    agent();
    assertEquals(4, count("m_treasury_job_execution"));
  }

  @Test
  void nothingRunsWhereTreasuryIsNotEnabled() {
    var batch = authorized("100");
    enable(Map.of("hostToHost.enabled", false));
    assertEquals(new Attempt(null, Skipped.NOT_ENABLED, null), attempt(Job.AGENT_CYCLE));
    enable(Map.of("treasuryEnabled", false, "hostToHost.enabled", false));
    assertEquals(new Attempt(null, Skipped.NOT_ENABLED, null), attempt(Job.AGENT_CYCLE));
    assertEquals(new Attempt(null, Skipped.NOT_ENABLED, null), attempt(Job.END_OF_DAY));
    assertEquals(0, count("m_treasury_job_execution"));
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(batch));
    assertEquals(List.of(), sent());

    tenant("two");
    assertEquals(
        new Attempt(null, Skipped.NOT_ENABLED, null),
        attempt(Job.AGENT_CYCLE),
        "a tenant without any configuration");
  }

  @Test
  void aWrongSetupIsReportedAndSendsNothing() {
    authorized("100");
    enable(Map.of("hostToHost.transportProfileReference", "vault:treasury/test/transport"));
    misconfigured("TRANSPORT_PROFILE_NOT_AVAILABLE");
    enable(Map.of("hostToHost.transportProfileReference", "banorte-h2h:unknown"));
    misconfigured("TRANSPORT_PROFILE_NOT_AVAILABLE");
    enable(Map.of());
    var settings = new TreasuryProcessingProperties(null, null, null, null, null);
    install("one", Environment.PRODUCTION, settings);
    misconfigured("TRANSPORT_ENVIRONMENT_MISMATCH");
    install("two", Environment.TEST, settings);
    misconfigured("TRANSPORT_PROFILE_NOT_AVAILABLE");
    uninstall();
    misconfigured("EXCHANGE_NOT_INSTALLED");
    assertEquals(List.of(), sent());
    assertEquals(0, count("m_banorte_h2h_file"));
  }

  private void misconfigured(String problem) {
    assertEquals(new Attempt(null, Skipped.MISCONFIGURED, problem), attempt(Job.AGENT_CYCLE));
    as(supervisor);
    refused("exchange.not.available", () -> processing.runManually(Job.AGENT_CYCLE, null, key()));
    as(operator);
    assertEquals(List.of(problem), monitor.status().integration().problems());
  }

  @Test
  void onlySignedBatchesOfTheDayAreSent() {
    draft("10");
    var submitted = draft("20");
    as(maker);
    authorizations.submit(submitted.id(), submitted.version());
    var rejected = draft("30");
    authorizations.submit(rejected.id(), rejected.version());
    as(checker);
    authorizations.decide(rejected.id(), rejected.contentHash(), false, "No");
    var signed = authorized("40", "41.50");

    var run = agent();
    assertEquals(RunStatus.COMPLETED, run.status());
    assertEquals(1, run.batchesDiscovered());
    assertEquals(1, run.batchesProcessed());
    assertEquals(2, run.transactionsProcessed());
    assertEquals(2, run.pendingAuthorization());
    assertEquals(1, run.pendingResponse());
    assertEquals(List.of(fileOf(signed) + ".pgp"), sent());
    assertEquals(
        TreasuryProcessingStatus.TRANSMITTED, statusOf(signed), "handed over, not settled");
    assertEquals(
        1,
        count(
            "m_banorte_h2h_file WHERE status = 'PUBLISHED' AND correlation_id = 'run-"
                + run.id()
                + "'"));

    time("09:30");
    assertEquals(0, agent().batchesDiscovered());
    assertEquals(1, sent().size());
  }

  @Test
  void aSignatureOfYesterdayOrOfAnotherConfigurationSendsNothing() {
    var stale = authorized("10");
    enable(Map.of("dailyLimits.0.maximumAmount", 9999));
    assertEquals(0, agent().batchesDiscovered());
    var expired = authorized("20");
    newDay(TODAY.plusDays(1));
    assertEquals(0, agent().batchesDiscovered());
    assertEquals(List.of(), sent());
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(stale));
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(expired));
    as(operator);
    assertEquals(2, monitor.status().figures().expiredBatches());
  }

  @Test
  void aBatchChangedAfterItsSignatureIsRefusedAndTheNextOneStillLeaves() {
    var changed = authorized("10");
    var intact = authorized("20");
    jdbc.update(
        "UPDATE m_treasury_transaction SET destination_account_reference = 'SOMEBODY-ELSE' WHERE"
            + " id = (SELECT transaction_id FROM m_treasury_batch_item WHERE batch_id = ?)",
        changed.id());
    var run = agent();
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, run.status());
    assertEquals(
        List.of("OUTBOUND:REVIEW_REQUIRED:BATCH_CONTENT_CHANGED", "OUTBOUND:SUCCEEDED"),
        outcomes(run, Stage.OUTBOUND));
    assertEquals(List.of(fileOf(intact) + ".pgp"), sent());
    var issue = issues().getFirst();
    assertEquals(IssueStatus.OPEN, issue.status());
    as(supervisor);
    refused("content.changed", () -> recovery.retry(issue.id(), issue.version(), "Try again"));
    time("09:15");
    agent();
    assertEquals(1, sent().size());
  }

  @Test
  void theDailyBatchLeavesAtTheTransmissionTime() {
    payment("10");
    time("12:00");
    agent();
    var daily = all().getFirst();
    sign(daily);
    time("13:45");
    assertEquals(0, agent().batchesDiscovered());
    assertEquals(List.of(), sent());
    time("14:00");
    agent();
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(daily));
    assertEquals(1, sent().size());
  }

  @Test
  void aRunSendsNoMoreBatchesThanConfigured() {
    install("one", Environment.TEST, new TreasuryProcessingProperties(2, null, null, null, null));
    for (int i = 0; i < 3; i++) authorized("10");
    assertEquals(2, agent().batchesProcessed());
    time("09:15");
    assertEquals(1, agent().batchesProcessed());
    assertEquals(3, sent().size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void severalServersShareOneRun(String isolation) throws Exception {
    isolation(isolation);
    authorized("10");
    payment("20");
    time("12:00");
    Callable<Attempt> scheduled = () -> processing.runScheduled(Job.AGENT_CYCLE);
    var attempts = together(system, Collections.nCopies(6, scheduled));
    assertEquals(
        1,
        attempts.stream().filter(a -> a instanceof Attempt done && done.run() != null).count(),
        attempts::toString);
    assertTrue(attempts.stream().allMatch(Attempt.class::isInstance), attempts::toString);
    assertEquals(1, count("m_treasury_job_execution"));
    assertEquals(2, count("m_treasury_batch"));
    assertEquals(1, sent().size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void repeatedRequestsShareOneRun(String isolation) throws Exception {
    isolation(isolation);
    authorized("10");
    Callable<Run> manual = () -> processing.runManually(Job.AGENT_CYCLE, null, "same-key");
    var results = together(supervisor, Collections.nCopies(5, manual));
    for (var result : results)
      assertTrue(
          result instanceof Run || result instanceof TreasuryErrors.Conflict, results::toString);
    assertEquals(1, count("m_treasury_job_execution"));
    as(supervisor);
    var run = processing.runManually(Job.AGENT_CYCLE, null, "same-key");
    assertEquals(RunStatus.COMPLETED, run.status());
    assertEquals(1, sent().size());
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> processing.runManually(Job.END_OF_DAY, null, "same-key"),
        "a key stands for one request");
  }

  @Test
  void aManualRunAndAScheduledOneNeverOverlap() {
    authorized("10");
    var during = new ArrayList<Object>();
    transport.beforePublishing =
        () -> {
          during.add(attempt(Job.AGENT_CYCLE).skipped());
          during.add(attempt(Job.END_OF_DAY).skipped());
          as(supervisor);
          during.add(
              assertThrows(
                      TreasuryErrors.Conflict.class,
                      () -> processing.runManually(Job.AGENT_CYCLE, null, "other"))
                  .getClass());
        };
    as(supervisor);
    var run = processing.runManually(Job.AGENT_CYCLE, null, "first");
    assertEquals(
        List.of(
            Skipped.ANOTHER_RUN_IN_PROGRESS,
            Skipped.ANOTHER_RUN_IN_PROGRESS,
            TreasuryErrors.Conflict.class),
        during);
    assertEquals(RunStatus.COMPLETED, run.status());
    assertEquals(supervisor.getId(), run.startedBy());
    assertEquals(1, sent().size());
    transport.beforePublishing = () -> {};
    assertEquals(RunStatus.COMPLETED, agent().status(), "the place is free again");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aStoppedServerNeitherRepeatsNorForgetsAFile(boolean published) {
    var first = authorized("10");
    var second = authorized("20");
    Runnable stop =
        () -> {
          throw new ServerStopped();
        };
    if (published) transport.afterPublishing = stop;
    else transport.beforePublishing = stop;
    assertThrows(ServerStopped.class, this::agent);
    assertEquals(published ? 1 : 0, sent().size());
    assertEquals(TreasuryProcessingStatus.TRANSMITTING, statusOf(first));
    transport.beforePublishing = () -> {};
    transport.afterPublishing = () -> {};

    time("09:15");
    assertEquals(
        Skipped.ANOTHER_RUN_IN_PROGRESS,
        attempt(Job.AGENT_CYCLE).skipped(),
        "a silent run keeps its place for a while");
    time("09:45");
    var run = agent();
    assertEquals(1, run.retries());
    assertEquals(2, run.batchesProcessed());
    assertEquals(List.of(fileOf(first) + ".pgp", fileOf(second) + ".pgp"), sent());
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(first));
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(second));
    as(operator);
    var interrupted = monitor.runs(ALL, null, RunStatus.INTERRUPTED).getPageItems();
    assertEquals(1, interrupted.size());
    assertEquals("INTERRUPTED", interrupted.getFirst().errorCode());
    assertNotNull(interrupted.getFirst().completedAt());
  }

  @Test
  void aRunThatLostItsPlaceStopsBeforeTheNextBatch() {
    var first = authorized("10");
    var second = authorized("20");
    var other = new AtomicReference<Run>();
    transport.beforePublishing =
        () -> {
          transport.beforePublishing = () -> {};
          pass(Duration.ofMinutes(31));
          as(supervisor);
          other.set(processing.runManually(Job.AGENT_CYCLE, null, "takes-over"));
          as(system);
        };
    var displaced = agent();
    assertEquals(RunStatus.INTERRUPTED, displaced.status());
    assertEquals(RunStatus.COMPLETED, other.get().status());
    assertEquals(List.of(fileOf(first) + ".pgp", fileOf(second) + ".pgp"), sent());
    assertEquals(2, count("m_banorte_h2h_file"));
    assertEquals(
        List.of(), outcomes(displaced, Stage.OUTBOUND), "it recorded nothing after losing it");
  }

  @Test
  void anUnknownOutcomeIsNeverRepeatedAndEndsWithAPersonsDecision() {
    var batch = lost(authorized("10"));
    var run = agent();
    assertEquals(
        List.of("OUTBOUND:REVIEW_REQUIRED:OUTCOME_UNKNOWN"), outcomes(run, Stage.OUTBOUND));
    assertEquals(TreasuryProcessingStatus.UNCERTAIN, statusOf(batch));
    time("10:30");
    agent();
    assertEquals(List.of(), sent());
    assertEquals(1, count("m_banorte_h2h_file"));

    var issue = issues().getFirst();
    assertEquals(IssueKind.FILE, issue.kind());
    assertEquals(IssueStatus.OPEN, issue.status());
    assertEquals("OUTCOME_UNKNOWN", issue.errorCode());
    assertFalse(issue.retryable());
    as(supervisor);
    refused("issue.not.retryable", () -> recovery.retry(issue.id(), issue.version(), "Again"));
    refused(
        "outcome.unknown",
        () -> recovery.close(issue.id(), issue.version(), Resolution.REVIEWED, "Seen"));
    refused(
        "resolution.not.applicable",
        () -> recovery.close(issue.id(), issue.version(), Resolution.ANSWER_APPLIED, "Seen"));
    // The payment is still tied to the batch, so nobody can pay it a second time meanwhile.
    as(maker);
    long payment = batches.items(batch.id()).getFirst().transactionId();
    assertThrows(
        RuntimeException.class,
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(payment))));

    var maker =
        user(
            1,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.RECOVER_PROCESSING);
    as(maker);
    refused(
        "self.approval",
        () ->
            recovery.close(
                issue.id(), issue.version(), Resolution.BANK_NEVER_HAD_FILE, "Bank said so"));
    as(supervisor);
    recovery.close(
        issue.id(), issue.version(), Resolution.BANK_NEVER_HAD_FILE, "Confirmed by the bank");
    assertEquals(TreasuryProcessingStatus.FAILED, statusOf(batch));
    var closed = monitor.issue(issue.id());
    assertEquals(Resolution.BANK_NEVER_HAD_FILE, closed.resolution());
    assertEquals(supervisor.getId(), closed.closedBy());
    assertEquals(List.of("ISSUE_CLOSED"), trail(Resource.ISSUE, issue.id()));
    assertTrue(trail(Resource.BATCH, batch.id()).contains("ATTEMPT_BLOCKED"));

    time("11:00");
    agent();
    assertEquals(List.of(), sent(), "the released payment needs a new batch and new signatures");
    as(super.maker);
    transactions.advance(
        payment,
        transactions.find(payment).version(),
        TreasuryProcessingStatus.DRAFT,
        null,
        "The bank never had it");
    var again = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(payment)));
    time("11:15");
    agent();
    assertEquals(List.of(), sent());
    sign(again);
    time("11:30");
    agent();
    assertEquals(List.of(fileOf(again) + ".pgp"), sent());
  }

  @Test
  void aFileTheBankConfirmsIsTreatedAsSent() {
    var batch = lost(authorized("10"));
    agent();
    var issue = issues().getFirst();
    as(supervisor);
    recovery.close(issue.id(), issue.version(), Resolution.BANK_HAS_FILE, "Seen in the portal");
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    time("10:30");
    agent();
    assertEquals(IssueStatus.CLOSED, issues().getFirst().status());
    answer("answer-1.RES", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|10");
    time("11:00");
    agent();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
  }

  /** The server stops right after publishing, and the bank takes the file before it returns. */
  private TreasuryBatch lost(TreasuryBatch batch) {
    transport.afterPublishing =
        () -> {
          try {
            for (String name : sent()) Files.delete(root.resolve("envio").resolve(name));
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
          throw new ServerStopped();
        };
    assertThrows(ServerStopped.class, this::agent);
    transport.afterPublishing = () -> {};
    time("10:00");
    return batch;
  }

  @Test
  void aMissingLayoutWaitsForAPersonAndThenForTheNextRun() {
    var installed = layouts.removeFirst();
    var settings = new TreasuryProcessingProperties(null, null, null, null, null);
    install("one", Environment.TEST, settings);
    var batch = authorized("10");
    assertEquals(
        List.of("OUTBOUND:REVIEW_REQUIRED:LAYOUT_NOT_AVAILABLE"),
        outcomes(agent(), Stage.OUTBOUND));
    layouts.addFirst(installed);
    install("one", Environment.TEST, settings);
    time("09:15");
    assertEquals(0, agent().batchesDiscovered(), "it does not try on its own");

    var issue = issues().getFirst();
    as(operator);
    denied(() -> recovery.retry(issue.id(), issue.version(), "Installed"));
    as(supervisor);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> recovery.retry(issue.id(), issue.version() + 1, "Installed"));
    invalid("reason", () -> recovery.retry(issue.id(), issue.version(), " "));
    recovery.retry(issue.id(), issue.version(), "The layout was installed");
    assertEquals(List.of(), sent(), "a request alone sends nothing");
    time("09:30");
    agent();
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    var closed = issues().getFirst();
    assertEquals(IssueStatus.CLOSED, closed.status());
    assertEquals(Resolution.SUPERSEDED, closed.resolution());
    assertEquals(List.of("RETRY_REQUESTED"), trail(Resource.ISSUE, issue.id()));
  }

  @Test
  void aStorageFailureIsTriedAgainWithinItsLimit() throws Exception {
    var batch = authorized("10");
    var outbox = root.resolve("envio");
    transport.beforePublishing =
        () -> {
          throw new H2hException(H2hError.STORAGE_FAILED, "The disk is full.");
        };
    assertEquals(
        List.of("OUTBOUND:RETRY_SCHEDULED:STORAGE_FAILED"), outcomes(agent(), Stage.OUTBOUND));
    time("09:15");
    assertEquals(1, agent().retries());
    time("09:30");
    assertEquals(List.of("OUTBOUND:FAILED:STORAGE_FAILED"), outcomes(agent(), Stage.OUTBOUND));
    assertEquals(TreasuryProcessingStatus.FAILED, statusOf(batch));
    assertEquals(List.of(), sent());
    assertTrue(Files.exists(outbox));
    var issue = issues().getFirst();
    assertEquals("STORAGE_FAILED", issue.errorCode());
    as(supervisor);
    refused("issue.not.retryable", () -> recovery.retry(issue.id(), issue.version(), "Again"));
    recovery.close(issue.id(), issue.version(), Resolution.REVIEWED, "New batch prepared");
    transport.beforePublishing = () -> {};
    time("09:45");
    agent();
    assertEquals(List.of(), sent(), "a file that was given up is never revived");
    assertEquals(IssueStatus.CLOSED, issues().getFirst().status());
  }

  @Test
  void aBrokenStageDoesNotHideTheOthers() {
    authorized("10");
    jdbc.execute("ALTER TABLE m_treasury_response_application RENAME TO hidden");
    var run = agent();
    assertEquals(RunStatus.FAILED, run.status());
    assertEquals("DATABASE_ERROR", run.errorCode());
    assertEquals(1, run.batchesProcessed());
    assertTrue(outcomes(run).contains("RESPONSES:FAILED:DATABASE_ERROR"));
    jdbc.execute("ALTER TABLE hidden RENAME TO m_treasury_response_application");
    assertEquals(RunStatus.COMPLETED, agent().status(), "a failed run frees its interval");
    assertEquals(1, sent().size());
  }
}
