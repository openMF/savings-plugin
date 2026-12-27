/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind.STP_EVENT;
import static org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind.STP_ORDER;
import static org.junit.jupiter.api.Assertions.*;

import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.banorte.H2hProperties;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Issue;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.stp.StpProfile;
import org.apache.fineract.treasury.stp.StpProperties;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpProvider;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpServer.Behaviour;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Orders from their signatures to the last word of STP, including everything that can go wrong. */
class StpOrderIntegrationTest extends StpSupport {

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void anAuthorizedPaymentIsSentOnceAndFollowedToItsEnd(String level) {
    isolation(level);
    var batch = signed("100.10", "200.20");
    var run = agent();
    assertEquals(RunStatus.COMPLETED, run.status(), () -> "" + outcomes(run));
    assertEquals(1, run.batchesDiscovered());
    assertEquals(1, run.batchesProcessed());
    assertEquals(2, run.transactionsProcessed());
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, statusOf(batch));
    assertEquals("TRANSMITTED/SUBMITTED/SYN-WAIT", line(batch, 0));
    assertEquals(List.of(tracking(batch, 0), tracking(batch, 1)), stp.submissions());
    assertEquals(money("300.300000"), held(), "reserved, not debited");

    // The first answer only says that STP is working on it.
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", line(batch, 0));
    stp.status(tracking(batch, 0), "SYN-PAID");
    stp.status(tracking(batch, 1), "SYN-PAID");
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch), "which is not settlement");
    assertEquals(money("300.300000"), held(), "the debit belongs to settlement");
    int events = count("m_treasury_stp_event");
    agent();
    assertEquals(events, count("m_treasury_stp_event"), "nobody asks about a paid order");
    assertEquals(2, stp.submissions().size());
    assertEquals(List.of(), problems());

    as(maker);
    var trail = trail(Resource.TRANSACTION, transactionOf(batch, 0).id());
    assertEquals(1, trail.stream().filter("FUNDS_HELD"::equals).count(), trail::toString);
    assertTrue(
        trail.contains("ITEM_RESULT_RECORDED:PROCESSING:ACKNOWLEDGED>ACCEPTED"), trail::toString);
    assertEquals(
        0, count("m_treasury_transaction WHERE processing_status = 'SETTLED'"), "nothing settled");
  }

  @Test
  void nothingLeavesWithoutAllItsSignatures() {
    var draft = transfers("10");
    var submitted = transfers("20");
    as(maker);
    authorizations.submit(submitted.id(), submitted.version());
    refused(
        "self.approval",
        () -> {
          as(checker);
          var own = batchOf("STP_PAYMENTS", List.of(payments.create(transfer(key(), "30"))));
          authorizations.submit(own.id(), own.version());
          authorizations.decide(own.id(), own.contentHash(), true, null);
        });
    var run = agent();
    assertEquals(0, run.batchesDiscovered());
    assertEquals(List.of(), stp.submissions());
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(draft));
    assertEquals(0, count("m_treasury_stp_order"));
    as(checker);
    authorizations.decide(submitted.id(), submitted.contentHash(), false, "Wrong payee");
    agent();
    assertEquals(List.of(), stp.submissions(), "a rejected batch stays here");
  }

  @Test
  void aLimitNeedsTheExceptionApprovalOfTheExecutive() {
    balance("9000");
    var over = transfers("1000.01");
    as(maker);
    invalid("exceptionReason", () -> authorizations.submit(over.id(), over.version()));
    authorizations.submit(over.id(), over.version(), "Agreed with the customer", null);
    as(checker);
    authorizations.decide(over.id(), over.contentHash(), true, "Reviewed");
    agent();
    assertEquals(List.of(), stp.submissions(), "two signatures are not enough");
    as(director);
    authorizations.decideException(over.id(), over.contentHash(), true, "Single payment");
    agent();
    assertEquals(1, stp.submissions().size());

    as(maker);
    var final_ = transfers("5000.01");
    refused(
        "limit.exceeded",
        () -> authorizations.submit(final_.id(), final_.version(), "Please", null));
  }

  @ParameterizedTest
  @EnumSource(
      value = Behaviour.class,
      names = {"STALL", "HANG_UP", "GARBLE"})
  void anUnknownOutcomeIsAskedAboutAndNeverSentAgain(Behaviour behaviour) {
    stp.behave(behaviour);
    var batch = signed("100");
    var run = agent();
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, run.status());
    assertEquals("UNCERTAIN/UNKNOWN/null", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.UNCERTAIN, statusOf(batch));
    assertEquals(List.of("STP_ORDER:OUTCOME_UNKNOWN:OPEN"), problems());
    assertEquals(money("100.000000"), held(), "it may have been paid");
    String reference = tracking(batch, 0);

    stp.behave(Behaviour.TAKE);
    stp.silent(true);
    assertTrue(
        outcomes(agent()).contains("INBOUND:RETRY_SCHEDULED:STP_STATUS_NOT_AVAILABLE"),
        "no answer proves nothing");
    assertEquals("UNCERTAIN/UNKNOWN/null", line(batch, 0));
    stp.silent(false);
    stp.status(reference, "SYN-PAID");
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    assertEquals(List.of(reference), stp.submissions());
    assertEquals(List.of("STP_ORDER:OUTCOME_UNKNOWN:CLOSED"), problems());
  }

  /** STP not knowing the order is no proof that it never will, so a person has to find out. */
  @Test
  void anOrderThatStpDoesNotKnowNeedsAnIndependentPerson() {
    stp.behave(Behaviour.HANG_UP);
    var batch = signed("100");
    agent();
    String reference = tracking(batch, 0);
    stp.forget(reference);
    stp.behave(Behaviour.TAKE);
    agent();
    assertEquals(
        List.of("STP_EVENT:ORDER_NOT_FOUND:OPEN", "STP_ORDER:OUTCOME_UNKNOWN:OPEN"),
        problems().stream().sorted().toList());
    assertEquals("UNCERTAIN/UNKNOWN/null", line(batch, 0));

    var issue = issue(STP_ORDER);
    assertFalse(issue.retryable());
    assertEquals(reference, issue.stp().trackingReference());
    as(supervisor);
    refused("issue.not.retryable", () -> recovery.retry(issue.id(), issue.version(), "Again"));
    refused("outcome.unknown", () -> close(issue, Resolution.REVIEWED));
    refused("resolution.not.applicable", () -> close(issue, Resolution.BANK_NEVER_HAD_FILE));
    // Whoever prepared the payment would otherwise be able to have it paid twice.
    when(maker, TreasuryAccess.RECOVER_PROCESSING, TreasuryAccess.PROCESS_BATCH);
    as(maker);
    refused("self.approval", () -> close(issue, Resolution.STP_NEVER_HAD_ORDER));
    as(supervisor);
    close(issue, Resolution.STP_NEVER_HAD_ORDER);
    assertEquals("FAILED/NOT_SENT/null", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.FAILED, statusOf(batch));
    agent();
    assertEquals(money("0"), held().stripTrailingZeros(), "released with the payment");
    assertEquals(1, stp.submissions().size(), "nothing was sent again by itself");

    // A new payment of the same movement has signatures and a tracking reference of its own.
    as(maker);
    var movement = transactions.find(batches.items(batch.id()).getFirst().transactionId());
    movement =
        transactions.advance(
            movement.id(), movement.version(), TreasuryProcessingStatus.DRAFT, null, "Again");
    var second = batchOf("STP_PAYMENTS", List.of(movement));
    sign(second);
    agent();
    assertNotEquals(reference, tracking(second, 0));
    assertEquals(List.of(reference, tracking(second, 0)), stp.submissions());
    assertEquals(money("100.000000"), held());
  }

  @Test
  void aPersonCanConfirmThatStpHasTheOrder() {
    stp.behave(Behaviour.HANG_UP);
    var batch = signed("100");
    agent();
    as(supervisor);
    close(issue(STP_ORDER), Resolution.STP_HAS_ORDER);
    assertEquals("TRANSMITTED/SUBMITTED/null", line(batch, 0));
    assertThrows(
        RuntimeException.class, () -> close(issue(STP_ORDER), Resolution.STP_NEVER_HAD_ORDER));
    assertEquals(money("100.000000"), held());
  }

  @Test
  void aRefusalEndsThePaymentAndReleasesTheFunds() {
    stp.behave(Behaviour.REFUSE);
    var batch = signed("100", "200");
    var run = agent();
    assertEquals(2, run.itemsRejected());
    assertEquals("REJECTED/SUBMITTED/SYN-NO", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.REJECTED, statusOf(batch));
    assertEquals(money("0"), held().stripTrailingZeros());
    assertFalse(detail(batch, 0).orders().getFirst().fundsHeld());
    agent();
    assertEquals(2, stp.submissions().size());
  }

  @Test
  void aRejectionAfterTheOrderWasTakenReleasesOnlyItsFunds() {
    var batch = signed("100", "200");
    agent();
    stp.status(tracking(batch, 0), "SYN-NO");
    stp.status(tracking(batch, 1), "SYN-PAID");
    agent();
    assertEquals("REJECTED/SUBMITTED/SYN-NO", line(batch, 0));
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 1));
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
    assertEquals(money("200.000000"), held());
  }

  /** The batch is signed in the morning, and by the time it leaves the money is gone. */
  @Test
  void fundsAreCheckedAgainWhenTheOrderLeaves() {
    var batch = signed("100", "300", "400");
    balance("450");
    var run = agent();
    assertEquals("TRANSMITTED/SUBMITTED/SYN-WAIT", line(batch, 0));
    assertEquals("TRANSMITTED/SUBMITTED/SYN-WAIT", line(batch, 1));
    assertEquals("FAILED/NOT_SENT/null", line(batch, 2));
    assertEquals("INSUFFICIENT_FUNDS", detail(batch, 2).orders().getFirst().errorCode());
    assertTrue(
        outcomes(run).contains("OUTBOUND:FAILED:INSUFFICIENT_FUNDS"), outcomes(run)::toString);
    assertEquals(2, stp.submissions().size());
    assertEquals(money("400.000000"), held());
    stp.status(tracking(batch, 0), "SYN-PAID");
    stp.status(tracking(batch, 1), "SYN-PAID");
    agent();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
  }

  @Test
  void anOrderThatCouldNotLeaveIsTriedAgainWithTheSameReference() throws Exception {
    try (var unused = new ServerSocket(0)) {
      endpoint = URI.create("http://127.0.0.1:" + unused.getLocalPort());
    }
    reinstall();
    var batch = signed("100", "200");
    var run = agent();
    assertTrue(
        outcomes(run).contains("OUTBOUND:RETRY_SCHEDULED:STP_UNREACHABLE"),
        outcomes(run)::toString);
    assertEquals("TRANSMITTING/PENDING/null", line(batch, 0));
    String reference = tracking(batch, 0);
    assertEquals(money("100.000000"), held(), "one hold for the order that was tried");
    assertEquals(1, detail(batch, 0).orders().getFirst().attempts());
    assertEquals(0, detail(batch, 1).orders().getFirst().attempts(), "the rest did not even try");

    endpoint = stp.address();
    reinstall();
    agent();
    assertEquals("TRANSMITTED/SUBMITTED/SYN-WAIT", line(batch, 0));
    assertEquals(reference, tracking(batch, 0));
    assertEquals(2, stp.submissions().size());
    assertEquals(money("300.000000"), held());
  }

  @Test
  void anOrderThatNeverCouldLeaveIsGivenUp() throws Exception {
    try (var unused = new ServerSocket(0)) {
      endpoint = URI.create("http://127.0.0.1:" + unused.getLocalPort());
    }
    reinstall();
    var batch = signed("100");
    for (int i = 0; i < 3; i++) {
      agent();
      pass(Duration.ofMinutes(75));
    }
    assertEquals("FAILED/NOT_SENT/null", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.FAILED, statusOf(batch));
    assertEquals(money("0"), held().stripTrailingZeros());
    assertEquals(List.of(), stp.submissions());
  }

  /** The server stops at the worst moment: STP has the order, and nothing here says so. */
  @ParameterizedTest
  @CsvSource({"true, 1", "false, 0"})
  void aRestartNeverSendsAnOrderTwice(boolean arrived, int submissions) {
    contracts.set(0, new Stopping(arrived));
    reinstall();
    var batch = signed("100");
    assertThrows(ServerStopped.class, this::agent);
    assertEquals("TRANSMITTING/SUBMITTING/null", line(batch, 0));
    assertEquals(money("100.000000"), held(), "the claim was committed before the call");

    contracts.set(0, new SyntheticStpProvider());
    reinstall();
    assertEquals(
        TreasuryProcessingService.Skipped.ANOTHER_RUN_IN_PROGRESS,
        attemptLater(Duration.ofMinutes(15)).skipped(),
        "the first run is not known to be dead yet");
    var run = attemptLater(Duration.ofMinutes(30)).run();
    assertEquals(1, run.retries());
    assertEquals(submissions, stp.submissions().size(), "not sent again");
    assertTrue(line(batch, 0).startsWith(arrived ? "ACKNOWLEDGED/SUBMITTED" : "UNCERTAIN/UNKNOWN"));
    assertEquals(
        arrived
            ? List.of()
            : List.of("STP_EVENT:ORDER_NOT_FOUND:OPEN", "STP_ORDER:OUTCOME_UNKNOWN:OPEN"),
        problems().stream().sorted().toList());
  }

  @Test
  void twoServersNeverSendTheSameOrder() throws Exception {
    signed("100", "200", "300");
    List<Callable<Object>> calls = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      String key = "RUN-" + i;
      calls.add(() -> processing.runManually(Job.AGENT_CYCLE, null, key));
    }
    var results = together(supervisor, calls);
    assertTrue(results.stream().anyMatch(Run.class::isInstance), results::toString);
    assertEquals(3, stp.submissions().size());
    assertEquals(3, stp.submissions().stream().distinct().count());
    assertEquals(money("600.000000"), held());
  }

  @Test
  void signaturesDoNotOutliveTheirDayOrConfiguration() throws Exception {
    try (var unused = new ServerSocket(0)) {
      endpoint = URI.create("http://127.0.0.1:" + unused.getLocalPort());
    }
    reinstall();
    var started = signed("100");
    agent();
    var waiting = signed("50");
    endpoint = stp.address();
    reinstall();
    newDay(TODAY.plusDays(1));
    var run = agent();
    assertEquals(List.of(), stp.submissions());
    assertEquals("FAILED/NOT_SENT/null", line(started, 0));
    assertTrue(
        outcomes(run).contains("OUTBOUND:FAILED:AUTHORIZATION_EXPIRED"), outcomes(run)::toString);
    assertEquals(money("0"), held().stripTrailingZeros());
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(waiting));

    newDay(TODAY);
    var changed = signed("70");
    enableStp(Map.of("hostToHost.agentIntervalMinutes", 20));
    agent();
    assertEquals(List.of(), stp.submissions(), "a new configuration needs new signatures");
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(changed));
  }

  @Test
  void whatWasSignedIsWhatIsSent() {
    var batch = signed("100");
    jdbc.execute("ALTER TABLE m_treasury_stp_payment DISABLE TRIGGER ALL");
    jdbc.update("UPDATE m_treasury_stp_payment SET fingerprint = 'changed'");
    var run = agent();
    assertEquals(List.of(), stp.submissions());
    assertEquals(List.of("BATCH:CONTENT_CHANGED:WAITING"), problems(), outcomes(run)::toString);
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(batch));
  }

  /** Statuses that say nothing certain about the money, or that contradict what is known. */
  @ParameterizedTest
  @CsvSource({
    "SYN-CANCELLED, CANCELLED_BY_STP",
    "SYN-BACK, RETURNED_BY_STP",
    "SYN-SOMETHING-NEW, RESULT_CODE_UNKNOWN"
  })
  void whatIsNotDefinedWaitsForAPerson(String status, String code) {
    var batch = signed("100");
    agent();
    stp.status(tracking(batch, 0), status);
    agent();
    assertEquals("TRANSMITTED/SUBMITTED/SYN-WAIT", line(batch, 0), "nothing was guessed");
    var event = detail(batch, 0).events().getFirst();
    assertEquals(status, event.providerStatus(), "kept as STP sent it");
    assertEquals(EventStatus.REVIEW, event.status());
    assertEquals(code, detail(batch, 0).movement().reviewCode());
    assertEquals(List.of("STP_EVENT:" + code + ":OPEN"), problems());
    agent();
    assertEquals(1, problems().size(), "the same answer is not a new event");
    as(supervisor);
    var issue = issue(STP_EVENT);
    refused("answer.not.applicable", () -> close(issue, Resolution.ANSWER_APPLIED));
    close(issue, Resolution.REVIEWED);
    agent();
    assertEquals(List.of("STP_EVENT:" + code + ":CLOSED"), problems());
  }

  @Test
  void olderNewsNeverMovesAPaymentBack() {
    var batch = signed("100");
    agent();
    String reference = tracking(batch, 0);
    notice(event("ORDER_STATUS", "N-2", reference, "SYN-PAID"));
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    notice(event("ORDER_STATUS", "N-1", reference, "SYN-WORKING"));
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    assertEquals(EventStatus.SUPERSEDED, detail(batch, 0).events().getFirst().status());
    notice(event("ORDER_STATUS", "N-3", reference, "SYN-NO"));
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    assertEquals(List.of("STP_EVENT:ANSWER_CONTRADICTS_STATUS:OPEN"), problems());
    assertEquals(money("100.000000"), held());
  }

  @Test
  void aNoticeOnlyCountsForTheOrderAndTheAmountItNames() {
    var batch = signed("100");
    String unsent = "STP-20261223-99999999";
    agent();
    var amount = event("ORDER_STATUS", "N-1", tracking(batch, 0), "SYN-PAID");
    amount.put("amount", money("99.99"));
    var other = event("ORDER_STATUS", "N-2", tracking(batch, 0), "SYN-PAID");
    other.put("reference", "SYN-OF-SOMEBODY-ELSE");
    var currency = event("ORDER_STATUS", "N-4", tracking(batch, 0), "SYN-PAID");
    currency.put("currency", "USD");
    notice(amount, other, event("ORDER_STATUS", "N-3", unsent, "SYN-PAID"), currency);
    agent();
    assertEquals(
        List.of(
            "STP_EVENT:AMOUNT_MISMATCH:OPEN",
            "STP_EVENT:AMOUNT_MISMATCH:OPEN",
            "STP_EVENT:REFERENCE_MISMATCH:OPEN",
            "STP_EVENT:REFERENCE_UNMATCHED:OPEN"),
        problems().stream().sorted().toList());
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", line(batch, 0), "only what STP was asked");
    as(supervisor);
    for (var issue : issues())
      refused("answer.not.applicable", () -> close(issue, Resolution.ANSWER_APPLIED));
  }

  /** A notice can never stand for a signature or send an order. */
  @Test
  void aNoticeAboutAnUnsentOrderChangesNothing() throws Exception {
    try (var unused = new ServerSocket(0)) {
      endpoint = URI.create("http://127.0.0.1:" + unused.getLocalPort());
    }
    reinstall();
    var batch = signed("100", "200");
    agent();
    notice(event("ORDER_STATUS", "N-1", tracking(batch, 1), "SYN-PAID"));
    agent();
    assertEquals("TRANSMITTING/PENDING/null", line(batch, 1));
    assertEquals(List.of("STP_EVENT:ORDER_NOT_SENT:OPEN"), problems());
  }

  @Test
  void anAuthorizedUserCanAskForTheStatusNow() {
    var batch = signed("100");
    agent();
    stp.status(tracking(batch, 0), "SYN-PAID");
    var later = signed("50");
    as(maker);
    denied(() -> processing.runManually(Job.STP_STATUS, null, "ASK-1"));
    as(supervisor);
    clockForward();
    var run = processing.runManually(Job.STP_STATUS, null, "ASK-1");
    assertEquals(RunStatus.COMPLETED, run.status());
    assertEquals(run.id(), processing.runManually(Job.STP_STATUS, null, "ASK-1").id());
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", line(batch, 0));
    assertEquals(TreasuryProcessingStatus.DRAFT, statusOf(later), "it asks and sends nothing");
    enableStp(Map.of("stp.enabled", false));
    as(supervisor);
    refused("stp.not.available", () -> processing.runManually(Job.STP_STATUS, null, "ASK-2"));
  }

  @Test
  void theDailyBatchPreparesOrdersAndTheDaySummaryKeepsChannelsApart() {
    enableStp(Map.of("hostToHost.enabled", true));
    long file = payment("30");
    as(maker);
    long order = ready(payments.create(transfer(key(), "40")).id(), TODAY, "08:00");
    time("12:30");
    agent();
    var prepared = all();
    assertEquals(
        List.of("BANORTE/CUSTOMER_PAYMENTS", "STP/STP_PAYMENTS"),
        prepared.stream().map(b -> b.channel() + "/" + b.serviceCode()).sorted().toList());
    assertNotEquals(file, order);
    for (var batch : prepared) sign(batch);
    time("14:00");
    agent();
    assertEquals(1, sent().size(), "one file for the bank");
    assertEquals(1, stp.submissions().size(), "one order for STP");
    notice(deposit("D-1", "T-1", "75.00", NORTH_CLABE));
    time("20:00");
    as(supervisor);
    processing.runManually(Job.END_OF_DAY, null, "EOD");
    var day = monitor.day(TODAY).getFirst().figures();
    assertEquals(
        List.of("BANORTE:CUSTOMER:TRANSMITTED:30.000000", "STP:CUSTOMER:ACKNOWLEDGED:40.000000"),
        day.batches().stream()
            .map(
                b ->
                    b.channel()
                        + ":"
                        + b.classification()
                        + ":"
                        + b.processingStatus()
                        + ":"
                        + b.amount())
            .sorted()
            .toList());
    assertEquals(
        List.of("STP:CUSTOMER:STP_INCOMING:ACCEPTED:75.000000"),
        day.externalMovements().stream()
            .map(
                m ->
                    m.channel()
                        + ":"
                        + m.classification()
                        + ":"
                        + m.transactionType()
                        + ":"
                        + m.processingStatus()
                        + ":"
                        + m.amount())
            .toList());
  }

  @Test
  void theMonitorShowsTheStateOfTheChannel() {
    stp.behave(Behaviour.HANG_UP);
    signed("100");
    agent();
    notice(deposit("D-1", "T-1", "75.00", NORTH_CLABE));
    as(supervisor);
    var status = monitor.status();
    assertTrue(status.stp().enabled());
    assertEquals(List.of(), status.stp().problems());
    assertEquals(1, status.stp().unknownOrders());
    assertEquals(1, status.stp().ordersAwaitingAnswer());
    assertEquals(0, status.stp().ordersToSend());
    assertEquals(1, status.stp().eventsToProcess());
    assertEquals(1, status.figures().unknownOutcomes());
    assertEquals(0, status.figures().publishedFiles());
  }

  @Test
  void aTenantOnlyUsesItsOwnProfile() {
    signed("100");
    tenant("two");
    as(maker);
    enableStp(Map.of());
    assertEquals(
        StpIntegrationService.PROFILE_NOT_AVAILABLE,
        stpIntegration.problem(configurations.active().orElseThrow().configuration()));
    var attempt = attempt(Job.AGENT_CYCLE);
    assertEquals(TreasuryProcessingService.Skipped.MISCONFIGURED, attempt.skipped());
    assertEquals(StpIntegrationService.PROFILE_NOT_AVAILABLE, attempt.problem());
    refused("stp.not.available", () -> notice(deposit("D-1", "T-1", "75.00", NORTH_CLABE)));
    assertEquals(0, count("m_treasury_stp_event"));
    assertEquals(0, count("m_treasury_transaction"));
    assertEquals(List.of(), stp.submissions());
  }

  @Test
  void productionNeedsACertifiedContract() {
    var settings = profiles.get(STP_PROFILE);
    profiles.put(
        STP_PROFILE,
        new StpProperties.Profile(
            "one",
            TreasuryConfiguration.Environment.PRODUCTION,
            URI.create("https://stp.invalid"),
            "SYNTHETIC-ONE",
            settings.secretFiles(),
            null,
            null,
            null,
            null,
            null));
    install(
        "one",
        H2hProperties.Environment.TEST,
        new TreasuryProcessingProperties(null, null, 3, null, null));
    var configuration = configurations.active().orElseThrow().configuration();
    assertEquals(StpIntegrationService.ENVIRONMENT_MISMATCH, stpIntegration.problem(configuration));
    enableStp(Map.of("stp.environment", "PRODUCTION"));
    configuration = configurations.active().orElseThrow().configuration();
    assertEquals(
        StpIntegrationService.CONTRACT_NOT_CERTIFIED, stpIntegration.problem(configuration));
    contracts.clear();
    install(
        "one",
        H2hProperties.Environment.TEST,
        new TreasuryProcessingProperties(null, null, 3, null, null));
    assertEquals(
        StpIntegrationService.CONTRACT_NOT_AVAILABLE, stpIntegration.problem(configuration));
    uninstallStp();
    assertEquals(StpIntegrationService.NOT_INSTALLED, stpIntegration.problem(configuration));
  }

  /** Disappears around the moment in which STP takes the order. */
  private static final class Stopping implements StpProvider {
    private final SyntheticStpProvider contract = new SyntheticStpProvider();
    private final boolean arrived;

    private Stopping(boolean arrived) {
      this.arrived = arrived;
    }

    @Override
    public String contract() {
      return contract.contract();
    }

    @Override
    public Assurance assurance() {
      return contract.assurance();
    }

    @Override
    public java.util.Set<String> secrets() {
      return contract.secrets();
    }

    @Override
    public void check(Order order) {
      contract.check(order);
    }

    @Override
    public Submission submit(StpProfile profile, Order order) {
      if (arrived) contract.submit(profile, order);
      throw new ServerStopped();
    }

    @Override
    public Answer status(StpProfile profile, Order order) {
      return contract.status(profile, order);
    }

    @Override
    public void authenticate(StpProfile profile, Message message) {
      contract.authenticate(profile, message);
    }

    @Override
    public List<Event> read(StpProfile profile, Message message) {
      return contract.read(profile, message);
    }
  }

  private void reinstall() {
    profiles.clear();
    install(
        "one",
        H2hProperties.Environment.TEST,
        new TreasuryProcessingProperties(null, null, 3, null, null));
    connect(stpIntegration);
  }

  private void uninstallStp() {
    stpIntegration =
        new StpIntegrationService(
            new StaticListableBeanFactory().getBeanProvider(StpProperties.class),
            new StaticListableBeanFactory().getBeanProvider(StpProvider.class));
  }

  private TreasuryProcessingService.Attempt attemptLater(Duration later) {
    pass(later);
    return attempt(Job.AGENT_CYCLE);
  }

  private void clockForward() {
    pass(Duration.ofSeconds(1));
  }

  private Issue issue(IssueKind kind) {
    return issues().stream().filter(i -> i.kind() == kind).findFirst().orElseThrow();
  }

  private void close(Issue issue, Resolution resolution) {
    recovery.close(issue.id(), issue.version(), resolution, "Confirmed by telephone");
  }

  private static void when(AppUser user, String... permissions) {
    for (String permission : permissions)
      org.mockito.Mockito.doNothing().when(user).validateHasPermissionTo(permission);
  }
}
