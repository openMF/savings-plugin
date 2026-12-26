/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Figures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingMonitor.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Who may see and steer the jobs, and whether the numbers are true. */
class TreasuryProcessingMonitorIntegrationTest extends TreasuryProcessingSupport {
  @Test
  void onlyHeadOfficeUsersWithThePermissionSeeOrSteerTheJobs() {
    agent();
    var nobody = user(4, HEAD_OFFICE, ".");
    var branch =
        user(
            5,
            NORTH,
            ".2.",
            TreasuryAccess.READ,
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.EXECUTE_PROCESSING,
            TreasuryAccess.RECOVER_PROCESSING);
    List<Executable> reads =
        List.of(
            () -> monitor.status(),
            () -> monitor.runs(ALL, null, null),
            () -> monitor.run(1),
            () -> monitor.outcomes(1, 0, 10),
            () -> monitor.batches(ALL, null, null, null),
            () -> monitor.batch(1),
            () -> monitor.days(ALL, null),
            () -> monitor.day(TODAY),
            () -> monitor.issues(ALL, null, null),
            () -> monitor.issue(1));
    List<Executable> commands =
        List.of(
            () -> processing.runManually(Job.AGENT_CYCLE, null, "denied"),
            () -> recovery.retry(1, 0, "Reason"),
            () -> recovery.close(1, 0, Resolution.REVIEWED, "Reason"));
    Stream.concat(reads.stream(), commands.stream())
        .forEach(
            call -> {
              as(nobody);
              denied(call);
              as(branch);
              refused("head.office.required", call);
            });
    as(operator);
    commands.forEach(TreasuryDatabaseSupport::denied);
    as(user(8, HEAD_OFFICE, ".", TreasuryAccess.EXECUTE_PROCESSING));
    denied(() -> processing.runManually(Job.AGENT_CYCLE, null, "denied"));
    system = nobody;
    time("09:15");
    denied(() -> attempt(Job.AGENT_CYCLE));
    assertEquals(1, count("m_treasury_job_execution"));
  }

  @Test
  void aTenantSeesOnlyItsOwnRuns() {
    var run = agent();
    var batch = authorized("10");
    tenant("two");
    as(operator);
    assertEquals(0, monitor.runs(ALL, null, null).getTotalFilteredRecords());
    assertThrows(TreasuryErrors.NotFound.class, () -> monitor.run(run.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> monitor.batch(batch.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> monitor.day(TODAY));
    enable(Map.of());
    assertEquals(
        "TRANSPORT_PROFILE_NOT_AVAILABLE",
        attempt(Job.AGENT_CYCLE).problem(),
        "the folders of one tenant are closed to the others");
  }

  @Test
  void anUnknownNumberIsNotZero() {
    tenant("two");
    as(operator);
    var status = monitor.status();
    assertEquals(
        new Figures(null, null, null, null, null, null, null, null, null, null, null, null),
        status.figures());
    assertEquals(List.of("NOT_CONFIGURED"), status.integration().problems());

    tenant("one");
    uninstall();
    var figures = monitor.status().figures();
    assertNull(figures.publishedFiles());
    assertNull(figures.pendingBankResponses());
    assertNull(figures.unknownOutcomes());
    assertEquals(0, figures.pendingAuthorizationBatches());
    var agent = monitor.status().jobs().getFirst();
    assertEquals(Job.AGENT_CYCLE, agent.job());
    assertFalse(agent.active());
    assertNull(agent.nextRunAt());
    assertNull(agent.lastAttempt());
  }

  @Test
  void theStatusShowsTheLastAndTheNextRun() {
    draft("10");
    authorized("20");
    var good = agent();
    time("09:20");
    jdbc.execute("ALTER TABLE m_treasury_response_application RENAME TO hidden");
    var bad = agent();
    jdbc.execute("ALTER TABLE hidden RENAME TO m_treasury_response_application");
    assertEquals(RunStatus.FAILED, bad.status());
    var next = at(TODAY, "09:30");
    jdbc.update(
        "UPDATE job SET is_active = true, next_run_time = ? WHERE short_name = 'TR_AGENT'",
        Timestamp.from(next));
    draft("30");
    authorized("40");
    as(operator);
    var status = monitor.status();
    var agent = status.jobs().getFirst();
    assertTrue(agent.active());
    assertEquals("0 0/15 * * * ?", agent.cronExpression());
    assertEquals(next, agent.nextRunAt());
    assertEquals(bad.id(), agent.lastAttempt().id());
    assertEquals(good.id(), agent.lastSuccess().id());
    assertNull(status.running());
    assertEquals(15, status.integration().agentIntervalMinutes());
    assertEquals(List.of(), status.integration().problems());
    var figures = status.figures();
    assertEquals(2, figures.pendingAuthorizationBatches());
    assertEquals(1, figures.authorizedAwaitingProcessing());
    assertEquals(1, figures.publishedFiles());
    assertEquals(1, figures.pendingBankResponses());

    time("09:31");
    assertNull(monitor.status().jobs().getFirst().nextRunAt(), "a planned time that has passed");
    time("09:20");
    jdbc.update("UPDATE scheduler_detail SET is_suspended = true");
    assertFalse(monitor.status().jobs().getFirst().active());
  }

  @Test
  void listsAreFilteredSortedAndPagedByTheServer() {
    payment("10");
    as(maker);
    ready(transactions.record(entity("ERP", "SUPPLIER", "20")).id(), TODAY, "08:00");
    var own = authorized("5");
    agent();
    time("12:00");
    var daily = agent();
    as(operator);

    assertEquals(List.of(daily.id()), runs(filter(TODAY, "SUPPLIER_PAYMENTS"), null, null));
    assertEquals(2, runs(ALL, Job.AGENT_CYCLE, RunStatus.COMPLETED).size());
    assertEquals(List.of(), runs(ALL, Job.END_OF_DAY, null));
    assertEquals(List.of(), runs(filter(TODAY.minusDays(1), null), null, null));

    assertEquals(3, monitor.batches(ALL, null, null, null).getTotalFilteredRecords());
    assertEquals(2, monitor.batches(ALL, null, null, true).getTotalFilteredRecords());
    var other = monitor.batches(ALL, null, null, false).getPageItems().getFirst();
    assertEquals(own.id(), other.id());
    assertEquals("PUBLISHED", other.fileStatus());
    assertFalse(other.daily());
    assertEquals(
        1,
        monitor
            .batches(
                new Filter(
                    TODAY,
                    null,
                    TreasuryChannel.BANORTE,
                    "MXN",
                    TreasuryClassification.ENTITY,
                    0,
                    10,
                    null,
                    null),
                TreasuryProcessingStatus.DRAFT,
                TreasuryAuthorizationStatus.UNSUBMITTED,
                null)
            .getTotalFilteredRecords());
    assertEquals(
        0,
        monitor
            .batches(
                new Filter(null, null, TreasuryChannel.STP, null, null, 0, 10, null, null),
                null,
                null,
                null)
            .getTotalFilteredRecords());

    var page =
        monitor.batches(
            new Filter(null, null, null, null, null, 1, 1, "amount", "desc"), null, null, null);
    assertEquals(3, page.getTotalFilteredRecords());
    assertEquals(0, money("10").compareTo(page.getPageItems().getFirst().totalAmount()));
    invalid("orderBy", () -> monitor.batches(order("password", null), null, null, null));
    invalid("sortOrder", () -> monitor.batches(order(null, "sideways"), null, null, null));
    invalid(
        "pagination",
        () ->
            monitor.batches(
                new Filter(null, null, null, null, null, 0, 201, null, null), null, null, null));
    invalid("pagination", () -> monitor.outcomes(daily.id(), -1, 10));
    assertEquals(1, monitor.outcomes(daily.id(), 1, 1).getPageItems().size());
    assertEquals(2, monitor.outcomes(daily.id(), 1, 1).getTotalFilteredRecords());
  }

  @Test
  void issuesAreFilteredToo() {
    enable(Map.of("services.0.layoutVersion", "NOT-INSTALLED"));
    var batch = authorized("10");
    agent();
    as(operator);
    var issue = monitor.issues(ALL, IssueStatus.OPEN, IssueKind.BATCH).getPageItems().getFirst();
    assertEquals(batch.internalReference(), issue.batchReference());
    assertTrue(issue.retryable());
    assertNull(issue.answer());
    assertEquals(0, monitor.issues(ALL, IssueStatus.CLOSED, null).getTotalFilteredRecords());
    assertEquals(0, monitor.issues(ALL, null, IssueKind.RECORD).getTotalFilteredRecords());
    assertEquals(
        1,
        monitor.issues(filter(TODAY, "CUSTOMER_PAYMENTS"), null, null).getTotalFilteredRecords());
    var progress = monitor.batch(batch.id()).batch();
    assertEquals(issue.id(), progress.issueId());
    assertEquals("LAYOUT_NOT_AVAILABLE", progress.issueErrorCode());
    assertNull(progress.fileId());
  }

  private List<Long> runs(Filter filter, Job job, RunStatus status) {
    return monitor.runs(filter, job, status).getPageItems().stream().map(r -> r.id()).toList();
  }

  private static Filter filter(LocalDate date, String service) {
    return new Filter(date, service, null, null, null, 0, 50, null, null);
  }

  private static Filter order(String field, String direction) {
    return new Filter(null, null, null, null, null, 0, 50, field, direction);
  }
}
