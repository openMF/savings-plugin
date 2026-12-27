/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.CreditAccessoryReferenceGenerator.NewAccessory;
import org.apache.fineract.treasury.service.StpOutboundTransactionService.NewPayment;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What may become a payment through STP, and expenses of credits. Nothing is sent here. */
class StpPaymentIntegrationTest extends StpSupport {
  private static final Window PAGE = new Window(0, 50, null, "ASC");

  @Test
  void recordsACustomerPaymentWithoutSendingOrReservingAnything() {
    var payment = payments.create(transfer("P-1", "150.25"));
    assertEquals(TreasuryTransactionType.STP_OUTGOING, payment.type());
    assertEquals(TreasuryClassification.CUSTOMER, payment.classification());
    assertEquals(TreasuryDirection.OUTGOING, payment.direction());
    assertEquals(TreasuryChannel.STP, payment.channel());
    assertEquals(TreasuryExecutionMode.PAYMENT_ORDER, payment.executionMode());
    assertEquals(TreasuryAuthorizationStatus.UNSUBMITTED, payment.authorizationStatus());
    assertEquals(TreasuryProcessingStatus.DRAFT, payment.processingStatus());
    assertEquals(NORTH, payment.officeId());
    assertEquals(TODAY, payment.businessDate());
    assertEquals("BENEFICIARY-0772", payment.destinationAccountReference());
    assertEquals(money("0"), held());
    assertEquals(List.of(), stp.submissions());

    as(supervisor);
    var detail = stpMonitor.movement(payment.id());
    assertEquals("****0772", detail.payment().beneficiaryAccount());
    assertEquals(NORTH_SAVINGS, detail.payment().savingsAccountId());
    as(operator);
    detail = stpMonitor.movement(payment.id());
    assertNull(detail.payment().beneficiaryAccount(), "without READ_CLIENT");
    assertNull(detail.payment().beneficiaryName());
    assertNull(detail.payment().savingsAccountId());
    assertNull(detail.movement().transaction().clientId());
    as(south);
    assertThrows(TreasuryErrors.NotFound.class, () -> stpMonitor.movement(payment.id()));
  }

  @Test
  void aRepeatedRequestReturnsTheSamePayment() throws Exception {
    var first = payments.create(transfer("P-1", "150.25"));
    assertEquals(first.id(), payments.create(transfer("P-1", "150.250")).id());
    businessDate(TODAY.plusDays(1));
    assertEquals(first.id(), payments.create(transfer("P-1", "150.25")).id(), "a day later");
    businessDate(TODAY);
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> payments.create(payment("P-1", "150.25", "Rent", SOUTH_CLABE)));
    assertThrows(
        TreasuryErrors.Conflict.class,
        () -> payments.create(payment("P-1", "150.25", "Other", BENEFICIARY)));

    List<Callable<TreasuryTransaction>> calls = new ArrayList<>();
    for (int i = 0; i < 6; i++) calls.add(() -> payments.create(transfer("P-2", "10")));
    for (var result : together(maker, calls))
      assertTrue(
          result instanceof TreasuryTransaction || conflicts().contains(result.getClass()),
          result::toString);
    assertEquals(2, count("m_treasury_transaction"));
    assertEquals(2, count("m_treasury_stp_payment"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"999180000000000771", "99918000000000077", "9991800000000007722", "ABC", " "})
  void refusesAnAccountThatCannotExist(String account) {
    invalid("beneficiaryAccount", () -> payments.create(payment("P-1", "1", "Rent", account)));
    assertEquals(0, count("m_treasury_transaction"));
  }

  @Test
  void theAccountThatPaysMustBelongToTheCustomerAndHaveTheMoney() {
    refused("insufficient.funds", () -> payments.create(transfer("P-1", "1000.01")));
    var foreign =
        new NewPayment(
            "STP",
            "OUTGOING",
            "P-1",
            "MXN",
            money("1"),
            NORTH_CLIENT,
            null,
            null,
            SOUTH_SAVINGS,
            "STP-CUSTOMERS",
            "Somebody",
            BENEFICIARY,
            null,
            "Rent");
    refused("paying.account.not.found", () -> payments.create(foreign));
    var nobody =
        new NewPayment(
            "STP",
            "OUTGOING",
            "P-1",
            "MXN",
            money("1"),
            NORTH_CLIENT,
            null,
            null,
            null,
            "STP-CUSTOMERS",
            "Somebody",
            BENEFICIARY,
            null,
            "Rent");
    invalid("savingsAccountId", () -> payments.create(nobody));
    jdbc.update("UPDATE m_savings_account SET status_enum = 600 WHERE id = ?", NORTH_SAVINGS);
    refused("paying.account.not.available", () -> payments.create(transfer("P-1", "1")));
    as(south);
    assertThrows(
        TreasuryErrors.NotFound.class,
        () -> payments.create(transfer("P-1", "1")),
        "a customer of another office");
    as(operator);
    denied(() -> payments.create(transfer("P-1", "1")));
    assertEquals(0, count("m_treasury_transaction"), "nothing of it stays");
  }

  @Test
  void theContractDecidesWhatItCanCarry() {
    refused(
        "order.not.accepted",
        () -> payments.create(payment("P-1", "1", "x".repeat(41), BENEFICIARY)));
    invalid("concept", () -> payments.create(payment("P-1", "1", "two\nlines", BENEFICIARY)));
    assertEquals(0, count("m_treasury_transaction"));
  }

  @Test
  void needsStpToBeEnabledAndAnAccountOfThatChannel() {
    enableStp(Map.of("stp.enabled", false));
    refused("stp.disabled", () -> payments.create(transfer("P-1", "1")));
    enableStp(Map.of());
    var bank =
        new NewPayment(
            "STP",
            "OUTGOING",
            "P-1",
            "MXN",
            money("1"),
            NORTH_CLIENT,
            null,
            null,
            NORTH_SAVINGS,
            "BANORTE-CUSTOMERS",
            "Somebody",
            BENEFICIARY,
            null,
            "Rent");
    invalid("settlementAccountReference", () -> payments.create(bank));
  }

  /** Nobody can get an order without a payee through the general interface. */
  @Test
  void theGeneralInterfaceDoesNotTakeOrders() {
    var order =
        new NewTransaction(
            "STP",
            "OUTGOING",
            key(),
            NORTH,
            TODAY,
            TreasuryDirection.OUTGOING,
            TreasuryChannel.STP,
            TreasuryExecutionMode.PAYMENT_ORDER,
            "MXN",
            money("1"),
            NORTH_CLIENT,
            null,
            null,
            "STP-CUSTOMERS",
            "BENEFICIARY-0772",
            null);
    invalid("executionMode", () -> transactions.record(order));
    var reserved =
        new NewTransaction(
            "STP",
            "INCOMING",
            "STP-EVENT:1",
            NORTH,
            TODAY,
            TreasuryDirection.INCOMING,
            TreasuryChannel.STP,
            TreasuryExecutionMode.EXTERNAL,
            "MXN",
            money("1"),
            NORTH_CLIENT,
            null,
            null,
            null,
            "SAVINGS-20",
            "T-1");
    invalid("idempotencyKey", () -> transactions.record(reserved));
  }

  @Test
  void customersAndTheInstitutionAreNeverMixed() {
    var customer = payments.create(transfer(key(), "10"));
    var supplier = payments.create(institutional("ERP", "SUPPLIER", "20"));
    assertEquals(TreasuryClassification.ENTITY, supplier.classification());
    refused("transaction.not.eligible", () -> batchOf("STP_PAYMENTS", List.of(customer, supplier)));
    refused("transaction.not.eligible", () -> batchOf("STP_SUPPLIERS", List.of(customer)));
    // A payment through STP cannot leave in a file to the bank, nor the other way round.
    refused("transaction.not.eligible", () -> batchOf("CUSTOMER_PAYMENTS", List.of(customer)));
    var file = transactions.record(withdrawal(key(), "5"));
    refused("transaction.not.eligible", () -> batchOf("STP_PAYMENTS", List.of(file)));

    refused(
        "classification.not.transmissible",
        () -> payments.create(institutional("HR", "PAYROLL", "30")));
    refused(
        "classification.not.transmissible",
        () -> payments.create(institutional("HR", "OTHER", "30")));
    assertEquals(0, count("m_treasury_transaction WHERE classification = 'ADMINISTRATIVE'"));

    var unknown = payments.create(institutional("ERP", "WHATEVER", "40"));
    assertEquals(TreasuryClassification.UNCLASSIFIED, unknown.classification());
    refused("transaction.not.eligible", () -> batchOf("STP_SUPPLIERS", List.of(unknown)));
    as(supervisor);
    var unmatched =
        stpMonitor.movements(
            new StpMonitor.Filter(null, null, null, null, null, null, null, null, null, null, true),
            PAGE);
    assertEquals(List.of(unknown.id()), ids(unmatched.getPageItems()));
    as(maker);
    var classified =
        transactions.classify(
            unknown.id(), unknown.version(), TreasuryTransactionType.SUPPLIER_PAYMENT, "Invoice 7");
    assertNotNull(batchOf("STP_SUPPLIERS", List.of(classified)));
  }

  private static List<Long> ids(List<StpData.Movement> movements) {
    return movements.stream().map(m -> m.transaction().id()).toList();
  }

  private NewPayment institutional(String system, String category, String amount) {
    return new NewPayment(
        system,
        category,
        key(),
        "MXN",
        money(amount),
        null,
        null,
        null,
        null,
        "STP-OPERATING",
        "Synthetic Supplier",
        BENEFICIARY,
        null,
        "Invoice");
  }

  /** What was signed includes the payee, whatever account of the same bank ends alike. */
  @Test
  void theSignedContentCoversThePayee() {
    var one = batchOf("STP_PAYMENTS", List.of(payments.create(transfer(key(), "10"))));
    var two =
        batchOf(
            "STP_PAYMENTS", List.of(payments.create(payment(key(), "10", "Another", BENEFICIARY))));
    assertNotEquals(one.contentHash(), two.contentHash());
    String fingerprints = "SELECT COUNT(DISTINCT fingerprint) FROM m_treasury_stp_payment";
    assertEquals(2, jdbc.queryForObject(fingerprints, Integer.class));
  }

  @Test
  void anExpenseKeepsItsFolioThroughThePayment() {
    var accessory = accessories.generate(accessory("A-1", "250.50"));
    assertEquals(accessory.folio(), accessories.generate(accessory("A-1", "250.50")).folio());
    assertThrows(
        TreasuryErrors.Conflict.class, () -> accessories.generate(accessory("A-1", "251")));

    var payment = payments.create(expense("E-1", accessory.folio(), "250.50"));
    assertEquals(TreasuryClassification.CREDIT_ACCESSORY, payment.classification());
    assertEquals(accessory.id(), payment.accessoryId());
    assertEquals(payment.id(), payments.create(expense("E-1", accessory.folio(), "250.50")).id());
    refused(
        "folio.not.available", () -> payments.create(expense("E-2", accessory.folio(), "250.50")));
    refused("transaction.not.eligible", () -> batchOf("STP_PAYMENTS", List.of(payment)));
    var batch = batchOf("STP_ACCESSORIES", List.of(payment));
    sign(batch);
    agent();

    as(supervisor);
    var found = accessoryMonitor.accessory(accessory.folio());
    assertEquals(CreditAccessoryReference.Status.LINKED, found.reference().status());
    assertEquals(payment.id(), found.payment().transactionId());
    assertEquals(TreasuryChannel.STP, found.payment().channel());
    assertEquals(TreasuryAuthorizationStatus.AUTHORIZED, found.payment().authorizationStatus());
    assertEquals(TreasuryProcessingStatus.TRANSMITTED, found.payment().processingStatus());
    assertEquals(tracking(batch, 0), found.payment().trackingReference());
    var filter =
        new CreditAccessoryMonitor.Filter(
            TODAY,
            NORTH_CLIENT,
            NORTH_LOAN,
            CreditAccessoryReference.Type.APPRAISAL,
            CreditAccessoryReference.Status.LINKED,
            "MXN",
            TreasuryChannel.STP,
            TreasuryProcessingStatus.TRANSMITTED,
            tracking(batch, 0));
    assertEquals(1, accessoryMonitor.accessories(filter, PAGE).getTotalFilteredRecords());
    as(operator);
    denied(() -> accessoryMonitor.accessory(accessory.folio()));
    assertEquals(money("0"), held(), "the institution pays this, not the customer");
  }

  @Test
  void anExpenseNeedsACreditOfItsCustomer() {
    assertThrows(
        TreasuryErrors.NotFound.class,
        () ->
            accessories.generate(
                new NewAccessory(
                    NORTH_CLIENT,
                    SOUTH_LOAN,
                    CreditAccessoryReference.Type.APPRAISAL,
                    "MXN",
                    money("1"),
                    "A-1")));
    var folio = accessories.generate(accessory("A-1", "250.50")).folio();
    invalid("accessoryFolio", () -> payments.create(expense("E-1", folio, "250.51")));
    assertEquals(0, count("m_treasury_transaction"));
    assertEquals(
        CreditAccessoryReference.Status.GENERATED,
        accessories.find(folio).status(),
        "a refused payment leaves the folio free");
  }

  @ParameterizedTest
  @CsvSource({"repeatable read", "read committed"})
  void foliosAreUniqueWhoeverAsksAtTheSameTime(String level) throws Exception {
    isolation(level);
    List<Callable<String>> calls = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      String key = "A-" + i;
      calls.add(
          () -> {
            // A lost race is answered with a conflict, and the caller asks again.
            for (int attempt = 0; ; attempt++)
              try {
                return accessories.generate(accessory(key, "10")).folio();
              } catch (RuntimeException e) {
                if (attempt == 50 || !conflicts().contains(e.getClass())) throw e;
              }
          });
    }
    var folios = together(maker, calls);
    assertTrue(folios.stream().allMatch(String.class::isInstance), folios::toString);
    assertEquals(8, folios.stream().distinct().count());
    assertEquals(8, count("m_treasury_credit_accessory"));
  }
}
