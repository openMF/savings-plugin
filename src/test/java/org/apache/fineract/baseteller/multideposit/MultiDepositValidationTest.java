/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.BaseTellerCheckClearingStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashLine;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MultiDepositValidationTest {

  private static final String CASH =
      "\"denominations\":[{\"denominationId\":\"MXN-500\",\"quantity\":10}]";

  private static String code(final Runnable action) {
    return assertThrows(GeneralPlatformDomainRuleException.class, action::run)
        .getGlobalisationMessageCode();
  }

  @Test
  void openParsesTypedRequest() {
    final var request =
        MultiDepositValidation.parseOpen(
            "{\"idempotencyKey\":\"open-1\",\"clientId\":7,\"currencyCode\":\"mxn\","
                + "\"paymentTypeId\":2,\"amount\":5000,"
                + CASH
                + "}");
    assertEquals(7L, request.clientId());
    assertEquals(new BigDecimal("5000"), request.amount());
    assertEquals(1, request.denominations().size());
  }

  @Test
  void unknownFieldsAndWrongJsonTypesAreRejected() {
    assertTrue(
        code(() ->
                MultiDepositValidation.parseOpen(
                    "{\"idempotencyKey\":\"k\",\"clientId\":7,\"currencyCode\":\"MXN\","
                        + "\"paymentTypeId\":2,\"amount\":5000,\"office\":1,"
                        + CASH
                        + "}"))
            .endsWith("request.field.unsupported"));
    assertTrue(
        code(() ->
                MultiDepositValidation.parseOpen(
                    "{\"idempotencyKey\":\"k\",\"clientId\":\"7\",\"currencyCode\":\"MXN\","
                        + "\"paymentTypeId\":2,\"amount\":5000,"
                        + CASH
                        + "}"))
            .endsWith("request.malformed"));
    assertTrue(code(() -> MultiDepositValidation.parseOpen("[]")).endsWith("request.malformed"));
    assertTrue(code(() -> MultiDepositValidation.parseOpen("{")).endsWith("request.malformed"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "has space", "semi;colon", "ä"})
  void idempotencyKeysAreRestricted(final String key) {
    assertTrue(
        code(() ->
                MultiDepositValidation.parseTender(
                    "{\"idempotencyKey\":\""
                        + key
                        + "\",\"expectedVersion\":1,\"amount\":5000,"
                        + CASH
                        + "}"))
            .endsWith("idempotency.invalid"));
  }

  @Test
  void amountsMustBePositiveBoundedAndPrecise() {
    assertTrue(code(() -> tender("0")).endsWith("amount.invalid"));
    assertTrue(code(() -> tender("-5")).endsWith("amount.invalid"));
    assertTrue(code(() -> tender("10000000000000")).endsWith("amount.overflow"));
    assertTrue(code(() -> tender("1.0000001")).endsWith("amount.precision"));
  }

  private static void tender(final String amount) {
    MultiDepositValidation.parseTender(
        "{\"idempotencyKey\":\"t-1\",\"expectedVersion\":1,\"amount\":"
            + amount
            + ","
            + CASH
            + "}");
  }

  @Test
  void denominationsRejectDuplicatesNegativesFractionsAndEmptyCounts() {
    assertTrue(
        code(() ->
                MultiDepositValidation.validateCashLines(
                    List.of(line("MXN-500", "1"), line("mxn-500 ", "2")), true))
            .endsWith("denomination.duplicate"));
    assertTrue(
        code(() -> MultiDepositValidation.validateCashLines(List.of(line("MXN-500", "-1")), true))
            .endsWith("denomination.quantity.invalid"));
    assertTrue(
        code(() -> MultiDepositValidation.validateCashLines(List.of(line("MXN-500", "1.5")), true))
            .endsWith("denomination.quantity.invalid"));
    assertTrue(
        code(() -> MultiDepositValidation.validateCashLines(List.of(line("MXN-500", "0")), true))
            .endsWith("denominations.required"));
    assertTrue(
        code(() -> MultiDepositValidation.validateCashLines(List.of(), true))
            .endsWith("denominations.required"));
  }

  private static CashLine line(final String id, final String quantity) {
    return new CashLine(id, null, new BigDecimal(quantity));
  }

  @Test
  void cashDepositsCarryNoChecksAndNoPaymentType() {
    assertTrue(
        code(() ->
                MultiDepositValidation.parseDeposit(
                    "{\"idempotencyKey\":\"d-1\",\"expectedVersion\":1,\"savingsAccountId\":3,"
                        + "\"fundingType\":\"CASH\",\"amount\":100,\"paymentTypeId\":2}"))
            .endsWith("cash.payment.type.forbidden"));
    final var cash =
        MultiDepositValidation.parseDeposit(
            "{\"idempotencyKey\":\"d-1\",\"expectedVersion\":1,\"savingsAccountId\":3,"
                + "\"fundingType\":\"cash\",\"amount\":100}");
    assertEquals("CASH", cash.fundingType());
  }

  @Test
  void checkDepositsNeedChecksAndRejectMixedClearing() {
    assertTrue(code(() -> checkDeposit("")).endsWith("check.details.required"));
    assertTrue(
        code(() ->
                checkDeposit(
                    check("1", "50", "CLEARED") + "," + check("2", "50", "SUBJECT_TO_COLLECTION")))
            .endsWith("check.clearing.mixed"));
    assertTrue(
        code(() -> checkDeposit(check("1", "100", "BOUNCED")))
            .endsWith("check.clearing.status.invalid"));
    final var request = checkDeposit(check("1", "60", null) + "," + check("2", "40", null));
    assertEquals(2, request.checks().size());
    assertEquals(null, request.checks().getFirst().clearingStatus());
    assertEquals(
        BaseTellerCheckClearingStatus.CLEARED,
        checkDeposit(check("1", "100", "cleared")).checks().getFirst().clearingStatus());
  }

  private static MultiDepositRequest.Deposit checkDeposit(final String checks) {
    return MultiDepositValidation.parseDeposit(
        "{\"idempotencyKey\":\"d-2\",\"expectedVersion\":1,\"savingsAccountId\":3,"
            + "\"fundingType\":\"CHECK\",\"amount\":100,\"paymentTypeId\":4,\"checks\":["
            + checks
            + "]}");
  }

  private static String check(final String number, final String amount, final String status) {
    return "{\"checkType\":\"OWN\",\"bank\":\"Bank\",\"checkNumber\":\""
        + number
        + "\",\"amount\":"
        + amount
        + (status == null ? "" : ",\"clearingStatus\":\"" + status + "\"")
        + "}";
  }

  @Test
  void changeAndCancelRequireExplicitConfirmation() {
    assertTrue(
        code(() ->
                MultiDepositValidation.parseChange(
                    "{\"idempotencyKey\":\"c-1\",\"expectedVersion\":3,\"amount\":1750,"
                        + CASH
                        + "}"))
            .endsWith("change.confirmation.required"));
    assertTrue(
        code(() ->
                MultiDepositValidation.parseChange(
                    "{\"idempotencyKey\":\"c-1\",\"expectedVersion\":3,\"amount\":1750,"
                        + "\"confirmed\":false,"
                        + CASH
                        + "}"))
            .endsWith("change.confirmation.required"));
    assertTrue(
        code(() ->
                MultiDepositValidation.parseClosing(
                    "{\"idempotencyKey\":\"x-1\",\"expectedVersion\":3}", true))
            .endsWith("confirmation.required"));
    MultiDepositValidation.parseClosing(
        "{\"idempotencyKey\":\"x-1\",\"expectedVersion\":3}", false);
    assertTrue(
        code(() ->
                MultiDepositValidation.parseClosing(
                    "{\"idempotencyKey\":\"x-1\",\"expectedVersion\":-1}", false))
            .endsWith("version.invalid"));
  }

  @Test
  void fingerprintsIgnoreDenominationOrderAndZeroRowsButNotContent() {
    final String a =
        MultiDepositValidation.canonicalCash(
            List.of(line("MXN-500", "2"), line("MXN-100", "1"), line("MXN-50", "0")));
    final String b =
        MultiDepositValidation.canonicalCash(List.of(line("MXN-100", "1"), line("MXN-500", "2")));
    assertEquals(a, b);
    assertEquals(
        MultiDepositValidation.fingerprint("T", 1L, 9L, new BigDecimal("10.0"), a),
        MultiDepositValidation.fingerprint("T", 1L, 9L, new BigDecimal("10"), b));
    assertNotEquals(
        MultiDepositValidation.fingerprint("T", 1L, 9L, new BigDecimal("10"), a),
        MultiDepositValidation.fingerprint("T", 2L, 9L, new BigDecimal("10"), a));
    assertNotEquals(
        MultiDepositValidation.fingerprint("T", 1L, 9L, new BigDecimal("10"), a),
        MultiDepositValidation.fingerprint("T", 1L, 9L, new BigDecimal("11"), a));
  }
}
