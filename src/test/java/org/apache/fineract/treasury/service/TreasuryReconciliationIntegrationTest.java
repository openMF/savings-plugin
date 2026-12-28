/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Blocker;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordResolution;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Statements of a synthetic bank, from their file to the movements they settle. */
class TreasuryReconciliationIntegrationTest extends TreasuryProcessingSupport {
  private static final Map<String, Object> RULE =
      Map.of("reconciliation", Map.of("settlementRule", FixtureRule.VERSION));
  private static final Window ALL_ROWS = new Window(0, 200, null, "ASC");

  private FixtureRule rule;

  @Override
  String statementLayout() {
    return "TEST-ST-1";
  }

  @Override
  void installRules(StaticListableBeanFactory beans) {
    rule = new FixtureRule(jdbc);
    beans.addBean("rule", rule);
  }

  private Run next() {
    pass(Duration.ofMinutes(15));
    return agent();
  }

  /** Payments that the bank reports as applied, which proves nothing about the account. */
  private TreasuryBatch accepted(String... amounts) {
    var batch = authorized(amounts);
    next();
    var lines = new ArrayList<String>();
    for (int i = 0; i < amounts.length; i++)
      lines.add(reference(batch, i) + "|" + bank(batch, i) + "|YA|" + amounts[i]);
    answer(key() + ".RES", fileOf(batch), lines.toArray(String[]::new));
    next();
    assertEquals(TreasuryProcessingStatus.ACCEPTED, statusOf(batch));
    return batch;
  }

  private static String bank(TreasuryBatch batch, int line) {
    return "BNK-" + batch.id() + "-" + line;
  }

  /** What the statement says about a payment of today from the account of customers. */
  private String debit(TreasuryBatch batch, int line, String amount, String number) {
    return reference(batch, line)
        + "|"
        + bank(batch, line)
        + "||"
        + amount
        + "|MXN|O|BANORTE-CUSTOMERS|"
        + TODAY
        + "|"
        + number
        + "|F";
  }

  private void statement(String name, String... lines) {
    answer(name, null, lines);
  }

  private List<StatementRecord> records() {
    var previous = security.authenticatedUser();
    as(operator);
    var all = reconciled.records(none(), null, null, null, ALL_ROWS).getPageItems();
    as(previous);
    return all;
  }

  private static TreasuryReconciliationMonitor.Filter none() {
    return new TreasuryReconciliationMonitor.Filter(
        null, null, null, null, null, null, null, null, null, null);
  }

  private static String state(StatementRecord entry) {
    return entry.status() + (entry.reasonCode() == null ? "" : ":" + entry.reasonCode());
  }

  private List<String> states() {
    return records().stream().map(TreasuryReconciliationIntegrationTest::state).toList();
  }

  private long id(TreasuryBatch batch, int line) {
    return jdbc.queryForObject(
        "SELECT transaction_id FROM m_treasury_batch_item WHERE batch_id = ? AND line_number = ?",
        Long.class,
        batch.id(),
        line + 1);
  }

  /** Processing and reconciliation of a movement. */
  private String movement(long id) {
    return jdbc.queryForObject(
        "SELECT processing_status || '/' || reconciliation_status FROM m_treasury_transaction WHERE"
            + " id = ?",
        String.class,
        id);
  }

  private List<Blocker> blockers(long id) {
    var previous = security.authenticatedUser();
    as(operator);
    var blockers = reconciled.transaction(id).movement().blockers();
    as(previous);
    return blockers;
  }

  private int postings() {
    return count("acc_gl_journal_entry WHERE transaction_id LIKE 'TRX-%'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void aPaymentIsSettledByAStatementAndAnApprovedRuleAndByNothingElse(String isolation) {
    isolation(isolation);
    var batch = accepted("10", "20");
    assertEquals("ACCEPTED/PENDING", movement(id(batch, 0)));
    assertEquals(
        List.of(Blocker.MATCH_NOT_CONFIRMED, Blocker.SETTLEMENT_RULE_NOT_APPROVED),
        blockers(id(batch, 0)));

    statement("d1.SYM", debit(batch, 0, "10", "E-1"), debit(batch, 1, "20.00", "E-2"));
    var run = next();
    assertEquals(
        List.of("RECONCILIATION:SUCCEEDED"), outcomes(run, Stage.RECONCILIATION), "both matched");
    assertEquals(List.of("MATCHED", "MATCHED"), states());
    assertEquals("ACCEPTED/SUGGESTED", movement(id(batch, 0)), "a match settles nothing");
    assertEquals(List.of(Blocker.SETTLEMENT_RULE_NOT_APPROVED), blockers(id(batch, 0)));
    assertEquals(0, postings());
    assertEquals(List.of(), outcomes(next(), Stage.RECONCILIATION), "nothing left to do");

    enable(RULE);
    run = next();
    assertEquals(RunStatus.COMPLETED, run.status());
    assertEquals(2, run.transactionsProcessed());
    for (int line = 0; line < 2; line++) {
      assertEquals("SETTLED/RECONCILED", movement(id(batch, line)));
      assertEquals(List.of(), blockers(id(batch, line)));
    }
    assertEquals(TreasuryProcessingStatus.SETTLED, statusOf(batch), "the batch follows its lines");
    assertEquals(
        List.of("-10.000000", "-20.000000"),
        jdbc.queryForList(
            "SELECT amount::text FROM acc_gl_journal_entry WHERE transaction_id LIKE 'TRX-%' ORDER"
                + " BY id",
            String.class));
    as(operator);
    var detail = reconciled.transaction(id(batch, 0));
    assertEquals(List.of("JE-" + reference(batch, 0)), detail.settlement().postingReferences());
    assertEquals(FixtureRule.VERSION, detail.settlement().ruleVersion());
    assertEquals(run.id(), detail.settlement().runId());
    assertEquals(detail.records().getFirst().id(), detail.settlement().recordId());
    assertEquals(
        List.of(
            "ITEM_RESULT_RECORDED:PROCESSING:TRANSMITTED>ACCEPTED",
            "STATUS_CHANGED:RECONCILIATION:PENDING>SUGGESTED",
            "SETTLEMENT_BOOKED",
            "ITEM_RESULT_RECORDED:PROCESSING:ACCEPTED>SETTLED",
            "STATUS_CHANGED:RECONCILIATION:SUGGESTED>RECONCILED"),
        trail(Resource.TRANSACTION, id(batch, 0)).stream()
            .dropWhile(event -> !event.contains(">ACCEPTED"))
            .toList());

    // The bank repeats the whole statement under another name, and nothing happens again.
    statement("d1-again.SYM", debit(batch, 0, "10", "E-1"), debit(batch, 1, "20", "E-2"));
    next();
    next();
    assertEquals(
        List.of("MATCHED", "MATCHED", "DUPLICATE:ENTRY_REPEATED", "DUPLICATE:ENTRY_REPEATED"),
        states());
    assertEquals(2, postings());
    remember();
  }

  @Test
  void theOrderOfTheLinesDecidesNothing() {
    enable(RULE);
    var batch = accepted("100", "50");
    // First what contradicts each payment, then what confirms it.
    statement(
        "d1.SYM",
        debit(batch, 0, "60", "E-1"),
        debit(batch, 1, "50", "E-2").replace("|O|", "|I|"),
        debit(batch, 0, "100", "E-3"),
        debit(batch, 1, "50", "E-4"));
    var run = next();
    assertEquals(
        List.of("RECONCILIATION:REVIEW_REQUIRED:STATEMENTS_NEED_REVIEW"),
        outcomes(run, Stage.RECONCILIATION));
    assertEquals(
        List.of(
            "DISCREPANCY:AMOUNT_PARTIAL", "DISCREPANCY:DIRECTION_MISMATCH", "MATCHED", "MATCHED"),
        states().stream()
            .map(s -> s.replaceAll("DIRECTION_MISMATCH.*", "DIRECTION_MISMATCH"))
            .toList());
    assertEquals("ACCEPTED/SUGGESTED", movement(id(batch, 0)), "the match stands");
    assertEquals(List.of(Blocker.DISCREPANCY_OPEN), blockers(id(batch, 0)));
    assertEquals(0, postings(), "an open contradiction keeps it from being settled");

    as(operator);
    var partial = records().getFirst();
    reconciliation.resolve(
        partial.id(), partial.version(), RecordResolution.EXPLAINED, "Corrected by the bank");
    next();
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 0)));
    assertEquals("ACCEPTED/SUGGESTED", movement(id(batch, 1)));
    assertEquals(1, postings());
    remember();
  }

  @Test
  void onlyAFinalEntrySettles() {
    enable(RULE);
    var batch = accepted("10", "20");
    String first = debit(batch, 0, "10", "E-1").replace("|F", "");
    String second = debit(batch, 1, "20", "E-2").replace("|F", "");
    statement("noon.MT942", first, second);
    next();
    assertEquals(List.of("MATCHED", "MATCHED"), states());
    assertEquals(List.of(Blocker.EVIDENCE_NOT_BOOKED), blockers(id(batch, 0)));
    // Another kind of statement confirms one, and the same kind books the other one.
    statement("day.SYM", debit(batch, 0, "10", "S-1"));
    // Not "night": a name that starts with NI is that of a payroll file, which is refused.
    statement("evening.MT942", second + "|F");
    next();
    assertEquals(
        List.of("DUPLICATE:ENTRY_REPEATED", "MATCHED", "MATCHED", "MATCHED"),
        states().stream().sorted().toList());
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 0)));
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 1)));
    assertEquals(2, postings(), "two confirmations of one payment book it once");
    remember();
  }

  @Test
  void aStatementCanArriveBeforeTheAnswer() {
    enable(RULE);
    var batch = authorized("10");
    next();
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    next();
    assertEquals(List.of("SUGGESTED:MOVEMENT_NOT_ANSWERED"), states());
    assertEquals("TRANSMITTED/SUGGESTED", movement(id(batch, 0)));
    assertEquals(List.of(), outcomes(next(), Stage.RECONCILIATION), "it waits quietly");
    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|" + bank(batch, 0) + "|YA|10");
    next();
    assertEquals(List.of("MATCHED"), states());
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 0)));
    remember();
  }

  @Test
  void whatTheBankRejectedIsNeverSettledByAStatement() {
    enable(RULE);
    var batch = authorized("10");
    next();
    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|" + bank(batch, 0) + "|NO|10");
    next();
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    next();
    assertEquals(List.of("DISCREPANCY:MOVEMENT_NOT_PAID"), states());
    assertEquals("REJECTED/DISCREPANCY", movement(id(batch, 0)));
    as(operator);
    var entry = records().getFirst();
    refused(
        "match.contradicted",
        () -> reconciliation.confirm(entry.id(), entry.version(), id(batch, 0), "It was paid"));
    assertEquals(0, postings());
  }

  @Test
  void whatTreasuryDoesNotKnowIsNeverGuessed() {
    enable(RULE);
    var batch = accepted("10", "10");
    statement(
        "d1.SYM",
        // The same amount on the same day, without a reference.
        "|||10|MXN|O|BANORTE-CUSTOMERS|" + TODAY + "|E-1|F",
        "TRX-NONE|BNK-NONE||10|MXN|O|BANORTE-CUSTOMERS|" + TODAY + "|E-2|F",
        "|FEE-1||5.80|MXN|O|BANORTE-OPERATING|" + TODAY + "|E-3|F",
        reference(batch, 0) + "|||10|MXN|O||" + TODAY + "|E-4|F");
    next();
    assertEquals(
        List.of(
            "UNMATCHED:REFERENCE_MISSING",
            "UNMATCHED:MOVEMENT_NOT_FOUND",
            "UNMATCHED:MOVEMENT_NOT_FOUND",
            "UNMATCHED:EVIDENCE_INCOMPLETE"),
        states());
    assertEquals("ACCEPTED/PENDING", movement(id(batch, 0)));

    as(operator);
    var anonymous = reconciled.record(records().getFirst().id());
    assertEquals(
        List.of(id(batch, 0), id(batch, 1)),
        anonymous.candidates().stream().map(c -> c.transaction().id()).toList());
    assertTrue(
        anonymous.candidates().stream()
            .allMatch(c -> !c.referenceAgrees() && c.confirmable() && !c.rejected()));
    assertNull(anonymous.candidates().getFirst().transaction().clientId(), "needs READ_CLIENT");
    var incomplete = records().get(3);
    refused(
        "match.contradicted",
        () ->
            reconciliation.confirm(
                incomplete.id(), incomplete.version(), id(batch, 0), "Surely this one"));

    // The fee belongs to no movement, and that can be said.
    var fee = records().get(2);
    reconciliation.resolve(fee.id(), fee.version(), RecordResolution.EXPLAINED, "Monthly fee");
    assertEquals(RecordStatus.EXPLAINED, reconciled.record(fee.id()).record().status());
    statement("d1b.SYM", "|FEE-1||5.80|MXN|O|BANORTE-OPERATING|" + TODAY + "|E-3|F");
    next();
    assertEquals("DUPLICATE:ENTRY_REPEATED", states().getLast(), "it stays explained");

    var entry = anonymous.record();
    reconciliation.confirm(entry.id(), entry.version(), id(batch, 1), "The bank confirmed it");
    assertEquals("ACCEPTED/SUGGESTED", movement(id(batch, 1)), "a person settles nothing either");
    assertEquals(0, postings());
    next();
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 1)));
    assertEquals("ACCEPTED/PENDING", movement(id(batch, 0)));
    as(operator);
    assertEquals(
        List.of(
            "STATEMENT_DECIDED:RECONCILIATION:RECEIVED>UNMATCHED",
            "STATEMENT_DECIDED:RECONCILIATION:UNMATCHED>MATCHED"),
        trail(Resource.STATEMENT_RECORD, entry.id()));
    var history = reconciled.history(entry.id(), 0, 50);
    assertEquals("The bank confirmed it", history.getLast().reason());
    assertTrue(history.getLast().details().toString().contains("REFERENCE_MISSING"));
    remember();
  }

  @Test
  void aMovementRecordedLaterFindsItsEntry() {
    enable(RULE);
    statement("d1.SYM", "|SENDER-9||50.25|MXN|I|BANORTE-CUSTOMERS|" + TODAY + "|E-1|F");
    next();
    assertEquals(List.of("UNMATCHED:MOVEMENT_NOT_FOUND"), states());
    as(maker);
    long deposit =
        transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "SENDER-9")).id();
    assertEquals("DRAFT/PENDING", movement(deposit));
    system =
        user(
            7,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.CREATE_TRANSACTION,
            TreasuryAccess.RECONCILE_TRANSACTION);
    next();
    assertEquals(List.of("MATCHED"), states());
    assertEquals("SETTLED/RECONCILED", movement(deposit), "the statement is the bank's answer");
    assertEquals(1, postings());
    remember();
  }

  @Test
  void aPersonDecidesWithAReasonAndWithoutAPartInTheMovement() {
    var batch = accepted("10", "20");
    statement(
        "d1.SYM",
        debit(batch, 0, "10", "E-1").replace("" + TODAY, "" + TODAY.plusDays(3)),
        debit(batch, 1, "19", "E-2"));
    next();
    assertEquals(List.of("SUGGESTED:DATE_DIFFERS", "DISCREPANCY:AMOUNT_PARTIAL"), states());
    assertEquals("ACCEPTED/DISCREPANCY", movement(id(batch, 1)));
    var late = records().get(0);
    var partial = records().get(1);
    long first = id(batch, 0), second = id(batch, 1);

    as(maker);
    denied(() -> reconciliation.confirm(late.id(), late.version(), first, "Fine"));
    as(north);
    refused(
        "head.office.required",
        () -> reconciliation.confirm(late.id(), late.version(), first, "Fine"));
    // Somebody who prepared the payment, and has the permission too.
    as(user(1, HEAD_OFFICE, ".", TreasuryAccess.READ, TreasuryAccess.RECONCILE_TRANSACTION));
    refused(
        "self.approval", () -> reconciliation.confirm(late.id(), late.version(), first, "Fine"));
    assertEquals(
        1, count("m_treasury_audit_event WHERE event_type = 'ATTEMPT_BLOCKED' AND actor_id = 1"));

    as(operator);
    for (String reason : new String[] {null, " "})
      invalid("reason", () -> reconciliation.confirm(late.id(), late.version(), first, reason));
    refused(
        "match.contradicted",
        () -> reconciliation.confirm(partial.id(), partial.version(), second, "Close enough"));
    refused(
        "match.contradicted",
        () -> reconciliation.confirm(late.id(), late.version(), second, "The other one"));
    assertThrows(
        TreasuryErrors.NotFound.class,
        () -> reconciliation.confirm(late.id(), late.version(), 999, "Nobody"));

    reconciliation.confirm(late.id(), late.version(), first, "Weekend at the bank");
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> reconciliation.confirm(late.id(), late.version(), first, "Again"));
    var matched = reconciled.record(late.id()).record();
    assertEquals(RecordStatus.MATCHED, matched.status());
    refused(
        "record.closed",
        () -> reconciliation.confirm(late.id(), matched.version(), first, "Again"));

    // It can be undone until the movement is settled, and is then not proposed again.
    reconciliation.reject(late.id(), matched.version(), first, "It was another payment");
    assertEquals("ACCEPTED/PENDING", movement(first));
    refused(
        "record.not.evaluated",
        () ->
            reconciliation.confirm(
                late.id(), reconciled.record(late.id()).record().version(), first, "Hasty"));
    next();
    assertEquals("UNMATCHED:MOVEMENT_NOT_FOUND", states().getFirst());
    assertEquals(List.of(), outcomes(next(), Stage.RECONCILIATION), "nor looked at again");
    as(operator);
    assertTrue(reconciled.record(late.id()).candidates().getFirst().rejected());

    // The discrepancy of the other one ends in two steps: its entry, and then the movement.
    long version = transactions.find(second).version();
    refused("records.open", () -> reconciliation.resolveMovement(second, version, "Settled"));
    reconciliation.dispute(partial.id(), partial.version(), Finding.OTHER, "Asked the bank");
    var disputed = reconciled.record(partial.id()).record();
    assertEquals(Finding.OTHER, disputed.reasonCode());
    reconciliation.resolve(
        partial.id(), disputed.version(), RecordResolution.EXPLAINED, "An entry of another client");
    assertEquals("ACCEPTED/DISCREPANCY", movement(second));
    reconciliation.resolveMovement(second, version, "The bank corrected it");
    assertEquals("ACCEPTED/SUGGESTED", movement(second));
    refused(
        "discrepancy.not.open", () -> reconciliation.resolveMovement(second, version + 1, "Again"));
    reconciliation.disputeMovement(second, version + 1, "It is missing on the statement");
    assertEquals("ACCEPTED/DISCREPANCY", movement(second));
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> reconciliation.resolveMovement(second, version + 1, "Stale"));
  }

  @Test
  void whatWasSettledStaysMatched() {
    enable(RULE);
    var batch = accepted("10");
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    next();
    as(operator);
    var entry = records().getFirst();
    refused(
        "match.settled",
        () -> reconciliation.reject(entry.id(), entry.version(), id(batch, 0), "A mistake"));
    long version = transactions.find(id(batch, 0)).version();
    refused(
        "reconciliation.not.allowed",
        () -> reconciliation.disputeMovement(id(batch, 0), version, "A mistake"));
    // A second debit for the same payment is an alarm, and changes nothing that was booked.
    statement("d2.SYM", debit(batch, 0, "10", "E-2"));
    next();
    assertEquals(List.of("MATCHED", "DISCREPANCY:MOVEMENT_ALREADY_MATCHED"), states());
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 0)));
    assertEquals(1, postings());
    remember();
  }

  @Test
  void theBankCannotGiveOneNumberTwice() {
    var batch = accepted("10", "20");
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    next();
    statement(
        "d2.SYM",
        debit(batch, 1, "20", "E-1"),
        // Numbers start again every day.
        debit(batch, 1, "20", "E-1").replace("" + TODAY, "" + TODAY.plusDays(1)));
    next();
    assertEquals(
        List.of("MATCHED", "DISCREPANCY:ENTRY_CONTRADICTED", "SUGGESTED:DATE_DIFFERS"), states());
    assertEquals(records().get(0).id(), records().get(1).earlierRecordId());
    var unnumbered = accepted("30");
    String line = debit(unnumbered, 0, "30", "");
    statement("d3.SYM", line, line);
    next();
    assertEquals(List.of("MATCHED", "DISCREPANCY:POSSIBLE_DUPLICATE"), states().subList(3, 5));
    statement("d4.SYM", line, line);
    next();
    assertEquals(
        List.of("DUPLICATE:ENTRY_REPEATED", "DUPLICATE:ENTRY_REPEATED"), states().subList(5, 7));
  }

  @Test
  void aServerThatStopsWhileBookingLeavesNothingBehind() {
    enable(RULE);
    var batch = accepted("10", "20");
    statement("d1.SYM", debit(batch, 0, "10", "E-1"), debit(batch, 1, "20", "E-2"));
    rule.afterwards =
        () -> {
          if (postings() == 2) throw new ServerStopped();
        };
    pass(Duration.ofMinutes(15));
    assertThrows(ServerStopped.class, () -> attempt(Job.AGENT_CYCLE));
    assertEquals(1, postings(), "the first one was committed, the second one was not");
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 0)));
    assertEquals("ACCEPTED/SUGGESTED", movement(id(batch, 1)));
    rule.afterwards = () -> {};
    pass(Duration.ofMinutes(31));
    next();
    assertEquals("SETTLED/RECONCILED", movement(id(batch, 1)));
    next();
    assertEquals(2, postings());
    assertEquals(2, count("m_treasury_settlement"));
    remember();
  }

  @Test
  void aRuleThatFailsIsTriedAgainAndOneThatRefusesWaitsForAPerson() {
    enable(RULE);
    var batch = accepted("10");
    long id = id(batch, 0);
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    rule.afterwards =
        () -> {
          throw new IllegalStateException("Synthetic customer 10 cannot be read");
        };
    var run = next();
    assertEquals(
        List.of("RECONCILIATION:SUCCEEDED", "RECONCILIATION:RETRY_SCHEDULED:UNEXPECTED_ERROR"),
        outcomes(run, Stage.RECONCILIATION));
    assertEquals("ACCEPTED/SUGGESTED", movement(id));
    assertEquals(0, postings());

    rule.afterwards =
        () -> {
          throw TreasuryErrors.refused("account.closed", "Synthetic Customer has no account.");
        };
    run = next();
    assertEquals(
        List.of("RECONCILIATION:REVIEW_REQUIRED:SETTLEMENT_REFUSED"),
        outcomes(run, Stage.RECONCILIATION));
    assertEquals("ACCEPTED/DISCREPANCY", movement(id));
    assertEquals(List.of(Blocker.DISCREPANCY_OPEN), blockers(id));
    assertEquals(0, postings());
    as(operator);
    String reason = audit.history(Resource.TRANSACTION, id, 0, 200).getLast().reason();
    assertTrue(reason.contains("account.closed"), reason);
    assertFalse(reason.contains("Synthetic Customer"), "messages can name people");

    rule.afterwards = () -> {};
    assertEquals(List.of(), outcomes(next(), Stage.RECONCILIATION), "nobody decided yet");
    as(operator);
    reconciliation.resolveMovement(id, transactions.find(id).version(), "The account was opened");
    next();
    assertEquals("SETTLED/RECONCILED", movement(id));
    assertEquals(1, postings());
    remember();
  }

  @Test
  void everyMissingPrerequisiteIsNamed() {
    var batch = accepted("10");
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    next();
    long id = id(batch, 0);
    enable(Map.of("reconciliation", Map.of("settlementRule", "NOT-INSTALLED")));
    assertEquals(List.of(Blocker.SETTLEMENT_RULE_NOT_INSTALLED), blockers(id));
    next();
    enable(
        Map.of(
            "reconciliation", RULE.get("reconciliation"), "hostToHost.environment", "PRODUCTION"));
    assertEquals(List.of(Blocker.SETTLEMENT_RULE_NOT_CERTIFIED), blockers(id));
    as(operator);
    var summary = reconciled.summary(null);
    assertEquals(1, summary.awaitingSettlement());
    assertEquals(FixtureRule.VERSION, summary.settlementRule());
    assertEquals(0, postings());

    // A rule that says nothing about the institution's own payments does not book them.
    enable(RULE);
    as(maker);
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "40"));
    var own =
        batches.create(
            new TreasuryBatchStore.NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier.id())));
    sign(own);
    next();
    answer("a9.RES", fileOf(own), reference(own, 0) + "|BNK-9|YA|40");
    next();
    statement(
        "d9.SYM", reference(own, 0) + "|BNK-9||40|MXN|O|BANORTE-OPERATING|" + TODAY + "|E-9|F");
    next();
    assertEquals(List.of(Blocker.SETTLEMENT_RULE_NOT_APPLICABLE), blockers(supplier.id()));
    assertEquals("ACCEPTED/SUGGESTED", movement(supplier.id()));
    assertEquals(1, postings(), "only the payment of the customer");
    remember();
  }

  @Test
  void aRunWithoutThePermissionDecidesNothing() {
    var batch = accepted("10");
    statement("d1.SYM", debit(batch, 0, "10", "E-1"));
    system = user(7, HEAD_OFFICE, ".", TreasuryAccess.PROCESS_BATCH, TreasuryAccess.CREATE_BATCH);
    assertEquals(
        List.of("RECONCILIATION:RETRY_SCHEDULED:PERMISSION_MISSING"),
        outcomes(next(), Stage.RECONCILIATION));
    assertEquals(List.of("RECEIVED"), states(), "the evidence is kept");
  }

  @Test
  void entriesFollowTheOfficeOfTheirMovement() {
    var batch = accepted("10");
    statement(
        "d1.SYM",
        debit(batch, 0, "10", "E-1"),
        "|FEE-1||5.80|MXN|O|BANORTE-OPERATING|" + TODAY + "|E-2|F");
    next();
    var matched = records().get(0);
    var fee = records().get(1);
    as(north);
    assertEquals(
        List.of(matched.id()),
        reconciled.records(none(), null, null, null, ALL_ROWS).getPageItems().stream()
            .map(StatementRecord::id)
            .toList());
    assertEquals(id(batch, 0), reconciled.record(matched.id()).movement().transaction().id());
    assertThrows(TreasuryErrors.NotFound.class, () -> reconciled.record(fee.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> reconciled.history(fee.id(), 0, 10));
    assertEquals(1, reconciled.summary(TODAY).records().size());
    as(south);
    assertEquals(
        0, reconciled.records(none(), null, null, null, ALL_ROWS).getTotalFilteredRecords());
    assertThrows(TreasuryErrors.NotFound.class, () -> reconciled.record(matched.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> reconciled.transaction(id(batch, 0)));
    assertEquals(List.of(), reconciled.summary(TODAY).movements());

    tenant("two");
    as(operator);
    assertThrows(TreasuryErrors.NotFound.class, () -> reconciled.record(matched.id()));
    assertEquals(0, count("m_treasury_statement_record"));
    refused(
        "not.enabled",
        () -> reconciliation.confirm(matched.id(), matched.version(), 1, "Another tenant"));
    tenant("one");
  }

  @Test
  void simultaneousDecisionsMatchAMovementOnce() throws Exception {
    var batch = accepted("10");
    long id = id(batch, 0);
    String line = "|||10|MXN|O|BANORTE-CUSTOMERS|" + TODAY + "|";
    statement("d1.SYM", line + "E-1|F", line + "E-2|F", line + "E-3|F");
    next();
    List<Callable<Boolean>> calls = new ArrayList<>();
    for (var entry : records())
      for (int i = 0; i < 2; i++)
        calls.add(
            () -> {
              reconciliation.confirm(entry.id(), entry.version(), id, "This one");
              return true;
            });
    var results = together(operator, calls);
    assertEquals(1, results.stream().filter(Boolean.TRUE::equals).count(), results::toString);
    assertTrue(
        results.stream()
            .filter(result -> result instanceof Throwable)
            .allMatch(result -> conflicts().stream().anyMatch(type -> type.isInstance(result))),
        results::toString);
    assertEquals(1, count("m_treasury_statement_record WHERE status = 'MATCHED'"));
  }

  @Test
  void theDayCountsWhatIsLeftToReconcile() {
    var batch = accepted("10", "20");
    statement(
        "d1.SYM",
        debit(batch, 0, "10", "E-1"),
        "|FEE||1|MXN|O|BANORTE-OPERATING|" + TODAY + "|E-2|F");
    time("22:00");
    var run = attempt(Job.END_OF_DAY).run();
    as(operator);
    var day = monitor.day(TODAY).getFirst();
    assertEquals(run.id(), day.runId());
    assertEquals(2, day.figures().toReconcile());
    assertEquals(1, day.figures().statements().matched());
    assertEquals(1, day.figures().statements().open());
    assertEquals(0, day.figures().statements().discrepancies());
    assertEquals(1, day.figures().statements().awaitingSettlement());
    assertTrue(day.conditions().contains(DayStatus.RECONCILIATION_REQUIRED));
    assertEquals(TODAY, TreasuryAccess.today(), "no business date is moved");

    var summary = reconciled.summary(TODAY);
    assertEquals(
        List.of("CUSTOMER/PENDING/1/20.000000", "CUSTOMER/SUGGESTED/1/10.000000"),
        summary.movements().stream()
            .map(
                f ->
                    f.classification()
                        + "/"
                        + f.reconciliationStatus()
                        + "/"
                        + f.transactions()
                        + "/"
                        + f.amount())
            .toList());
    assertEquals(
        List.of("BANORTE-CUSTOMERS/MATCHED/1", "BANORTE-OPERATING/UNMATCHED/1"),
        summary.records().stream()
            .map(f -> f.accountReference() + "/" + f.status() + "/" + f.records())
            .toList());
    assertEquals(Blocker.SETTLEMENT_RULE_NOT_APPROVED, summary.settlementBlocker());
  }
}
