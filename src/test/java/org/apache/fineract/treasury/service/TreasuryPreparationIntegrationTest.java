/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.junit.jupiter.api.Test;

/** What the daily batch takes, what it leaves out, and when. */
class TreasuryPreparationIntegrationTest extends TreasuryProcessingSupport {
  @Test
  void theDailyBatchKeepsEveryKindOfMoneyApart() {
    var expected = new ArrayList<Long>();
    expected.add(payment("100.10"));
    expected.add(payment("200.20"));
    as(maker);
    long dollars = transactions.record(customer(key(), "75", "USD", "BANORTE-CUSTOMERS-USD")).id();
    var folio = accessories.generate(accessory(key(), "400"));
    long appraisal = transactions.record(accessoryPayment(folio.folio(), "400")).id();
    long supplier = transactions.record(entity("ERP", "SUPPLIER", "310.55")).id();
    // Payroll, other administrative payments, STP and deposits have their own ways.
    var excluded =
        List.of(
            transactions.record(entity("HR", "PAYROLL", "900")).id(),
            transactions.record(entity("HR", "OTHER", "901")).id(),
            transactions.record(incoming("STP", "INCOMING", TreasuryChannel.STP, "STP-1")).id(),
            transactions
                .record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "BANK-1"))
                .id());
    for (long id : List.of(dollars, appraisal, supplier)) ready(id, TODAY, "11:59");
    excluded.forEach(id -> ready(id, TODAY, "08:00"));

    time("11:59");
    agent();
    assertEquals(List.of(), all(), "nothing is built before the cutoff");

    time("12:00");
    var run = agent();
    assertEquals(4, run.batchesProcessed());
    assertEquals(5, run.transactionsProcessed());
    assertEquals(4, run.pendingAuthorization());
    var built = all();
    assertEquals(
        List.of(
            "CUSTOMER_PAYMENTS/CUSTOMER/MXN/2/300.300000/BANORTE-CUSTOMERS",
            "CUSTOMER_PAYMENTS_USD/CUSTOMER/USD/1/75.000000/BANORTE-CUSTOMERS-USD",
            "ACCESSORY_PAYMENTS/CREDIT_ACCESSORY/MXN/1/400.000000/BANORTE-OPERATING",
            "SUPPLIER_PAYMENTS/ENTITY/MXN/1/310.550000/BANORTE-OPERATING"),
        built.stream()
            .map(
                b ->
                    String.join(
                        "/",
                        b.serviceCode(),
                        b.classification().name(),
                        b.currencyCode(),
                        "" + b.transactionCount(),
                        b.totalAmount().toPlainString(),
                        b.accountReference()))
            .toList());
    long version = configurations.active().orElseThrow().version();
    for (var batch : built) {
      assertEquals(TODAY, batch.businessDate());
      assertEquals(TreasuryChannel.BANORTE, batch.channel());
      assertEquals(version, batch.configurationVersion());
      assertNotNull(batch.layoutVersion());
      assertEquals(TreasuryProcessingStatus.DRAFT, batch.processingStatus());
      assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, batch.authorizationStatus());
      assertEquals(system.getId(), batch.createdBy());
    }
    as(operator);
    assertEquals(
        expected,
        batches.items(built.getFirst().id()).stream().map(i -> i.transactionId()).toList());
    var accessory = transactionOf(built.get(2), 0);
    assertEquals(appraisal, accessory.id());
    assertEquals(folio.id(), accessory.accessoryId());
    assertEquals(
        0,
        count(
            "m_treasury_batch_item WHERE transaction_id IN ("
                + String.join(",", excluded.stream().map(String::valueOf).toList())
                + ")"));

    time("12:15");
    assertEquals(0, agent().batchesDiscovered());
    assertEquals(4, all().size(), "the next cycle builds nothing twice");
    assertEquals(List.of(), sent());
    assertEquals(4, count("m_treasury_audit_event WHERE event_type = 'BATCH_CREATED'"));
  }

  @Test
  void whatComesAfterTheCutoffWaitsForTheNextDay() {
    long before = payment("10");
    long atCutoff = ready(payment("20"), TODAY, "12:00");
    time("12:30");
    agent();
    assertEquals(List.of(before), members(all().getFirst()));

    // A payment corrected after the cutoff is a new version of it, so it waits as well.
    newDay(TODAY.plusDays(1));
    long next = ready(payment("30"), TODAY.plusDays(1), "11:00");
    agent();
    assertEquals(1, all().size());
    time("12:00");
    agent();
    var second = all().getLast();
    assertEquals(TODAY.plusDays(1), second.businessDate());
    assertEquals(List.of(atCutoff, next), members(second));
  }

  @Test
  void aLargeDayStaysOneBatchSoThatItsLimitsStillApply() {
    for (int i = 0; i < 5; i++) payment("900");
    time("12:00");
    assertEquals(1, agent().batchesProcessed());
    var batch = all().getFirst();
    assertEquals(5, batch.transactionCount());
    sign(batch);
    assertEquals(
        TreasuryAuthorizationStatus.PENDING_EXCEPTION,
        all().getFirst().authorizationStatus(),
        "five payments exceed the limits that three would meet");
    time("14:00");
    agent();
    assertEquals(List.of(), sent(), "the executive signature is missing");

    as(director);
    authorizations.decideException(batch.id(), batch.contentHash(), true, "Approved by board");
    time("14:15");
    agent();
    assertEquals(1, sent().size());
  }

  @Test
  void aRejectedBatchIsNotBuiltAgainTheSameDay() {
    long payment = payment("10");
    time("12:00");
    agent();
    var rejected = all().getFirst();
    as(maker);
    authorizations.submit(rejected.id(), rejected.version());
    as(checker);
    authorizations.decide(rejected.id(), rejected.contentHash(), false, "Wrong beneficiary");
    time("12:15");
    agent();
    time("14:00");
    agent();
    assertEquals(1, all().size());
    assertEquals(List.of(), sent());

    assertEquals(TreasuryProcessingStatus.CANCELLED, all().getFirst().processingStatus());

    // The rejection released the payment after the cutoff, so it is prepared and signed again.
    newDay(TODAY.plusDays(1));
    ready(payment, TODAY, "13:00");
    time("12:00");
    agent();
    var next = all().getLast();
    assertEquals(List.of(payment), members(next));
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, next.authorizationStatus());
  }

  @Test
  void aPaymentThatTwoServicesCouldTakeNeedsAPerson() {
    enable(Map.of("services.0.transactionTypes", List.of("CUSTOMER_WITHDRAWAL")));
    var twin =
        JsonParser.parseString(TreasuryFixtures.json(Map.of()))
            .getAsJsonObject()
            .getAsJsonArray("services");
    var first = twin.get(0).getAsJsonObject().deepCopy();
    first.addProperty("code", "CUSTOMER_PAYMENTS_FAST");
    twin.add(first);
    twin.get(3).getAsJsonObject().addProperty("layoutVersion", "TEST-ENT-1");
    enable(Map.of("services", twin));
    payment("10");
    as(maker);
    ready(transactions.record(entity("ERP", "SUPPLIER", "20")).id(), TODAY, "08:00");
    time("12:00");
    var run = agent();
    assertEquals(RunStatus.COMPLETED_WITH_EXCEPTIONS, run.status());
    assertEquals(
        List.of(
            "PREPARATION:REVIEW_REQUIRED:SERVICE_AMBIGUOUS",
            "PREPARATION:SUCCEEDED",
            "PREPARATION:REVIEW_REQUIRED:SERVICE_AMBIGUOUS"),
        outcomes(run, Stage.PREPARATION));
    assertEquals(TreasuryClassification.ENTITY, all().getFirst().classification());
  }

  @Test
  void aServiceThatCannotBeBuiltDoesNotStopTheOthers() {
    payment("10");
    as(maker);
    ready(transactions.record(entity("ERP", "SUPPLIER", "20")).id(), TODAY, "08:00");
    // The database refuses one service, as a failure halfway through the preparation would.
    jdbc.execute(
        "ALTER TABLE m_treasury_daily_batch ADD CONSTRAINT broken CHECK (service_code <>"
            + " 'CUSTOMER_PAYMENTS')");
    time("12:00");
    var run = agent();
    assertEquals(
        List.of("PREPARATION:RETRY_SCHEDULED:DATABASE_ERROR", "PREPARATION:SUCCEEDED"),
        outcomes(run, Stage.PREPARATION));
    assertEquals(1, all().size(), "nothing remains of the batch that failed");

    jdbc.execute("ALTER TABLE m_treasury_daily_batch DROP CONSTRAINT broken");
    time("12:15");
    assertEquals(1, agent().batchesProcessed());
    assertEquals(2, all().size());
  }

  @Test
  void theDailyBatchCanBeAskedForAfterItsCutoffOnly() {
    payment("10");
    as(supervisor);
    refused("cutoff.not.reached", () -> processing.runManually(Job.DAILY_BATCH, null, "daily-1"));
    time("12:05");
    var run = processing.runManually(Job.DAILY_BATCH, TODAY, "daily-1");
    assertEquals(1, run.batchesProcessed());
    assertEquals(run, processing.runManually(Job.DAILY_BATCH, null, "daily-1"));
    enable(Map.of("dailyBatch.enabled", false));
    refused("daily.batch.disabled", () -> processing.runManually(Job.DAILY_BATCH, null, "daily-2"));
  }

  @Test
  void theDailyBatchNeedsThePermissionToCreateOne() {
    payment("10");
    system = user(7, HEAD_OFFICE, ".", TreasuryAccess.PROCESS_BATCH);
    time("12:00");
    var run = agent();
    assertEquals(
        List.of("PREPARATION:RETRY_SCHEDULED:PERMISSION_MISSING"),
        outcomes(run, Stage.PREPARATION));
    assertEquals(List.of(), all());
  }

  private List<Long> members(TreasuryBatch batch) {
    as(operator);
    return batches.items(batch.id()).stream().map(i -> i.transactionId()).toList();
  }
}
