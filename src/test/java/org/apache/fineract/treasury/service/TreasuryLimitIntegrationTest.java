/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorization;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Limit;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Limits, exceptions and repeated commands against a real database. */
class TreasuryLimitIntegrationTest extends TreasuryDatabaseSupport {
  private static final String DAY = "dailyLimits.0.";

  @BeforeEach
  void configured() {
    configure(Map.of());
  }

  /** A daily maximum for everything in pesos, with nothing allowed beyond it. */
  private void dailyMaximum(int amount) {
    configure(
        Map.of(
            DAY + "warningAmount",
            amount,
            DAY + "maximumAmount",
            amount,
            "authorization.limitExceeded",
            "PROHIBITED"));
  }

  private TreasuryAuthorization submit(TreasuryBatch batch) {
    return authorizations.submit(batch.id(), batch.version());
  }

  private BigDecimal usedToday(TreasuryBatch batch) {
    return authorizations.evaluate(batch.id()).checks().stream()
        .filter(check -> check.limit() == Limit.DAILY && check.classification() == null)
        .findFirst()
        .orElseThrow()
        .evaluated()
        .subtract(batch.totalAmount())
        .stripTrailingZeros();
  }

  private void submittedAs(TreasuryBatch batch, TreasuryAuthorizationStatus expected) {
    assertEquals(expected, batches.find(batch.id()).authorizationStatus());
  }

  @Test
  void anExceptionNeedsTheMakersReasonAndCoversOneBatchOnly() {
    var batch = draft("1000.01");
    invalid("exceptionReason", () -> submit(batch));
    invalid("exceptionReason", () -> authorizations.submit(batch.id(), 0, " ", null));
    submittedAs(batch, TreasuryAuthorizationStatus.UNSUBMITTED);
    authorizations.submit(batch.id(), 0, "Single payout agreed with the customer", null);
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, "Contract reviewed");
    as(director);
    authorizations.decideException(batch.id(), batch.contentHash(), true, "Approved once");

    as(maker);
    var transaction = transactionOf(batch, 0).id();
    batches.cancel(batch.id(), batches.find(batch.id()).version(), "Rebuild it");
    var same = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction)));
    assertEquals(batch.contentHash(), same.contentHash(), "even identical content");
    submittedAs(same, TreasuryAuthorizationStatus.UNSUBMITTED);
    as(operator);
    refused(
        "not.authorized",
        () ->
            batches.advance(
                same.id(), 0, TreasuryProcessingStatus.READY_FOR_TRANSMISSION, null, null));
  }

  @Test
  void theExecutiveMayRefuseAnException() {
    var batch = draft("1500.00");
    authorizations.submit(batch.id(), 0, "Urgent", null);
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, "Reviewed");
    as(director);
    var refused =
        authorizations.decideException(batch.id(), batch.contentHash(), false, "Pay in two parts");
    assertEquals(TreasuryAuthorizationStatus.REJECTED, refused.status());
    assertEquals("Pay in two parts", refused.exceptionApprover().reason());
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decideException(batch.id(), batch.contentHash(), true, "Changed"));
    as(maker);
    assertEquals(0, usedToday(draft("1")).signum(), "a refused batch uses no limit");
  }

  @Test
  void aCeilingStopsTheBatchAndTheAttemptIsKept() {
    var batch = draft("5000.01");
    refused(
        "limit.exceeded",
        () -> authorizations.submit(batch.id(), 0, "Please, just this once", null));
    submittedAs(batch, TreasuryAuthorizationStatus.UNSUBMITTED);
    var last = audit.history(Resource.BATCH, batch.id(), 0, 50).getLast();
    assertEquals(Type.ATTEMPT_BLOCKED, last.type());
    assertTrue(last.detailsJson().contains("TRANSACTION_CEILING_EXCEEDED"), last.detailsJson());
    assertEquals(0, usedToday(draft("1")).signum(), "a blocked batch uses no limit");
  }

  @Test
  void aConfigurationApprovedBeforeDailyLimitsExistedBlocksSubmission() {
    Map<String, Object> older = new HashMap<>();
    older.put("dailyLimits", null);
    older.put("services.0.limits.ceilingBatchAmount", null);
    String json = TreasuryFixtures.json(older);
    jdbc.update(
        "INSERT INTO m_treasury_configuration_version(version, status, configuration_json,"
            + " configuration_hash, maker_id, submitted_at, checker_id, decided_at) VALUES (99,"
            + " 'APPROVED', ?, ?, 1, now(), 2, now())",
        json,
        CreditProductJson.sha256(json));
    var batch = draft("10");
    assertEquals(TreasuryRisk.UNAVAILABLE, authorizations.evaluate(batch.id()).risk());
    refused("limit.not.configured", () -> submit(batch));
    submittedAs(batch, TreasuryAuthorizationStatus.UNSUBMITTED);
  }

  @Test
  void theDayIsSharedByEveryOfficeAndServiceButNotByCurrencies() {
    dailyMaximum(1000);
    submit(draft("600"));
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "300"));
    submit(batches.create(new NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier.id()))));

    as(south);
    var southern =
        transactions.record(
            new TreasuryTransactionStore.NewTransaction(
                "CORE",
                "WITHDRAWAL",
                key(),
                SOUTH,
                TODAY,
                TreasuryDirection.OUTGOING,
                TreasuryChannel.BANORTE,
                TreasuryExecutionMode.HOST_TO_HOST,
                "MXN",
                money("100.01"),
                SOUTH_CLIENT,
                null,
                null,
                "BANORTE-CUSTOMERS",
                "BENEFICIARY-SOUTH-1",
                null));
    var over = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(southern.id())));
    assertEquals(money("900"), usedToday(over).setScale(0));
    refused("limit.exceeded", () -> submit(over));

    as(maker);
    submit(draft("100"));
    var dollars = transactions.record(customer(key(), "900", "USD", "BANORTE-CUSTOMERS-USD"));
    var usd = batches.create(new NewBatch("CUSTOMER_PAYMENTS_USD", key(), List.of(dollars.id())));
    assertEquals(0, usedToday(usd).signum(), "pesos are never added to dollars");
    assertEquals(Requirement.STANDARD, submit(usd).requirement());

    businessDate(TODAY.plusDays(1));
    assertEquals(Requirement.STANDARD, submit(draft("999.99")).requirement(), "a new day");
  }

  @Test
  void capacityReturnsWhenABatchIsRejectedWithdrawnOrProvenUnsent() {
    dailyMaximum(1000);
    var rejected = draft("1000");
    var next = draft("1000");
    submit(rejected);
    refused("limit.exceeded", () -> submit(next));
    as(checker);
    authorizations.decide(rejected.id(), rejected.contentHash(), false, "Wrong account");
    as(maker);
    submit(next);
    var third = draft("1000");
    refused("limit.exceeded", () -> submit(third));
    batches.cancel(next.id(), batches.find(next.id()).version(), "Not needed");
    submit(third);
    as(checker);
    authorizations.decide(third.id(), third.contentHash(), true, "The whole day");
    as(maker);
    refused("limit.exceeded", () -> submit(draft("0.01")));
  }

  @Test
  void askingForTheLimitsReservesNothing() {
    var batch = draft("1000", "600");
    for (int i = 0; i < 3; i++) {
      var preview = authorizations.evaluate(batch.id());
      assertEquals(TreasuryRisk.AMBER, preview.risk());
      assertEquals(0, usedToday(batch).signum());
    }
    assertEquals(
        0, jdbc.queryForObject("SELECT count(*) FROM m_treasury_limit_evaluation", Integer.class));
    as(south);
    assertThrows(TreasuryErrors.NotFound.class, () -> authorizations.evaluate(batch.id()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void concurrentSubmissionsNeverPassTheDailyLimitTogether(String isolation) throws Exception {
    dailyMaximum(1000);
    List<TreasuryBatch> drafts = new ArrayList<>();
    for (int i = 0; i < 6; i++) drafts.add(draft("400"));
    isolation(isolation);
    for (int round = 0; round < 4; round++) {
      List<Callable<TreasuryAuthorization>> calls = new ArrayList<>();
      for (var batch : drafts) calls.add(() -> submit(batch));
      for (var result : together(maker, calls))
        assertTrue(
            result instanceof TreasuryAuthorization || conflicts().contains(result.getClass()),
            result.toString());
      assertTrue(
          jdbc.queryForObject(
                      "SELECT COALESCE(SUM(total_amount), 0) FROM m_treasury_batch WHERE"
                          + " authorization_status = 'PENDING_CHECKER'",
                      BigDecimal.class)
                  .compareTo(money("1000"))
              <= 0);
    }
    assertEquals(
        2,
        jdbc.queryForObject("SELECT count(*) FROM m_treasury_limit_evaluation", Integer.class),
        "after retrying, exactly what fits was submitted");
  }

  @ParameterizedTest
  @ValueSource(strings = {"repeatable read", "read committed"})
  void aRepeatedCommandWithItsKeyIsAppliedOnce(String isolation) throws Exception {
    isolation(isolation);
    var batch = draft("10");
    var first = authorizations.submit(batch.id(), 0, null, "submit-1");
    assertEquals(first, authorizations.submit(batch.id(), 0, null, "submit-1"));
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.submit(batch.id(), 1, null, "submit-1"),
        "the same key for another request");
    assertThrows(TreasuryErrors.Conflict.class, () -> submit(batch), "without the key");
    invalid("idempotencyKey", () -> authorizations.submit(batch.id(), 0, null, "not a key"));

    List<Callable<TreasuryAuthorization>> calls = new ArrayList<>();
    for (int i = 0; i < 5; i++)
      calls.add(
          () -> authorizations.decide(batch.id(), batch.contentHash(), true, null, "approve-1"));
    for (var result : together(checker, calls))
      assertTrue(
          result instanceof TreasuryAuthorization signed
                  && signed.status() == TreasuryAuthorizationStatus.AUTHORIZED
              || conflicts().contains(result.getClass()),
          result.toString());
    as(checker);
    var signed = authorizations.decide(batch.id(), batch.contentHash(), true, null, "approve-1");
    assertEquals(TreasuryAuthorizationStatus.AUTHORIZED, signed.status());
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decide(batch.id(), batch.contentHash(), false, "No", "approve-1"));
    assertEquals(
        1,
        trail(Resource.BATCH, batch.id()).stream()
            .filter("STATUS_CHANGED:AUTHORIZATION:PENDING_CHECKER>AUTHORIZED"::equals)
            .count());
  }

  @Test
  void aKeyDoesNotReplayTheDecisionOfAnotherUser() {
    var batch = draft("10");
    authorizations.submit(batch.id(), 0, null, "shared-key");
    as(checker);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decide(batch.id(), batch.contentHash(), true, null, "shared-key"));
    submittedAs(batch, TreasuryAuthorizationStatus.PENDING_CHECKER);
  }

  @Test
  void aSubmissionWithoutARecordedEvaluationCannotBeApproved() {
    var batch = draft("10");
    submit(batch);
    // As left by a submission made before limits were recorded.
    jdbc.execute("ALTER TABLE m_treasury_limit_evaluation DISABLE TRIGGER ALL");
    jdbc.update("DELETE FROM m_treasury_limit_evaluation");
    as(checker);
    refused(
        "limits.not.evaluated",
        () -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
    assertEquals(
        TreasuryAuthorizationStatus.REJECTED,
        authorizations.decide(batch.id(), batch.contentHash(), false, "Build it again").status());
  }

  @Test
  void theHistoryNamesWhatWasSigned() {
    var batch = draft("1000", "600");
    authorizations.submit(batch.id(), 0, null, "submit-1");
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, "Reviewed twice", "approve-1");
    var decision = audit.history(Resource.BATCH, batch.id(), 0, 50).getLast();
    assertEquals(2, decision.actorId());
    assertEquals("Reviewed twice", decision.reason());
    assertEquals(batch.contentHash(), decision.contentHash());
    var details = JsonParser.parseString(decision.detailsJson()).getAsJsonObject();
    assertEquals("AMBER", details.get("risk").getAsString());
    assertEquals("REINFORCED", details.get("requirement").getAsString());
    assertEquals("TEST-POLICY-1", details.get("policy").getAsString());
    assertEquals(0, details.get("amount").getAsBigDecimal().compareTo(money("1600")));
    assertEquals("MXN", details.get("currency").getAsString());
    assertEquals("approve-1", details.get("idempotencyKey").getAsString());
    assertEquals(batch.configurationVersion(), details.get("configurationVersion").getAsLong());
  }

  @Test
  void nothingIsPostedToAccounting() {
    var batch = draft("1000.01");
    authorizations.submit(batch.id(), 0, "Agreed", null);
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, "Reviewed");
    as(director);
    authorizations.decideException(batch.id(), batch.contentHash(), true, "Approved");
    assertEquals(
        1, jdbc.queryForObject("SELECT count(*) FROM acc_gl_journal_entry", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM m_treasury_file", Integer.class));
    assertEquals(
        TreasuryProcessingStatus.DRAFT,
        batches.find(batch.id()).processingStatus(),
        "a complete authorization sends nothing");
  }
}
