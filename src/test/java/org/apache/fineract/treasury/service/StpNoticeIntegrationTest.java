/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpData.Movement;
import org.apache.fineract.treasury.service.StpData.Receipt;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Issue;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingMonitor.Filter;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;

/** Notices of STP: their proof of origin, and the deposits they report. */
class StpNoticeIntegrationTest extends StpSupport {
  private static final Window PAGE = new Window(0, 50, null, "ASC");

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void aDepositIsRecordedForItsCustomerAndNotCredited(String level) {
    isolation(level);
    assertEquals(new Receipt(1, 0), notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE)));
    assertEquals(0, count("m_treasury_transaction"), "the notice itself records nothing");
    var run = agent();
    assertEquals(RunStatus.COMPLETED, run.status(), () -> "" + outcomes(run));
    assertEquals(1, run.transactionsProcessed());

    var movement = movements().getFirst();
    var recorded = movement.transaction();
    assertEquals(TreasuryTransactionType.STP_INCOMING, recorded.type());
    assertEquals(TreasuryClassification.CUSTOMER, recorded.classification());
    assertEquals(TreasuryDirection.INCOMING, recorded.direction());
    assertEquals(TreasuryExecutionMode.EXTERNAL, recorded.executionMode());
    assertEquals(NORTH_CLIENT, recorded.clientId());
    assertEquals(NORTH, recorded.officeId());
    assertEquals(money("75.500000"), recorded.amount());
    assertEquals("MXN", recorded.currencyCode());
    assertEquals(TODAY, recorded.businessDate());
    assertEquals("SAVINGS-20", recorded.destinationAccountReference());
    assertEquals("ORIGIN-0772", recorded.sourceAccountReference());
    assertEquals("T-1", recorded.externalReference());
    assertEquals("T-1", movement.trackingReference());
    assertEquals("SYN-IN-D-1", movement.providerReference());
    assertEquals("SYN-PAID", movement.providerStatus());
    // STP says so, which settles nothing.
    assertEquals(TreasuryProcessingStatus.ACCEPTED, recorded.processingStatus());
    assertEquals(TreasuryReconciliationStatus.PENDING, recorded.reconciliationStatus());

    var event = stpMonitor.movement(recorded.id()).events().getFirst();
    assertEquals(EventStatus.APPLIED, event.status());
    assertEquals("****0206", event.destinationAccount());
    assertEquals("Synthetic Sender", event.sourceName());
    assertEquals("Payment", event.concept());
    assertEquals(List.of(), problems());
  }

  @Test
  void aRepeatedNoticeCountsOnce() throws Exception {
    var deposit = deposit("D-1", "T-1", "75.50", NORTH_CLABE);
    notice(deposit);
    assertEquals(new Receipt(0, 1), notice(deposit));
    agent();
    assertEquals(new Receipt(0, 1), notice(deposit));
    assertEquals(new Receipt(1, 1), notice(deposit, deposit("D-2", "T-2", "5", NORTH_CLABE)));
    agent();
    assertEquals(2, count("m_treasury_transaction"));

    byte[] body = body(deposit("D-3", "T-3", "9", NORTH_CLABE));
    List<Callable<Receipt>> calls = new ArrayList<>();
    for (int i = 0; i < 6; i++) calls.add(() -> deliver(body, stp.sign(body)));
    var results = together(gateway, calls);
    assertTrue(results.stream().allMatch(Receipt.class::isInstance), results::toString);
    assertEquals(1, results.stream().mapToInt(r -> ((Receipt) r).received()).sum());
    assertEquals(1, count("m_treasury_stp_event WHERE event_key = 'D-3'"));
  }

  /** The first statement stays. Another one under the same identifier replaces nothing. */
  @Test
  void anIdentifierCannotStandForSomethingElse() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    assertThrows(
        TreasuryErrors.Conflict.class,
        () ->
            notice(
                deposit("D-1", "T-1", "7550.00", NORTH_CLABE),
                deposit("D-2", "T-2", "5", NORTH_CLABE)));
    agent();
    assertEquals(
        List.of(money("75.500000"), money("5.000000")),
        movements().stream().map(m -> m.transaction().amount()).toList(),
        "the contradiction did not make the other event disappear");
    assertEquals(1, blocked());
  }

  @Test
  void onlyAnAuthenticNoticeIsRead() {
    byte[] body = body(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    for (String signature : new String[] {null, "", "0".repeat(64), stp.sign(new byte[] {1})})
      refused("message.not.authentic", () -> deliver(body, signature));
    byte[] altered =
        new String(body, StandardCharsets.UTF_8)
            .replace("75.50", "95.50")
            .getBytes(StandardCharsets.UTF_8);
    refused("message.not.authentic", () -> deliver(altered, stp.sign(body)));
    assertEquals(5, blocked());
    assertEquals(0, count("m_treasury_stp_event"));

    byte[] malformed = "{\"events\":[{}]}".getBytes(StandardCharsets.UTF_8);
    refused("message.not.readable", () -> deliver(malformed, stp.sign(malformed)));
    byte[] precise = body(deposit("D-1", "T-1", "0.0000001", NORTH_CLABE));
    refused("message.not.readable", () -> deliver(precise, stp.sign(precise)));
    byte[] large = new byte[4097];
    invalid("body", () -> deliver(large, stp.sign(large)));
    invalid("body", () -> deliver(new byte[0], ""));
    assertEquals(0, count("m_treasury_stp_event"));
    String evidence =
        jdbc.queryForObject(
            "SELECT string_agg(COALESCE(details_json, '') || COALESCE(reason, ''), ' ') FROM"
                + " m_treasury_audit_event WHERE resource_type = 'STP_EVENT'",
            String.class);
    assertFalse(evidence.contains(NORTH_CLABE), "refused messages are only known by their digest");
  }

  @Test
  void onlyThePermittedUserOfTheHeadOfficeDeliversNotices() {
    byte[] body = body(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    for (var nobody : List.of(maker, checker, supervisor, system)) {
      gateway = nobody;
      denied(() -> deliver(body, stp.sign(body)));
    }
    gateway = user(9, NORTH, ".2.", TreasuryAccess.RECEIVE_STP);
    refused("head.office.required", () -> deliver(body, stp.sign(body)));
    gateway = user(9, HEAD_OFFICE, ".", TreasuryAccess.RECEIVE_STP);
    enableStp(Map.of("stp.enabled", false));
    refused("stp.not.available", () -> deliver(body, stp.sign(body)));
    assertEquals(0, count("m_treasury_stp_event"));
  }

  @ParameterizedTest
  @CsvSource({
    "999180000000000772, '', ACCOUNT_NOT_FOUND",
    "'', '', ACCOUNT_NOT_FOUND",
    "999180000000000206, UPDATE m_savings_account SET client_id = NULL, ACCOUNT_WITHOUT_CUSTOMER",
    "999180000000000206, UPDATE m_savings_account SET group_id = 7, ACCOUNT_WITHOUT_CUSTOMER",
    "999180000000000206, UPDATE m_savings_account SET status_enum = 600, ACCOUNT_NOT_ACTIVE",
    "999180000000000206, UPDATE m_client SET status_enum = 600, CUSTOMER_NOT_ACTIVE",
    "999180000000000206, UPDATE m_savings_account SET currency_code = 'USD',"
        + " ACCOUNT_CURRENCY_MISMATCH",
    "999180000000000206, UPDATE m_savings_account SET external_id = '999180000000000206',"
        + " ACCOUNT_AMBIGUOUS"
  })
  void moneyWhoseOwnerIsNotCertainWaitsForAPerson(String to, String change, String code) {
    if (!change.isBlank()) jdbc.execute(change);
    notice(deposit("D-1", "T-1", "75.50", to));
    var run = agent();
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, run.status());
    var movement = movements().getFirst();
    assertEquals(TreasuryClassification.UNCLASSIFIED, movement.transaction().classification());
    assertNull(movement.transaction().clientId(), "nobody was guessed");
    assertEquals(HEAD_OFFICE, movement.transaction().officeId());
    assertEquals(money("75.500000"), movement.transaction().amount(), "but the money is recorded");
    assertEquals(code, movement.reviewCode());
    assertEquals(List.of("STP_EVENT:" + code + ":OPEN"), problems());
  }

  @Test
  void aDepositIsIdentifiedAfterItsAccountWasCorrected() {
    jdbc.update("UPDATE m_savings_account SET external_id = NULL WHERE id = ?", NORTH_SAVINGS);
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    agent();
    var unmatched = movements().getFirst().transaction();
    jdbc.update(
        "UPDATE m_savings_account SET external_id = ? WHERE id = ?", NORTH_CLABE, NORTH_SAVINGS);
    var issue = issues().getFirst();
    assertTrue(issue.retryable());
    assertEquals(unmatched.id(), issue.stp().transactionId());
    as(supervisor);
    recovery.retry(issue.id(), issue.version(), "The account has its number now");
    agent();
    var movement = movements().getFirst();
    assertEquals(unmatched.id(), movement.transaction().id(), "the same movement");
    assertEquals(NORTH_CLIENT, movement.transaction().clientId());
    assertEquals(NORTH, movement.transaction().officeId());
    assertEquals(TreasuryTransactionType.STP_INCOMING, movement.transaction().type());
    assertEquals("SAVINGS-20", movement.transaction().destinationAccountReference());
    assertNull(movement.reviewCode());
    assertEquals(List.of("STP_EVENT:ACCOUNT_NOT_FOUND:CLOSED"), problems());
    as(maker);
    assertTrue(
        trail(Resource.TRANSACTION, unmatched.id())
            .contains("TRANSACTION_CLASSIFIED:CLASSIFICATION:UNCLASSIFIED>STP_INCOMING"));
  }

  /** Income of the institution arrives on the same channel, and a person can say so. */
  @Test
  void aPersonCanClassifyWhatBelongsToTheInstitution() {
    notice(deposit("D-1", "T-1", "75.50", "999180000000000772"));
    agent();
    var movement = movements().getFirst().transaction();
    as(maker);
    refused(
        "classification.contradicted",
        () ->
            transactions.classify(
                movement.id(),
                movement.version(),
                TreasuryTransactionType.STP_INCOMING,
                "A customer, but which?"));
    transactions.classify(
        movement.id(), movement.version(), TreasuryTransactionType.OPERATIONAL_INCOME, "Interest");
    var issue = issues().getFirst();
    as(supervisor);
    recovery.retry(issue.id(), issue.version(), "Classified by hand");
    agent();
    assertEquals(
        TreasuryTransactionType.OPERATIONAL_INCOME, movements().getFirst().transaction().type());
    assertEquals(List.of("STP_EVENT:ACCOUNT_NOT_FOUND:CLOSED"), problems());
  }

  @Test
  void whatIsNotAnAppliedDepositIsNoMovement() {
    var pending = deposit("D-1", "T-1", "75.50", NORTH_CLABE);
    pending.put("status", "SYN-WAIT");
    var strange = deposit("D-2", "T-2", "75.50", NORTH_CLABE);
    strange.put("status", "SYN-WHATEVER");
    var empty = deposit("D-3", "T-3", "0", NORTH_CLABE);
    var euros = deposit("D-4", "T-4", "10", NORTH_CLABE);
    euros.put("currency", "EUR");
    notice(pending, strange, empty, euros);
    agent();
    assertEquals(0, count("m_treasury_transaction"));
    assertEquals(
        List.of(
            "STP_EVENT:AMOUNT_MISSING:OPEN",
            "STP_EVENT:CURRENCY_NOT_CONFIGURED:OPEN",
            "STP_EVENT:DEPOSIT_IN_PROCESS:OPEN",
            "STP_EVENT:DEPOSIT_UNRECOGNIZED:OPEN"),
        problems().stream().sorted().toList());
    as(supervisor);
    var kept = stpMonitor.events(TODAY, Kind.DEPOSIT, EventStatus.REVIEW, null, PAGE);
    assertEquals(4, kept.getTotalFilteredRecords(), "none of them disappears");
    assertEquals(1, stpMonitor.events(null, null, null, "T-4", PAGE).getTotalFilteredRecords());
    var filter = new Filter(TODAY, null, null, "EUR", null, 0, 50, null, null);
    assertEquals(1, monitor.issues(filter, null, null).getTotalFilteredRecords());
  }

  /** The same transfer reported under a second identifier must not count twice. */
  @Test
  void aDepositThatLooksLikeAnEarlierOneWaits() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    agent();
    notice(deposit("D-2", "T-1", "75.50", NORTH_CLABE));
    agent();
    assertEquals(1, count("m_treasury_transaction"));
    assertEquals(List.of("STP_EVENT:POSSIBLE_DUPLICATE:OPEN"), problems());
    Issue issue = issues().getFirst();
    as(supervisor);
    refused("issue.not.retryable", () -> recovery.retry(issue.id(), issue.version(), "Again"));
    recovery.close(
        issue.id(), issue.version(), Resolution.ANSWER_APPLIED, "STP confirmed two transfers");
    assertEquals(2, count("m_treasury_transaction"));
    assertEquals(List.of("STP_EVENT:POSSIBLE_DUPLICATE:CLOSED"), problems());
    agent();
    assertEquals(2, count("m_treasury_transaction"));
  }

  @Test
  void aConfirmedDepositOfAnUnknownCustomerStillNeedsAPerson() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    agent();
    jdbc.update("UPDATE m_savings_account SET external_id = NULL");
    notice(deposit("D-2", "T-1", "75.50", NORTH_CLABE));
    agent();
    Issue issue = issues().getFirst();
    as(supervisor);
    recovery.close(
        issue.id(), issue.version(), Resolution.ANSWER_APPLIED, "STP confirmed two transfers");
    agent();
    assertEquals(2, count("m_treasury_transaction"));
    assertEquals(List.of("STP_EVENT:ACCOUNT_NOT_FOUND:OPEN"), problems());
  }

  @Test
  void movementsAreFoundByEveryReference() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE), deposit("D-2", "T-2", "5", SOUTH_CLABE));
    agent();
    var payment = payments.create(transfer(key(), "10"));
    as(supervisor);
    assertEquals(3, search(null, null, null, null).size());
    assertEquals(1, search(TreasuryDirection.OUTGOING, null, null, null).size());
    assertEquals(2, search(null, NORTH_CLIENT, null, null).size());
    assertEquals(1, search(null, null, payment.internalReference(), null).size());
    assertEquals(1, search(null, null, null, "T-2").size());
    assertEquals(1, search(null, null, null, "SYN-IN-D-1").size());
    as(north);
    assertEquals(2, search(null, null, null, null).size(), "an office sees its own customers");
    denied(() -> search(null, NORTH_CLIENT, null, null));
    refused("head.office.required", () -> stpMonitor.events(null, null, null, null, PAGE));
    as(gateway);
    denied(() -> search(null, null, null, null));
    as(supervisor);
    invalid(
        "orderBy",
        () -> stpMonitor.events(null, null, null, null, new Window(0, 50, "source_account", null)));
    invalid(
        "pagination",
        () -> stpMonitor.events(null, null, null, null, new Window(0, 201, null, null)));
  }

  @Test
  void whatStpSaidCannotBeRewritten() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    agent();
    for (String statement :
        List.of(
            "UPDATE m_treasury_stp_event SET amount = 1",
            "UPDATE m_treasury_stp_event SET destination_account = NULL",
            "UPDATE m_treasury_stp_event SET meaning = 'REJECTED'",
            "UPDATE m_treasury_stp_event SET status = 'RECEIVED'",
            "DELETE FROM m_treasury_stp_event"))
      assertThrows(DataAccessException.class, () -> jdbc.update(statement), statement);
  }

  /** Two tenants can receive the same reference, and neither sees the other's. */
  @Test
  void tenantsShareNothing() {
    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    agent();
    tenant("two");
    assertEquals(0, count("m_treasury_stp_event"));
    assertEquals(0, count("m_treasury_transaction"));
  }

  private int blocked() {
    return count(
        "m_treasury_audit_event WHERE event_type = 'ATTEMPT_BLOCKED' AND resource_type ="
            + " 'STP_EVENT'");
  }

  private List<Movement> movements() {
    as(supervisor);
    return search(null, null, null, null);
  }

  private List<Movement> search(
      TreasuryDirection direction, Long clientId, String reference, String external) {
    return stpMonitor
        .movements(
            new StpMonitor.Filter(
                TODAY, direction, clientId, null, null, null, null, reference, external, null,
                null),
            PAGE)
        .getPageItems();
  }
}
