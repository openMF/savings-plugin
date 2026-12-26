/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Skipped;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.junit.jupiter.api.Test;

/** What the bank's answers change, and how the day closes on them. */
class TreasuryResponsesIntegrationTest extends TreasuryProcessingSupport {
  private int minute = 30;

  private TreasuryBatch sentBatch(String... amounts) {
    var batch = authorized(amounts);
    agent();
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    return batch;
  }

  private Run next() {
    time("%02d:%02d".formatted(9 + minute / 60, minute % 60));
    minute += 15;
    return agent();
  }

  private List<TreasuryProcessingStatus> lines(TreasuryBatch batch) {
    as(operator);
    return batches.items(batch.id()).stream().map(i -> i.processingStatus()).toList();
  }

  @Test
  void answersAreCarriedToTheirPaymentsButNeverSettleThem() {
    var batch = sentBatch("10", "20");
    String first = reference(batch, 0), second = reference(batch, 1);
    answer("a1.RES", fileOf(batch), first + "|BNK-1|AK|10", second + "||EP|20");
    var run = next();
    assertEquals(List.of("INBOUND:SUCCEEDED"), outcomes(run, Stage.INBOUND));
    assertEquals(List.of("RESPONSES:SUCCEEDED"), outcomes(run, Stage.RESPONSES));
    assertEquals(
        List.of(TreasuryProcessingStatus.ACKNOWLEDGED, TreasuryProcessingStatus.TRANSMITTED),
        lines(batch));

    answer("a2.RES", fileOf(batch), first + "|BNK-1|YA|10", second + "|BNK-2|YA|20");
    next();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
    var paid = transactionOf(batch, 1);
    assertEquals(TreasuryProcessingStatus.ACCEPTED, paid.processingStatus());
    assertEquals("BNK-2", paid.externalReference());
    assertNotEquals(TreasuryReconciliationStatus.RECONCILED, paid.reconciliationStatus());
    as(operator);
    var figures = monitor.status().figures();
    assertEquals(2, figures.readyForReconciliation());
    assertEquals(0, figures.pendingBankResponses());
    assertEquals(1, figures.publishedFiles());
    assertEquals(
        List.of("UNCHANGED", "APPLIED", "APPLIED", "APPLIED"),
        jdbc.queryForList(
            "SELECT result FROM m_treasury_response_application ORDER BY result DESC",
            String.class));
  }

  @Test
  void aBatchIsAcknowledgedOnceTheBankAnsweredForAllItsPayments() {
    var batch = sentBatch("10", "20");
    String first = reference(batch, 0), second = reference(batch, 1);
    answer("a1.RES", fileOf(batch), first + "|BNK-1|AK|10");
    next();
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    answer("a2.RES", fileOf(batch), second + "|BNK-2|NO|20");
    next();
    assertEquals(TreasuryProcessingStatus.ACKNOWLEDGED, statusOf(batch));
    assertEquals(
        List.of(TreasuryProcessingStatus.ACKNOWLEDGED, TreasuryProcessingStatus.REJECTED),
        lines(batch));
    answer("a3.RES", fileOf(batch), first + "|BNK-1|YA|10");
    next();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
  }

  @Test
  void aPartlyRejectedBatchKeepsEachAnswerApart() {
    var batch = sentBatch("10", "20", "30");
    String first = reference(batch, 0), second = reference(batch, 1), third = reference(batch, 2);
    answer(
        "a1.RES",
        fileOf(batch),
        first + "|BNK-1|YA|10",
        second + "|BNK-2|NO|20",
        third + "|BNK-3|ZZ|30");
    var run = next();
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, run.status());
    assertEquals(1, run.itemsRejected());
    assertEquals(
        List.of("RESPONSES:REVIEW_REQUIRED:ANSWERS_NEED_REVIEW"), outcomes(run, Stage.RESPONSES));
    assertEquals(
        List.of(
            TreasuryProcessingStatus.ACCEPTED,
            TreasuryProcessingStatus.REJECTED,
            TreasuryProcessingStatus.TRANSMITTED),
        lines(batch));
    var issue = issues().getFirst();
    assertEquals(IssueKind.RECORD, issue.kind());
    assertEquals("RESULT_CODE_UNKNOWN", issue.errorCode());
    assertEquals("ZZ", issue.answer().resultCode());
    assertEquals(third, issue.answer().movementReference());
    as(supervisor);
    refused(
        "answer.not.applicable",
        () ->
            recovery.close(
                issue.id(), issue.version(), Resolution.ANSWER_APPLIED, "It was applied"));

    as(operator);
    var detail = monitor.batch(batch.id());
    assertEquals(
        List.of("ACCEPTED/YA/1", "REJECTED/NO/1", "TRANSMITTED/null/1"),
        detail.lines().stream()
            .map(l -> l.processingStatus() + "/" + l.resultCode() + "/" + l.transactions())
            .toList());
    assertEquals(1, detail.outcomes().size());
  }

  @Test
  void aRepeatedFileOrAnswerChangesNothing() {
    var batch = sentBatch("10");
    String line = reference(batch, 0) + "|BNK-1|YA|10";
    answer("a1.RES", fileOf(batch), line);
    byte[] same = read("a1.RES");
    next();
    int events = count("m_treasury_audit_event");
    upload("a1.RES", same);
    next();
    assertEquals(1, count("m_banorte_h2h_file WHERE direction = 'INBOUND'"));
    answer("a2.RES", fileOf(batch), line);
    assertEquals(RunStatus.COMPLETED, next().status());
    assertEquals(
        List.of("APPLIED", "DUPLICATE"),
        jdbc.queryForList(
            "SELECT result FROM m_treasury_response_application ORDER BY record_id", String.class));
    assertEquals(events, count("m_treasury_audit_event"), "nothing about the payment changed");
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
  }

  @Test
  void answersInTheWrongOrderNeverReopenAPayment() {
    var batch = sentBatch("10", "20");
    String first = reference(batch, 0), second = reference(batch, 1);
    answer("a1.RES", fileOf(batch), first + "|BNK-1|YA|10", second + "|BNK-2|YA|20");
    next();
    answer("a2.RES", fileOf(batch), first + "|BNK-1|AK|10", second + "|BNK-2|NO|20");
    next();
    assertEquals(
        List.of(TreasuryProcessingStatus.ACCEPTED, TreasuryProcessingStatus.ACCEPTED),
        lines(batch));
    var issue = issues().getFirst();
    assertEquals("ANSWER_CONTRADICTS_STATUS", issue.errorCode());
    assertEquals("NO", issue.answer().resultCode());

    as(supervisor);
    recovery.close(
        issue.id(), issue.version(), Resolution.ANSWER_APPLIED, "The bank returned the payment");
    assertEquals(
        List.of(TreasuryProcessingStatus.ACCEPTED, TreasuryProcessingStatus.REJECTED),
        lines(batch));
    as(supervisor);
    refused(
        "issue.closed",
        () ->
            recovery.close(issue.id(), issue.version() + 1, Resolution.REVIEWED, "Once is enough"));
  }

  @Test
  void whatMatchesNothingIsKeptForAPersonOrForReconciliation() {
    var batch = sentBatch("10");
    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|99", "TRX-NONE|BNK-2|YA|5");
    answer("a2.RES", null, "|BNK-3|YA|7");
    answer("statement.SYM", null, "|BNK-4||70", "|BNK-5||80");
    next();
    assertEquals(
        List.of("AMOUNT_MISMATCH", "REFERENCE_UNMATCHED", "REFERENCE_UNMATCHED"),
        issues().stream().map(i -> i.errorCode()).sorted().toList());
    assertEquals(2, count("m_treasury_response_application WHERE result = 'RECONCILIATION'"));
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
  }

  @Test
  void aFileThatCannotBeTrustedOrReadIsIsolated() throws Exception {
    var batch = sentBatch("10");
    upload("forged.RES", "not encrypted".getBytes(StandardCharsets.UTF_8));
    answer("early.RTP", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|10");
    var run = next();
    assertEquals(
        List.of(
            "INBOUND:REVIEW_REQUIRED:DECRYPTION_FAILED",
            "INBOUND:REVIEW_REQUIRED:LAYOUT_NOT_AVAILABLE"),
        outcomes(run, Stage.INBOUND).stream().sorted().toList());
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    var issues = issues();
    assertEquals(2, issues.size());
    var forged =
        issues.stream().filter(i -> i.errorCode().equals("DECRYPTION_FAILED")).findFirst().get();
    var unread =
        issues.stream().filter(i -> i.errorCode().equals("LAYOUT_NOT_AVAILABLE")).findFirst().get();
    assertTrue(issues.stream().allMatch(i -> i.status() == IssueStatus.OPEN));
    as(supervisor);
    refused("issue.not.retryable", () -> recovery.retry(forged.id(), forged.version(), "Again"));
    recovery.retry(unread.id(), unread.version(), "Trying before it is installed");
    run = next();
    assertEquals(1, run.retries());
    assertEquals(
        List.of("INBOUND:REVIEW_REQUIRED:LAYOUT_NOT_AVAILABLE"), outcomes(run, Stage.INBOUND));
    assertEquals(0, next().retries());
  }

  @Test
  void aKeyThatIsMissingForAMomentDelaysTheAnswerOnly() throws Exception {
    var batch = sentBatch("10");
    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|10");
    var key = ownKey();
    byte[] intact = Files.readAllBytes(key);
    Files.write(key, new byte[] {1});
    var run = next();
    assertEquals(List.of("INBOUND:RETRY_SCHEDULED:KEY_UNAVAILABLE"), outcomes(run, Stage.INBOUND));
    var issue = issues().getFirst();
    assertEquals(IssueStatus.WAITING, issue.status());
    assertNotNull(issue.nextAttemptAt());
    Files.write(key, intact);
    run = next();
    assertEquals(1, run.retries());
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
    assertEquals(IssueStatus.CLOSED, issues().getFirst().status());
  }

  @Test
  void waitingForAKeyEndsAfterTheConfiguredAttempts() throws Exception {
    var batch = sentBatch("10");
    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|10");
    Files.write(ownKey(), new byte[] {1});
    next();
    next();
    assertEquals(IssueStatus.WAITING, issues().getFirst().status());
    next();
    var issue = issues().getFirst();
    assertEquals(IssueStatus.OPEN, issue.status());
    assertEquals(3, issue.attempts());
    assertNull(issue.nextAttemptAt());
    assertEquals(0, next().retries());
  }

  @Test
  void anInterruptedFileContinuesAtTheLineItReached() {
    install("one", Environment.TEST, new TreasuryProcessingProperties(null, 2, null, null, null));
    var batch = sentBatch("10", "20", "30");
    answer(
        "a1.RES",
        fileOf(batch),
        reference(batch, 0) + "|BNK-1|YA|10",
        reference(batch, 1) + "|BNK-2|YA|20",
        reference(batch, 2) + "|BNK-3|YA|30");
    next();
    assertEquals(
        List.of(
            TreasuryProcessingStatus.ACCEPTED,
            TreasuryProcessingStatus.ACCEPTED,
            TreasuryProcessingStatus.TRANSMITTED),
        lines(batch));
    next();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
    assertEquals(3, count("m_treasury_response_application"));
    assertEquals(List.of(), outcomes(next(), Stage.RESPONSES));
  }

  @Test
  void theDayIsCompletedOnlyWhenNothingIsOutstanding() {
    time("22:00");
    var empty = closeDay();
    assertEquals(DayStatus.COMPLETED, empty.status());
    assertEquals(Skipped.ALREADY_RAN, attempt(Job.END_OF_DAY).skipped());
  }

  @Test
  void theDaySummaryNamesEverythingThatIsOpen() {
    var sent = sentBatch("10", "20");
    payment("30");
    ready(payment("40"), TODAY, "12:30");
    as(maker);
    transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "BANK-1"));
    transactions.record(stp());
    var cash = jdbc.queryForList("SELECT * FROM m_treasury_transaction ORDER BY id").size();
    time("22:00");
    var summary = closeDay();
    assertEquals(
        List.of(
            DayStatus.PENDING_AUTHORIZATION,
            DayStatus.PENDING_BANK_RESPONSE,
            DayStatus.RECONCILIATION_REQUIRED),
        summary.conditions());
    assertEquals(DayStatus.PENDING_AUTHORIZATION, summary.status());
    assertEquals(1, summary.figures().nextCycle());
    assertEquals(0, summary.figures().notBatched());
    assertEquals(
        List.of("BANORTE/REFERENCED_DEPOSIT/1", "STP/STP_INCOMING/1"),
        summary.figures().externalMovements().stream()
            .map(m -> m.channel() + "/" + m.transactionType() + "/" + m.transactions())
            .toList());
    assertEquals(TODAY, TreasuryAccess.today());
    assertEquals(cash, count("m_treasury_transaction"));

    // The next day the bank rejects a payment, and the closed day is looked at again.
    newDay(TODAY.plusDays(1));
    answer(
        "a1.RES",
        fileOf(sent),
        reference(sent, 0) + "|BNK-1|YA|10",
        reference(sent, 1) + "|BNK-2|NO|20");
    as(supervisor);
    var again = processing.runManually(Job.END_OF_DAY, TODAY, "close-23-again");
    assertEquals(TODAY, again.businessDate());
    var latest = monitor.day(TODAY).getFirst();
    assertEquals(
        List.of(
            DayStatus.PENDING_AUTHORIZATION,
            DayStatus.COMPLETED_WITH_EXCEPTIONS,
            DayStatus.RECONCILIATION_REQUIRED),
        latest.conditions());
    assertEquals(1, latest.figures().rejectedMovements());
    assertEquals(2, monitor.day(TODAY).size(), "the earlier summary is kept");
    assertEquals(1, monitor.days(ALL, null).getTotalFilteredRecords());
    invalid("businessDate", () -> processing.runManually(Job.AGENT_CYCLE, TODAY, key()));
    invalid("businessDate", () -> processing.runManually(Job.END_OF_DAY, TODAY.plusDays(2), key()));
  }

  @Test
  void aSignedBatchThatDidNotLeaveFailsTheDay() {
    enable(Map.of("services.0.layoutVersion", "NOT-INSTALLED"));
    authorized("10");
    time("22:00");
    var summary = closeDay();
    assertEquals(DayStatus.FAILED_PROCESSING, summary.status());
    assertEquals(1, summary.figures().openIssues());
  }

  @Test
  void theDayClosesWithoutAnExchangeToo() {
    enable(Map.of("hostToHost.enabled", false));
    payment("10");
    time("22:00");
    var attempt = attempt(Job.END_OF_DAY);
    assertEquals(RunStatus.COMPLETED, attempt.run().status());
    assertEquals(
        List.of(
            "PREPARATION:SUCCEEDED",
            "OUTBOUND:NOT_RUN:TRANSMISSION_DISABLED",
            "INBOUND:NOT_RUN:TRANSMISSION_DISABLED",
            "DAY_SUMMARY:SUCCEEDED:PENDING_AUTHORIZATION"),
        outcomes(attempt.run()));
    enable(Map.of());
    uninstall();
    newDay(TODAY.plusDays(1));
    attempt = attempt(Job.END_OF_DAY);
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, attempt.run().status());
    assertTrue(outcomes(attempt.run()).contains("OUTBOUND:NOT_RUN:EXCHANGE_NOT_INSTALLED"));
  }

  private DaySummary closeDay() {
    var attempt = attempt(Job.END_OF_DAY);
    assertNull(attempt.skipped());
    as(operator);
    var summary = monitor.day(TODAY).getFirst();
    assertEquals(attempt.run().id(), summary.runId());
    return summary;
  }

  private NewTransaction stp() {
    return incoming("STP", "INCOMING", TreasuryChannel.STP, "STP-1");
  }

  private Path ownKey() throws IOException {
    try (var files = Files.list(temp.toRealPath().resolve("keys"))) {
      return files.filter(f -> f.toString().matches(".*own-.*asc")).findFirst().orElseThrow();
    }
  }

  private byte[] read(String name) {
    try {
      return Files.readAllBytes(root.resolve("recepcion").resolve(name));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
