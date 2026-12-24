/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.domain.TreasuryProcessingStatus.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.ErrorClass;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.apache.fineract.treasury.service.TreasuryFileStore.NewFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.ConcurrencyFailureException;

class TreasuryBatchIntegrationTest extends TreasuryDatabaseSupport {
  private static final String CHECKSUM = "a".repeat(64);
  private long configurationVersion;

  @BeforeEach
  void enable() {
    configurationVersion = configure(Map.of());
  }

  private TreasuryBatch advance(TreasuryBatch batch, TreasuryProcessingStatus next) {
    var current = batches.find(batch.id());
    return batches.advance(
        batch.id(),
        current.version(),
        next,
        null,
        next.isReleased() || next == UNCERTAIN ? "Reported by the transport" : null);
  }

  private static NewFile instruction(long batch, String name, String checksum) {
    return new NewFile(batch, TreasuryFileRecord.Type.PAYMENT_INSTRUCTION, name, checksum);
  }

  /** An authorized batch whose encrypted file is registered, being sent by the operator. */
  private TreasuryBatch transmitting(String... amounts) {
    var batch = authorized(amounts);
    as(operator);
    advance(batch, READY_FOR_TRANSMISSION);
    var file = files.register(instruction(batch.id(), "batch-" + batch.id() + ".pgp", CHECKSUM));
    files.secure(file.id(), 0, "s3:treasury/outbound/" + batch.id());
    return advance(batch, TRANSMITTING);
  }

  private TreasuryBatch transmitted(String... amounts) {
    return advance(transmitting(amounts), TRANSMITTED);
  }

  private void answer(TreasuryBatch batch, int line, TreasuryProcessingStatus status) {
    long transaction = batches.items(batch.id()).get(line).transactionId();
    batches.recordItemResult(
        batch.id(),
        transaction,
        new ItemResult(
            status,
            "BNT-" + batch.id() + "-" + line,
            status == REJECTED ? "E12" : "00",
            status == REJECTED ? "Beneficiary account closed" : null));
  }

  private void statuses(
      TreasuryBatch batch, TreasuryProcessingStatus expected, TreasuryProcessingStatus... lines) {
    assertEquals(expected, batches.find(batch.id()).processingStatus());
    var items = batches.items(batch.id());
    assertEquals(
        Arrays.asList(lines), items.stream().map(item -> item.processingStatus()).toList());
  }

  @Test
  void aBatchKeepsItsTransactionsTotalsAndConfigurationVersion() {
    var first = transactions.record(withdrawal(key(), "100.10"));
    var second = transactions.record(withdrawal(key(), "200.25"));
    var request = new NewBatch("CUSTOMER_PAYMENTS", "DAY-1", List.of(second.id(), first.id()));
    var batch = batches.create(request);
    assertTrue(batch.internalReference().matches("LOT-20261223-\\d{6,}"));
    assertEquals(0, batch.totalAmount().compareTo(money("300.35")));
    assertEquals(2, batch.transactionCount());
    assertEquals(configurationVersion, batch.configurationVersion());
    assertEquals("TEST-PP-1", batch.layoutVersion());
    assertEquals("BANORTE-CUSTOMERS", batch.accountReference());
    assertEquals(TreasuryClassification.CUSTOMER, batch.classification());
    assertEquals(DRAFT, batch.processingStatus());
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, batch.authorizationStatus());
    assertEquals(
        List.of(first.id(), second.id()),
        batches.items(batch.id()).stream().map(item -> item.transactionId()).toList());

    assertEquals(batch, batches.create(request));
    assertEquals(
        batch,
        batches.create(
            new NewBatch("CUSTOMER_PAYMENTS", "DAY-1", List.of(first.id(), second.id()))),
        "the order of the identifiers does not matter");
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", "DAY-1", List.of(first.id()))));
    assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM m_treasury_batch", Integer.class));

    assertEquals(
        List.of(batch), batches.search(new TreasuryBatchStore.Query(TODAY, DRAFT, null, 0, 10)));
    as(south);
    assertThrows(TreasuryErrors.NotFound.class, () -> batches.find(batch.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> batches.items(batch.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> authorizations.find(batch.id()));
  }

  @Test
  void invalidSelectionsAreRefused() {
    var transaction = transactions.record(withdrawal(key(), "10"));
    long id = transaction.id();
    for (var ids : List.of(List.<Long>of(), Arrays.asList(id, null), List.of(id, id)))
      invalid(
          "transactionIds", () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), ids)));
    invalid("serviceCode", () -> batches.create(new NewBatch("PAYROLL", key(), List.of(id))));
    assertThrows(
        TreasuryErrors.NotFound.class,
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(id, 999L))));
  }

  @Test
  void classificationsAndCurrenciesNeverShareABatch() {
    long customer = transactions.record(withdrawal(key(), "10")).id();
    long supplier = transactions.record(entity("ERP", "SUPPLIER", "10")).id();
    long dollars = transactions.record(customer(key(), "10", "USD", "BANORTE-CUSTOMERS-USD")).id();
    String folio = accessories.generate(accessory(key(), "10")).folio();
    long accessory = transactions.record(accessoryPayment(folio, "10")).id();
    for (long other : List.of(supplier, dollars, accessory))
      for (String service :
          List.of(
              "CUSTOMER_PAYMENTS",
              "CUSTOMER_PAYMENTS_USD",
              "SUPPLIER_PAYMENTS",
              "ACCESSORY_PAYMENTS"))
        refused(
            "transaction.not.eligible",
            () -> batches.create(new NewBatch(service, key(), List.of(customer, other))));

    var customers = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(customer)));
    var suppliers = batches.create(new NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier)));
    var usd = batches.create(new NewBatch("CUSTOMER_PAYMENTS_USD", key(), List.of(dollars)));
    var costs = batches.create(new NewBatch("ACCESSORY_PAYMENTS", key(), List.of(accessory)));
    assertEquals("MXN", customers.currencyCode());
    assertEquals("USD", usd.currencyCode());
    assertEquals(TreasuryClassification.ENTITY, suppliers.classification());
    assertEquals(TreasuryClassification.CREDIT_ACCESSORY, costs.classification());
    assertNotEquals(customers.accountReference(), costs.accountReference());
  }

  @Test
  void entityOperationsStayOutUnlessTheContractAllowsThem() {
    configure(Map.of("services.3.entityOperationsContracted", false));
    long supplier = transactions.record(entity("ERP", "SUPPLIER", "10")).id();
    refused(
        "transaction.not.eligible",
        () -> batches.create(new NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier))));
  }

  @Test
  void aTransactionIsLiveInOneBatchOnlyEvenConcurrently() throws Exception {
    var transaction = transactions.record(withdrawal(key(), "10"));
    List<Callable<Object>> calls = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      var request = new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id()));
      calls.add(() -> batches.create(request));
    }
    var results = together(maker, calls);
    assertEquals(1, results.stream().filter(TreasuryBatch.class::isInstance).count());
    for (var result : results)
      if (!(result instanceof TreasuryBatch))
        assertTrue(conflicts().contains(result.getClass()), result.toString());
    refused(
        "transaction.already.batched",
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id()))));
    refused(
        "transition.not.allowed",
        () -> transactions.advance(transaction.id(), 1, CANCELLED, null, "Still in a batch"));
  }

  @Test
  void aCancellationThatDidNotSeeTheNewBatchFails() {
    var withdrawal = transactions.record(withdrawal(key(), "10"));
    var request = new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(withdrawal.id()));
    assertThrows(
        ConcurrencyFailureException.class,
        () ->
            transaction.execute(
                status -> {
                  // This read fixes the snapshot; the batch then commits on another connection.
                  assertEquals(withdrawal, transactions.find(withdrawal.id()));
                  try {
                    assertInstanceOf(
                        TreasuryBatch.class,
                        together(maker, List.of(() -> batches.create(request))).getFirst());
                  } catch (Exception e) {
                    throw new IllegalStateException(e);
                  }
                  return transactions.advance(
                      withdrawal.id(), 0, CANCELLED, null, "Duplicate order");
                }));
    assertEquals(DRAFT, transactions.find(withdrawal.id()).processingStatus());
  }

  @Test
  void aStandardBatchNeedsTwoDifferentPeople() {
    var batch = draft("100.00");
    var pending = authorizations.submit(batch.id(), batch.version());
    assertEquals(Requirement.STANDARD, pending.requirement());
    assertEquals("TEST-POLICY-1", pending.policyReference());
    assertEquals(batch.contentHash(), pending.contentHash());
    assertEquals(configurationVersion, pending.configurationVersion());
    denied(() -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
    as(checker);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decide(batch.id(), CHECKSUM, true, null));
    var signed = authorizations.decide(batch.id(), batch.contentHash(), true, null);
    assertEquals(TreasuryAuthorizationStatus.AUTHORIZED, signed.status());
    assertEquals(1, signed.makerId());
    assertEquals(2, signed.checker().userId());
    assertNull(signed.exceptionApprover());
    assertEquals(
        TreasuryAuthorizationStatus.AUTHORIZED, transactionOf(batch, 0).authorizationStatus());
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
    assertEquals(
        List.of(
            "BATCH_CREATED:PROCESSING:null>DRAFT",
            "STATUS_CHANGED:AUTHORIZATION:UNSUBMITTED>PENDING_CHECKER",
            "STATUS_CHANGED:AUTHORIZATION:PENDING_CHECKER>AUTHORIZED"),
        trail(Resource.BATCH, batch.id()));
  }

  @Test
  void nobodySignsWhatTheyPrepared() {
    as(checker);
    long recorded = transactions.record(withdrawal(key(), "10")).id();
    String folio = accessories.generate(accessory(key(), "10")).folio();
    as(maker);
    long paid = transactions.record(accessoryPayment(folio, "10")).id();
    var byRecorder = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(recorded)));
    var byFolio = batches.create(new NewBatch("ACCESSORY_PAYMENTS", key(), List.of(paid)));
    var bySubmitter = draft("10");
    authorizations.submit(byRecorder.id(), 0);
    authorizations.submit(byFolio.id(), 0);
    as(checker);
    authorizations.submit(bySubmitter.id(), 0);
    for (var batch : List.of(byRecorder, byFolio, bySubmitter)) {
      refused(
          "self.approval",
          () -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
      assertEquals(
          TreasuryAuthorizationStatus.PENDING_CHECKER,
          batches.find(batch.id()).authorizationStatus());
      assertEquals(
          Type.ATTEMPT_BLOCKED,
          audit.history(Resource.BATCH, batch.id(), 0, 50).getLast().type(),
          "the refused attempt is kept");
    }
  }

  @Test
  void reachingTheWarningNeedsAReasonedApproval() {
    var batch = draft("1000.00", "500.50");
    assertEquals(Requirement.REINFORCED, authorizations.submit(batch.id(), 0).requirement());
    as(checker);
    invalid("reason", () -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
    var signed =
        authorizations.decide(batch.id(), batch.contentHash(), true, "Month-end disbursements");
    assertEquals(TreasuryAuthorizationStatus.AUTHORIZED, signed.status());
    assertEquals("Month-end disbursements", signed.checker().reason());
  }

  @Test
  void exceedingALimitNeedsAThirdPerson() {
    var batch = draft("1000.01");
    assertEquals(
        Requirement.EXCEPTION,
        authorizations.submit(batch.id(), 0, "Contract already signed", null).requirement());
    as(director);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> authorizations.decideException(batch.id(), batch.contentHash(), true, "Too early"));
    as(checker);
    assertEquals(
        TreasuryAuthorizationStatus.PENDING_EXCEPTION,
        authorizations.decide(batch.id(), batch.contentHash(), true, "Reviewed").status());
    refused(
        "self.approval",
        () -> authorizations.decideException(batch.id(), batch.contentHash(), true, "Mine too"));
    as(operator);
    refused("not.authorized", () -> advance(batch, READY_FOR_TRANSMISSION));
    as(director);
    invalid(
        "reason",
        () -> authorizations.decideException(batch.id(), batch.contentHash(), true, null));
    var signed =
        authorizations.decideException(batch.id(), batch.contentHash(), true, "Single payout");
    assertEquals(TreasuryAuthorizationStatus.AUTHORIZED, signed.status());
    assertEquals(3, signed.exceptionApprover().userId());
  }

  @Test
  void exceedingALimitIsRefusedWhereExceptionsAreProhibited() {
    configure(Map.of("authorization.limitExceeded", "PROHIBITED"));
    var batch = draft("1000.01");
    refused("limit.exceeded", () -> authorizations.submit(batch.id(), 0));
    assertEquals(
        TreasuryAuthorizationStatus.UNSUBMITTED, batches.find(batch.id()).authorizationStatus());
  }

  @Test
  void rejectionReleasesTheTransactionsForANewBatch() {
    var batch = draft("100.00");
    authorizations.submit(batch.id(), 0);
    as(checker);
    invalid("reason", () -> authorizations.decide(batch.id(), batch.contentHash(), false, null));
    var rejected =
        authorizations.decide(batch.id(), batch.contentHash(), false, "Wrong beneficiary");
    assertEquals(TreasuryAuthorizationStatus.REJECTED, rejected.status());
    statuses(batch, CANCELLED, CANCELLED);
    var transaction = transactionOf(batch, 0);
    assertEquals(DRAFT, transaction.processingStatus());
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, transaction.authorizationStatus());
    as(maker);
    assertNotNull(
        batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id()))));
  }

  @Test
  void signaturesDoNotOutliveTheDayTheConfigurationOrTheContent() {
    var expired = authorized("10");
    var changed = authorized("20");
    var altered = authorized("30");
    var pending = draft("40");
    authorizations.submit(pending.id(), 0);
    as(operator);
    jdbc.update(
        "UPDATE m_treasury_transaction SET destination_account_reference = 'SOMEONE-ELSE' WHERE id"
            + " = ?",
        transactionOf(altered, 0).id());
    refused("content.changed", () -> advance(altered, READY_FOR_TRANSMISSION));

    businessDate(TODAY.plusDays(1));
    refused("authorization.expired", () -> advance(expired, READY_FOR_TRANSMISSION));
    as(checker);
    refused(
        "authorization.expired",
        () -> authorizations.decide(pending.id(), pending.contentHash(), true, null));
    businessDate(TODAY);

    configure(Map.of("hostToHost.agentIntervalMinutes", 20));
    refused(
        "configuration.changed",
        () -> authorizations.decide(pending.id(), pending.contentHash(), true, null));
    assertEquals(
        TreasuryAuthorizationStatus.REJECTED,
        authorizations.decide(pending.id(), pending.contentHash(), false, "Outdated").status(),
        "an outdated batch can still be rejected");
    as(operator);
    refused("configuration.changed", () -> advance(changed, READY_FOR_TRANSMISSION));

    as(maker);
    var cancelled =
        batches.cancel(changed.id(), batches.find(changed.id()).version(), "Rebuild it");
    assertEquals(TreasuryAuthorizationStatus.VOIDED, cancelled.authorizationStatus());
    assertEquals(TreasuryAuthorizationStatus.VOIDED, authorizations.find(changed.id()).status());
  }

  @Test
  void nothingIsTransmittedWhileHostToHostIsDisabled() {
    configure(Map.of("hostToHost.enabled", false));
    var batch = authorized("10");
    as(operator);
    refused("transmission.disabled", () -> advance(batch, READY_FOR_TRANSMISSION));
    statuses(batch, DRAFT, DRAFT);
  }

  @Test
  void transmissionNeedsASignatureAndOneSecuredFile() {
    var unsigned = draft("10");
    as(operator);
    refused("not.authorized", () -> advance(unsigned, READY_FOR_TRANSMISSION));
    refused("batch.not.ready", () -> files.register(instruction(unsigned.id(), "a.pgp", CHECKSUM)));

    var batch = authorized("10");
    refused("transition.not.allowed", () -> advance(batch, TRANSMITTED));
    advance(batch, READY_FOR_TRANSMISSION);
    refused("file.not.secured", () -> advance(batch, TRANSMITTING));
    var file = files.register(instruction(batch.id(), "a.pgp", CHECKSUM));
    assertEquals(file, files.register(instruction(batch.id(), "a.pgp", CHECKSUM)));
    assertEquals("CUSTOMER_PAYMENTS", file.serviceCode());
    assertEquals("TEST-PP-1", file.layoutVersion());
    refused(
        "file.already.exists",
        () -> files.register(instruction(batch.id(), "b.pgp", "b".repeat(64))));
    refused("file.not.secured", () -> advance(batch, TRANSMITTING));
    refused("transition.not.allowed", () -> files.complete(file.id(), 0, null));

    files.fail(file.id(), 0, ErrorClass.ENCRYPTION, "Bank key unavailable");
    var second = files.register(instruction(batch.id(), "b.pgp", "b".repeat(64)));
    for (String unsafe :
        List.of("-----BEGIN PGP MESSAGE-----", "https://user:pass@host/x", "/tmp/x"))
      invalid("storageReference", () -> files.secure(second.id(), 0, unsafe));
    files.secure(second.id(), 0, "s3:treasury/outbound/b");
    refused("batch.not.ready", () -> files.complete(second.id(), 1, null));
    advance(batch, TRANSMITTING);
    var sent = files.complete(second.id(), 1, "REMOTE-1");
    assertEquals(TreasuryFileRecord.Status.TRANSMITTED, sent.status());
    assertEquals(2, files.forBatch(batch.id()).size());
    assertEquals(
        List.of(
            "FILE_REGISTERED",
            "STATUS_CHANGED:PROCESSING:REGISTERED>SECURED",
            "STATUS_CHANGED:PROCESSING:SECURED>TRANSMITTED"),
        trail(Resource.FILE, second.id()));
  }

  @Test
  void aCancelledBatchCannotBeSentByItsFile() {
    var batch = authorized("10");
    as(operator);
    advance(batch, READY_FOR_TRANSMISSION);
    var file = files.register(instruction(batch.id(), "a.pgp", CHECKSUM));
    as(maker);
    batches.cancel(batch.id(), batches.find(batch.id()).version(), "Stopped by treasury");
    as(operator);
    refused("batch.not.ready", () -> files.secure(file.id(), 0, "s3:treasury/outbound/cancelled"));
    refused("transition.not.allowed", () -> advance(batch, TRANSMITTING));
  }

  @Test
  void inboundFilesAreRegisteredOnceEvenWhenTreasuryIsDisabled() {
    configure(Map.of("treasuryEnabled", false, "hostToHost.enabled", false));
    as(operator);
    var request = new NewFile(null, TreasuryFileRecord.Type.STATEMENT, "statement.txt", CHECKSUM);
    var file = files.register(request);
    assertEquals(file, files.register(request));
    assertThrows(
        TreasuryErrors.Conflict.class,
        () ->
            files.register(
                new NewFile(null, TreasuryFileRecord.Type.RESULT, "statement.txt", CHECKSUM)));
    invalid(
        "fileName",
        () ->
            files.register(
                new NewFile(null, TreasuryFileRecord.Type.RESULT, "../result.txt", CHECKSUM)));
    invalid(
        "contentSha256",
        () -> files.register(new NewFile(null, TreasuryFileRecord.Type.RESULT, "r.txt", "abc")));
    files.secure(file.id(), 0, "s3:treasury/inbound/statement");
    assertEquals(TreasuryFileRecord.Status.PROCESSED, files.complete(file.id(), 1, null).status());
  }

  @Test
  void anUncertainTransmissionIsResolvedWithoutSendingAgain() {
    var batch = transmitting("10", "20");
    advance(batch, UNCERTAIN);
    statuses(batch, UNCERTAIN, UNCERTAIN, UNCERTAIN);
    refused("transition.not.allowed", () -> advance(batch, READY_FOR_TRANSMISSION));
    refused("transition.not.allowed", () -> advance(batch, TRANSMITTING));
    var transaction = transactionOf(batch, 0);
    as(maker);
    refused(
        "transition.not.allowed",
        () ->
            transactions.advance(
                transaction.id(), transaction.version(), DRAFT, null, "Try it again"));
    refused(
        "transition.not.allowed",
        () -> batches.cancel(batch.id(), batches.find(batch.id()).version(), "Try it again"));
    refused(
        "transaction.not.eligible",
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id()))));
    as(operator);
    advance(batch, TRANSMITTED);
    statuses(batch, TRANSMITTED, TRANSMITTED, TRANSMITTED);
  }

  @Test
  void aConfirmedFailureReleasesTheTransactions() {
    var batch = transmitting("10");
    advance(batch, FAILED);
    var transaction = transactionOf(batch, 0);
    assertEquals(FAILED, transaction.processingStatus());
    as(maker);
    refused(
        "transaction.not.eligible",
        () -> batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id()))));
    transactions.advance(
        transaction.id(), transaction.version(), DRAFT, null, "Bank confirmed nothing arrived");
    var retry = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(transaction.id())));
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, retry.authorizationStatus());
  }

  @Test
  void anAcknowledgementSettlesNothing() {
    var batch = advance(transmitted("10"), ACKNOWLEDGED);
    assertEquals(ACKNOWLEDGED, batch.processingStatus());
    var transaction = transactionOf(batch, 0);
    assertEquals(ACKNOWLEDGED, transaction.processingStatus());
    assertEquals(TreasuryReconciliationStatus.PENDING, transaction.reconciliationStatus());
    for (var status : List.of(ACCEPTED, SETTLED))
      refused("transition.not.allowed", () -> advance(batch, status));
    refused("transition.not.allowed", () -> answer(batch, 0, SETTLED));
    refused(
        "reconciliation.not.allowed",
        () ->
            transactions.reconcile(
                transaction.id(),
                transaction.version(),
                TreasuryReconciliationStatus.RECONCILED,
                null));
  }

  @Test
  void theBatchFollowsTheAnswerOfEveryLine() {
    var batch = transmitted("10", "20", "30");
    answer(batch, 0, ACCEPTED);
    statuses(batch, TRANSMITTED, ACCEPTED, TRANSMITTED, TRANSMITTED);
    int events = audit.history(Resource.TRANSACTION, transactionOf(batch, 0).id(), 0, 200).size();
    answer(batch, 0, ACCEPTED);
    assertEquals(
        events,
        audit.history(Resource.TRANSACTION, transactionOf(batch, 0).id(), 0, 200).size(),
        "a repeated answer changes nothing");
    refused("batch.partly.answered", () -> advance(batch, REJECTED));

    answer(batch, 1, REJECTED);
    answer(batch, 2, ACCEPTED);
    statuses(batch, ACCEPTED, ACCEPTED, REJECTED, ACCEPTED);
    answer(batch, 0, SETTLED);
    answer(batch, 2, SETTLED);
    statuses(batch, SETTLED, SETTLED, REJECTED, SETTLED);

    var rejected = batches.items(batch.id()).get(1);
    assertFalse(rejected.active());
    assertEquals("E12", rejected.resultCode());
    var settled = transactionOf(batch, 0);
    assertEquals("BNT-" + batch.id() + "-0", settled.externalReference());
    var reconciled =
        transactions.reconcile(
            settled.id(), settled.version(), TreasuryReconciliationStatus.RECONCILED, null);
    assertEquals(TreasuryReconciliationStatus.RECONCILED, reconciled.reconciliationStatus());

    as(maker);
    var correction = transactions.find(rejected.transactionId());
    transactions.advance(
        correction.id(), correction.version(), DRAFT, null, "New account registered");
    assertNotNull(
        batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(correction.id()))));
  }

  @Test
  void aBatchWhoseLinesAreAllRejectedIsRejected() {
    var batch = transmitted("10", "20");
    answer(batch, 0, REJECTED);
    answer(batch, 1, REJECTED);
    statuses(batch, REJECTED, REJECTED, REJECTED);
  }

  @Test
  void aBatchWhoseLinesSettleDirectlyPassesThroughAcceptance() {
    var batch = transmitted("10");
    answer(batch, 0, ACCEPTED);
    answer(batch, 0, SETTLED);
    var trail = trail(Resource.BATCH, batch.id());
    assertEquals(
        List.of(
            "STATUS_CHANGED:PROCESSING:TRANSMITTED>ACCEPTED",
            "STATUS_CHANGED:PROCESSING:ACCEPTED>SETTLED"),
        trail.subList(trail.size() - 2, trail.size()));
  }

  @Test
  void aStaleCopyChangesNothing() {
    var batch = authorized("10");
    as(operator);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> batches.advance(batch.id(), 0, READY_FOR_TRANSMISSION, null, null));
    as(maker);
    assertThrows(TreasuryErrors.Conflict.class, () -> batches.cancel(batch.id(), 0, "Stale copy"));
    denied(() -> advance(batch, READY_FOR_TRANSMISSION));
  }

  @Test
  void onlyOneOfTwoConcurrentDecisionsCounts() throws Exception {
    var batch = draft("10");
    authorizations.submit(batch.id(), 0);
    List<Callable<Object>> calls =
        List.of(
            () -> authorizations.decide(batch.id(), batch.contentHash(), true, null),
            () -> authorizations.decide(batch.id(), batch.contentHash(), false, "Wrong amount"));
    var results = together(checker, calls);
    assertEquals(
        1,
        results.stream()
            .filter(org.apache.fineract.treasury.domain.TreasuryAuthorization.class::isInstance)
            .count(),
        results.toString());
    assertEquals(
        authorizations.find(batch.id()).status(), batches.find(batch.id()).authorizationStatus());
  }
}
