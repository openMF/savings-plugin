/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class TreasuryBatchEligibilityTest {

  private static TreasuryTransaction transaction(
      TreasuryTransactionType type,
      TreasuryExecutionMode mode,
      String currency,
      String account,
      TreasuryProcessingStatus processing,
      TreasuryAuthorizationStatus authorization) {
    var now = Instant.EPOCH;
    return new TreasuryTransaction(
        1,
        "TRX-1",
        "CORE",
        "X",
        1,
        LocalDate.EPOCH,
        type,
        type.classification(),
        TreasuryDirection.OUTGOING,
        TreasuryChannel.BANORTE,
        mode,
        currency,
        BigDecimal.TEN,
        null,
        null,
        null,
        account,
        "BENEFICIARY-1",
        null,
        processing,
        authorization,
        TreasuryReconciliationStatus.PENDING,
        1,
        1,
        now,
        now,
        0);
  }

  private static TreasuryTransaction draft(TreasuryTransactionType type, String account) {
    return transaction(
        type,
        TreasuryExecutionMode.HOST_TO_HOST,
        "MXN",
        account,
        TreasuryProcessingStatus.DRAFT,
        TreasuryAuthorizationStatus.UNSUBMITTED);
  }

  private static String blocker(String service, TreasuryTransaction transaction) {
    return TreasuryBatchEligibility.blocker(
        TreasuryFixtures.configuration(Map.of()), service, transaction);
  }

  @ParameterizedTest
  @CsvSource({
    "CUSTOMER_PAYMENTS,  CREDIT_DISBURSEMENT, BANORTE-CUSTOMERS,",
    "CUSTOMER_PAYMENTS,  CUSTOMER_WITHDRAWAL, BANORTE-CUSTOMERS,",
    "ACCESSORY_PAYMENTS, CREDIT_ACCESSORY,    BANORTE-OPERATING,",
    "SUPPLIER_PAYMENTS,  SUPPLIER_PAYMENT,    BANORTE-OPERATING,",
    "CUSTOMER_PAYMENTS,  SUPPLIER_PAYMENT,    BANORTE-CUSTOMERS, CLASSIFICATION_MISMATCH",
    "SUPPLIER_PAYMENTS,  CREDIT_DISBURSEMENT, BANORTE-OPERATING, CLASSIFICATION_MISMATCH",
    "SUPPLIER_PAYMENTS,  CREDIT_ACCESSORY,    BANORTE-OPERATING, CLASSIFICATION_MISMATCH",
    "SUPPLIER_PAYMENTS,  INTERNAL_TREASURY_MOVEMENT, BANORTE-OPERATING, TYPE_NOT_CONTRACTED",
    "CUSTOMER_PAYMENTS,  CUSTOMER_WITHDRAWAL, BANORTE-OPERATING, ACCOUNT_MISMATCH",
    "UNKNOWN,            CUSTOMER_WITHDRAWAL, BANORTE-CUSTOMERS, SERVICE_NOT_CONFIGURED"
  })
  void serviceDecidesWhatMayTravel(
      String service, TreasuryTransactionType type, String account, String expected) {
    assertEquals(expected, blocker(service, draft(type, account)));
  }

  @ParameterizedTest
  @EnumSource(
      value = TreasuryTransactionType.class,
      names = {"PAYROLL", "OTHER_ADMINISTRATIVE", "UNCLASSIFIED"})
  void administrativeAndUnknownMovementsAreExcludedFromEveryService(TreasuryTransactionType type) {
    var configuration = TreasuryFixtures.configuration(Map.of());
    for (var service : configuration.services())
      assertEquals(
          "CLASSIFICATION_NOT_TRANSMISSIBLE",
          TreasuryBatchEligibility.blocker(
              configuration, service.code(), draft(type, service.accountReference())));
  }

  @Test
  void entityOperationsNeedAnExplicitContract() {
    var configuration =
        TreasuryFixtures.configuration(Map.of("services.3.entityOperationsContracted", false));
    assertEquals(
        "ENTITY_OPERATIONS_NOT_CONTRACTED",
        TreasuryBatchEligibility.blocker(
            configuration,
            "SUPPLIER_PAYMENTS",
            draft(TreasuryTransactionType.SUPPLIER_PAYMENT, "BANORTE-OPERATING")));
  }

  @Test
  void onlyAvailableInstructionsInTheServiceCurrencyQualify() {
    var type = TreasuryTransactionType.CUSTOMER_WITHDRAWAL;
    var h2h = TreasuryExecutionMode.HOST_TO_HOST;
    var draft = TreasuryProcessingStatus.DRAFT;
    var unsubmitted = TreasuryAuthorizationStatus.UNSUBMITTED;
    String account = "BANORTE-CUSTOMERS";
    assertEquals(
        "NOT_A_HOST_TO_HOST_INSTRUCTION",
        blocker(
            "CUSTOMER_PAYMENTS",
            transaction(
                type,
                TreasuryExecutionMode.EXTERNAL,
                "MXN",
                account,
                draft,
                TreasuryAuthorizationStatus.NOT_REQUIRED)));
    assertEquals(
        "CURRENCY_MISMATCH",
        blocker("CUSTOMER_PAYMENTS", transaction(type, h2h, "USD", account, draft, unsubmitted)));
    for (var status : TreasuryProcessingStatus.values())
      assertEquals(
          status == draft ? null : "NOT_AVAILABLE",
          blocker(
              "CUSTOMER_PAYMENTS", transaction(type, h2h, "MXN", account, status, unsubmitted)));
    assertEquals(
        "NOT_AVAILABLE",
        blocker(
            "CUSTOMER_PAYMENTS",
            transaction(
                type, h2h, "MXN", account, draft, TreasuryAuthorizationStatus.PENDING_CHECKER)));
  }
}
