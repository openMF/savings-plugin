/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion.Status;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.CreditAccessoryReferenceGenerator.NewAccessory;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.Query;
import org.junit.jupiter.api.Test;

class TreasuryTransactionIntegrationTest extends TreasuryDatabaseSupport {

  @Test
  void treasuryIsDisabledUntilAConfigurationIsApproved() {
    refused("not.enabled", () -> transactions.record(withdrawal(key(), "10")));
    refused("not.enabled", () -> accessories.generate(accessory(key(), "10")));
    refused(
        "not.enabled",
        () ->
            batches.create(
                new TreasuryBatchStore.NewBatch("CUSTOMER_PAYMENTS", key(), List.of(1L))));

    configurations.propose(0, TreasuryFixtures.json(Map.of()));
    refused("not.enabled", () -> transactions.record(withdrawal(key(), "10")));
    as(checker);
    configurations.decide(1, true, null);
    as(maker);
    assertNotNull(transactions.record(withdrawal(key(), "10")));

    var off = Map.of("treasuryEnabled", false, "hostToHost.enabled", false);
    configure(off);
    refused("not.enabled", () -> transactions.record(withdrawal(key(), "10")));
  }

  @Test
  void configurationVersionsNeedTwoPeopleAndAreAudited() {
    denied(() -> configurations.decide(1, true, null));
    as(checker);
    var own = configurations.propose(0, TreasuryFixtures.json(Map.of()));
    refused("self.approval", () -> configurations.decide(own.version(), true, null));
    assertTrue(configurations.active().isEmpty());
    as(maker);
    refused(
        "configuration.pending", () -> configurations.propose(0, TreasuryFixtures.json(Map.of())));
    assertEquals(
        List.of("CONFIGURATION_PROPOSED", "ATTEMPT_BLOCKED"),
        audit.history(Resource.CONFIGURATION, own.version(), 0, 10).stream()
            .map(e -> e.type().name())
            .toList(),
        "the refused attempt survives its own rollback");
  }

  @Test
  void rejectedAndStaleProposalsNeverTakeEffect() {
    long first = configure(Map.of());
    as(maker);
    var proposal =
        configurations.propose(
            first, TreasuryFixtures.json(Map.of("hostToHost.agentIntervalMinutes", 30)));
    as(checker);
    invalid("reason", () -> configurations.decide(proposal.version(), false, " "));
    assertEquals(
        Status.REJECTED,
        configurations.decide(proposal.version(), false, "Interval not agreed").status());
    assertEquals(first, configurations.requireEnabled().version());
    assertThrows(
        TreasuryErrors.Conflict.class, () -> configurations.decide(proposal.version(), true, null));
    as(maker);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> configurations.propose(0, TreasuryFixtures.json(Map.of())));
    assertEquals(
        List.of(2L, 1L), configurations.versions().stream().map(v -> v.version()).toList());
    assertEquals(
        15,
        configurations.find(first).configuration().hostToHost().agentIntervalMinutes(),
        "earlier versions stay readable");
  }

  @Test
  void anAlteredConfigurationStopsTreasury() {
    configure(Map.of());
    jdbc.execute("ALTER TABLE m_treasury_configuration_version DISABLE TRIGGER trg_tcv_final");
    jdbc.update(
        "UPDATE m_treasury_configuration_version SET configuration_json ="
            + " replace(configuration_json, '2000', '9000')");
    refused("configuration.altered", () -> transactions.record(withdrawal(key(), "10")));
  }

  @Test
  void aMovementIsStoredExactlyWithSeparateStatuses() {
    long version = configure(Map.of());
    var request = withdrawal("CORE-1", "999.99");
    var recorded = transactions.record(request);
    var stored = transactions.find(recorded.id());
    assertEquals(recorded, stored);
    assertEquals(0, stored.amount().compareTo(money("999.99")));
    assertEquals(
        "999.990000",
        jdbc.queryForObject(
            "SELECT amount::text FROM m_treasury_transaction WHERE id = ?",
            String.class,
            stored.id()));
    assertTrue(stored.internalReference().matches("TRX-20261223-\\d{6,}"));
    assertEquals(TreasuryClassification.CUSTOMER, stored.classification());
    assertEquals(TreasuryTransactionType.CUSTOMER_WITHDRAWAL, stored.type());
    assertEquals(TreasuryProcessingStatus.DRAFT, stored.processingStatus());
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, stored.authorizationStatus());
    assertEquals(TreasuryReconciliationStatus.PENDING, stored.reconciliationStatus());
    assertEquals(1, stored.createdBy());
    var event = audit.history(Resource.TRANSACTION, stored.id(), 0, 10).getFirst();
    assertEquals(Type.TRANSACTION_RECORDED, event.type());
    assertEquals("CUSTOMER_WITHDRAWAL", event.toStatus());
    assertEquals(1, event.actorId());
    assertEquals(TODAY, event.businessDate());
    assertTrue(event.detailsJson().contains("\"ruleId\":\"WITHDRAWAL\""), event.detailsJson());
    assertTrue(event.detailsJson().contains("\"configurationVersion\":" + version));

    invalid("amount", () -> transactions.record(withdrawal(key(), "0.001")));
    invalid("amount", () -> transactions.record(withdrawal(key(), "-1")));
    invalid(
        "currencyCode",
        () -> transactions.record(customer(key(), "1", "EUR", "BANORTE-CUSTOMERS")));
    invalid(
        "sourceAccountReference",
        () -> transactions.record(customer(key(), "1", "MXN", "012180001234567897")));
  }

  @Test
  void aRepeatedRequestIsRecordedOnce() {
    configure(Map.of());
    var first = transactions.record(withdrawal("SAME", "10.5"));
    assertEquals(first, transactions.record(withdrawal("SAME", "10.50")));
    assertThrows(
        TreasuryErrors.Conflict.class, () -> transactions.record(withdrawal("SAME", "10.51")));
    assertEquals(1, count("m_treasury_transaction"));
    assertEquals(1, audit.history(Resource.TRANSACTION, first.id(), 0, 10).size());
  }

  @Test
  void concurrentRepeatsOfOneRequestLeaveOneRecord() throws Exception {
    configure(Map.of());
    var request = withdrawal("SAME", "10.50");
    var results =
        together(maker, Collections.nCopies(8, () -> (Object) transactions.record(request)));
    assertEquals(1, count("m_treasury_transaction"));
    assertTrue(results.stream().anyMatch(TreasuryTransaction.class::isInstance));
    for (var result : results)
      if (!(result instanceof TreasuryTransaction))
        assertTrue(conflicts().contains(result.getClass()), result.toString());
    assertNotNull(transactions.record(request), "a retry after a conflict returns the record");
  }

  @Test
  void customerAndEntityMovementsAreIdentifiableAndAdministrativeOnesNeverEligible() {
    configure(Map.of());
    var customer = transactions.record(withdrawal(key(), "10"));
    var deposit =
        transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "BNT-1"));
    var stp = transactions.record(incoming("STP", "INCOMING", TreasuryChannel.STP, "STP-1"));
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "20"));
    var payroll = transactions.record(entity("HR", "PAYROLL", "30"));
    var unknown = transactions.record(entity("ERP", "NEW-CATEGORY", "40"));

    assertEquals(List.of(customer, deposit, stp), search(TreasuryClassification.CUSTOMER));
    assertEquals(List.of(supplier), search(TreasuryClassification.ENTITY));
    assertEquals(List.of(payroll), search(TreasuryClassification.ADMINISTRATIVE));
    assertEquals(List.of(unknown), search(TreasuryClassification.UNCLASSIFIED));
    assertEquals(TreasuryAuthorizationStatus.NOT_REQUIRED, deposit.authorizationStatus());
    assertEquals(List.of(stp), transactions.findByExternalReference(TreasuryChannel.STP, "STP-1"));
    assertEquals(List.of(), transactions.findByExternalReference(TreasuryChannel.BANORTE, "STP-1"));
    for (var excluded : List.of(payroll, unknown))
      for (String service : List.of("CUSTOMER_PAYMENTS", "SUPPLIER_PAYMENTS"))
        refused(
            "transaction.not.eligible",
            () ->
                batches.create(
                    new TreasuryBatchStore.NewBatch(service, key(), List.of(excluded.id()))));
  }

  @Test
  void anUnknownMovementIsClassifiedWithAReasonAndWithinItsEvidence() {
    configure(Map.of());
    var unknown = transactions.record(entity("ERP", "NEW-CATEGORY", "40"));
    invalid(
        "reason",
        () ->
            transactions.classify(unknown.id(), 0, TreasuryTransactionType.SUPPLIER_PAYMENT, null));
    refused(
        "classification.contradicted",
        () ->
            transactions.classify(
                unknown.id(), 0, TreasuryTransactionType.CUSTOMER_WITHDRAWAL, "No customer"));
    var classified =
        transactions.classify(
            unknown.id(), 0, TreasuryTransactionType.SUPPLIER_PAYMENT, "Invoice 12 reviewed");
    assertEquals(TreasuryClassification.ENTITY, classified.classification());
    assertEquals(1, classified.version());
    assertThrows(
        TreasuryErrors.Conflict.class,
        () ->
            transactions.classify(unknown.id(), 0, TreasuryTransactionType.PAYROLL, "Stale copy"));
    var event = audit.history(Resource.TRANSACTION, unknown.id(), 0, 10).getLast();
    assertEquals(Dimension.CLASSIFICATION, event.dimension());
    assertEquals("UNCLASSIFIED", event.fromStatus());
    assertEquals("SUPPLIER_PAYMENT", event.toStatus());
    assertEquals("Invoice 12 reviewed", event.reason());

    batches.create(
        new TreasuryBatchStore.NewBatch("SUPPLIER_PAYMENTS", key(), List.of(unknown.id())));
    refused(
        "classification.final",
        () -> transactions.classify(unknown.id(), 2, TreasuryTransactionType.PAYROLL, "Too late"));
  }

  @Test
  void externalMovementsSettleBeforeTheyReconcile() {
    configure(Map.of());
    var deposit =
        transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "BNT-1"));
    refused(
        "transition.not.allowed",
        () -> transactions.advance(deposit.id(), 0, TreasuryProcessingStatus.SETTLED, null, null));
    transactions.advance(deposit.id(), 0, TreasuryProcessingStatus.ACCEPTED, null, null);
    as(operator);
    refused(
        "reconciliation.not.allowed",
        () ->
            transactions.reconcile(deposit.id(), 1, TreasuryReconciliationStatus.RECONCILED, null));
    as(maker);
    transactions.advance(deposit.id(), 1, TreasuryProcessingStatus.SETTLED, null, null);
    as(operator);
    var reconciled =
        transactions.reconcile(deposit.id(), 2, TreasuryReconciliationStatus.RECONCILED, null);
    assertEquals(TreasuryReconciliationStatus.RECONCILED, reconciled.reconciliationStatus());
    assertEquals(
        List.of(
            "TRANSACTION_RECORDED:CLASSIFICATION:null>REFERENCED_DEPOSIT",
            "STATUS_CHANGED:PROCESSING:DRAFT>ACCEPTED",
            "STATUS_CHANGED:PROCESSING:ACCEPTED>SETTLED",
            "STATUS_CHANGED:RECONCILIATION:PENDING>RECONCILED"),
        trail(Resource.TRANSACTION, deposit.id()));
  }

  @Test
  void aHostToHostInstructionCannotBeAdvancedByHand() {
    configure(Map.of());
    var transaction = transactions.record(withdrawal(key(), "10"));
    for (var next : TreasuryProcessingStatus.values())
      if (next != TreasuryProcessingStatus.CANCELLED)
        refused(
            "transition.not.allowed",
            () -> transactions.advance(transaction.id(), 0, next, null, "By hand"));
    assertEquals(
        TreasuryProcessingStatus.CANCELLED,
        transactions
            .advance(
                transaction.id(), 0, TreasuryProcessingStatus.CANCELLED, null, "Duplicate order")
            .processingStatus());
  }

  @Test
  void aFolioTiesAnAccessoryToItsCustomerCreditAndAmount() {
    configure(Map.of());
    var folio = accessories.generate(accessory("AVALUO-1", "150.00"));
    assertTrue(folio.folio().matches("ACC-20261223-\\d{6,}"));
    assertEquals(folio, accessories.generate(accessory("AVALUO-1", "150")));
    assertThrows(
        TreasuryErrors.Conflict.class, () -> accessories.generate(accessory("AVALUO-1", "151")));

    invalid("accessoryFolio", () -> transactions.record(accessoryPayment(folio.folio(), "149.99")));
    assertEquals(
        CreditAccessoryReference.Status.GENERATED, accessories.find(folio.folio()).status());
    var payment = transactions.record(accessoryPayment(folio.folio(), "150.00"));
    assertEquals(TreasuryClassification.CREDIT_ACCESSORY, payment.classification());
    assertEquals(folio.id(), payment.accessoryId());
    var linked = accessories.find(folio.folio());
    assertEquals(CreditAccessoryReference.Status.LINKED, linked.status());
    assertEquals(payment.id(), linked.transactionId());
    refused(
        "folio.not.available",
        () -> transactions.record(accessoryPayment(folio.folio(), "150.00")));
    refused("folio.not.available", () -> accessories.cancel(folio.folio(), "Not needed"));

    var withoutFolio = transactions.record(accessoryPayment(null, "150.00"));
    assertEquals(TreasuryClassification.UNCLASSIFIED, withoutFolio.classification());

    var unused = accessories.generate(accessory("GPS-1", "80"));
    accessories.cancel(unused.folio(), "Client withdrew");
    refused(
        "folio.not.available", () -> transactions.record(accessoryPayment(unused.folio(), "80")));
    assertEquals(
        List.of("ACCESSORY_GENERATED", "ACCESSORY_CANCELLED:PROCESSING:GENERATED>CANCELLED"),
        trail(Resource.ACCESSORY, unused.id()));
  }

  @Test
  void aFolioNeedsALoanOfThatClientInThatCurrency() {
    configure(Map.of());
    var type = CreditAccessoryReference.Type.GPS;
    assertThrows(
        TreasuryErrors.NotFound.class,
        () ->
            accessories.generate(
                new NewAccessory(NORTH_CLIENT, SOUTH_LOAN, type, "MXN", money("1"), key())));
    invalid(
        "currencyCode",
        () ->
            accessories.generate(
                new NewAccessory(NORTH_CLIENT, DOLLAR_LOAN, type, "MXN", money("1"), key())));
    assertEquals(0, count("m_treasury_credit_accessory"));
  }

  @Test
  void concurrentFoliosAreUniqueAndNeverFail() throws Exception {
    configure(Map.of());
    List<Callable<Object>> calls = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      String key = key();
      calls.add(() -> accessories.generate(accessory(key, "25.50")));
    }
    var results = together(maker, calls);
    for (var result : results)
      assertInstanceOf(CreditAccessoryReference.class, result, result.toString());
    assertEquals(
        24, results.stream().map(r -> ((CreditAccessoryReference) r).folio()).distinct().count());
  }

  @Test
  void oneFolioCannotPayTwoConcurrentMovements() throws Exception {
    configure(Map.of());
    String folio = accessories.generate(accessory(key(), "25.50")).folio();
    List<Callable<Object>> calls = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      NewTransaction request = accessoryPayment(folio, "25.50");
      calls.add(() -> transactions.record(request));
    }
    var results = together(maker, calls);
    assertEquals(1, results.stream().filter(TreasuryTransaction.class::isInstance).count());
    assertEquals(1, count("m_treasury_transaction"));
  }

  @Test
  void tenantsShareNothing() {
    configure(Map.of());
    var one = transactions.record(withdrawal("SAME", "10"));
    String folio = accessories.generate(accessory("SAME", "10")).folio();
    tenant("two");
    assertTrue(configurations.active().isEmpty(), "configuration belongs to one tenant");
    refused("not.enabled", () -> transactions.record(withdrawal("SAME", "10")));
    assertThrows(TreasuryErrors.NotFound.class, () -> transactions.find(one.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> accessories.find(folio));
    assertEquals(List.of(), audit.history(Resource.TRANSACTION, one.id(), 0, 10));
    configure(Map.of());
    transactions.record(withdrawal("SAME", "99"));
    tenant("one");
    assertEquals(0, transactions.find(one.id()).amount().compareTo(money("10")));
    assertEquals(1, count("m_treasury_transaction"));
  }

  @Test
  void officesSeeOnlyTheirOwnBranch() {
    configure(Map.of());
    var transaction = transactions.record(withdrawal(key(), "10"));
    String folio = accessories.generate(accessory(key(), "10")).folio();
    as(north);
    assertEquals(transaction, transactions.find(transaction.id()));
    as(south);
    assertThrows(TreasuryErrors.NotFound.class, () -> transactions.find(transaction.id()));
    assertThrows(TreasuryErrors.NotFound.class, () -> accessories.find(folio));
    assertThrows(TreasuryErrors.NotFound.class, () -> transactions.record(withdrawal(key(), "10")));
    assertThrows(TreasuryErrors.NotFound.class, () -> accessories.generate(accessory(key(), "10")));
    assertThrows(
        TreasuryErrors.NotFound.class,
        () ->
            batches.create(
                new TreasuryBatchStore.NewBatch(
                    "CUSTOMER_PAYMENTS", key(), List.of(transaction.id()))));
    assertEquals(List.of(), search(TreasuryClassification.CUSTOMER));
    assertEquals(List.of(), audit.history(Resource.TRANSACTION, transaction.id(), 0, 10));
  }

  @Test
  void everyOperationChecksItsPermission() {
    configure(Map.of());
    var transaction = transactions.record(withdrawal(key(), "10"));
    as(director);
    denied(() -> transactions.record(withdrawal(key(), "10")));
    denied(() -> accessories.generate(accessory(key(), "10")));
    denied(
        () ->
            transactions.classify(
                transaction.id(), 0, TreasuryTransactionType.PAYROLL, "Not allowed"));
    denied(
        () ->
            transactions.reconcile(
                transaction.id(), 0, TreasuryReconciliationStatus.SUGGESTED, "Not allowed"));
    denied(() -> configurations.propose(1, TreasuryFixtures.json(Map.of())));
    denied(() -> batches.cancel(1, 0, "Not allowed"));
  }

  private List<TreasuryTransaction> search(TreasuryClassification classification) {
    return transactions.search(new Query(TODAY, null, classification, null, null, 0, 50));
  }

  private int count(String table) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }
}
