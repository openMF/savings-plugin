/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpData.OrderStatus;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class StpRulesTest {

  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "TRANSMITTED,  SUBMITTED, IN_PROCESS,   X, APPLIED,    ACKNOWLEDGED, -",
        "TRANSMITTED,  SUBMITTED, APPLIED,      X, APPLIED,    ACCEPTED,     -",
        "UNCERTAIN,    UNKNOWN,   APPLIED,      X, APPLIED,    ACCEPTED,     -",
        "UNCERTAIN,    UNKNOWN,   REJECTED,     X, APPLIED,    REJECTED,     -",
        "ACKNOWLEDGED, SUBMITTED, REJECTED,     X, APPLIED,    REJECTED,     -",
        "ACKNOWLEDGED, SUBMITTED, IN_PROCESS,   X, UNCHANGED,  -,            -",
        "ACCEPTED,     SUBMITTED, APPLIED,      X, UNCHANGED,  -,            -",
        "ACCEPTED,     SUBMITTED, IN_PROCESS,   X, SUPERSEDED, -,            -",
        "ACCEPTED,     SUBMITTED, REJECTED,     X, REVIEW,     -, ANSWER_CONTRADICTS_STATUS",
        "REJECTED,     SUBMITTED, APPLIED,      X, REVIEW,     -, ANSWER_CONTRADICTS_STATUS",
        "TRANSMITTED,  SUBMITTED, APPLIED,      -, REVIEW,     -, RESULT_CODE_MISSING",
        "TRANSMITTED,  SUBMITTED, CANCELLED,    X, REVIEW,     -, CANCELLED_BY_STP",
        "ACCEPTED,     SUBMITTED, RETURNED,     X, REVIEW,     -, RETURNED_BY_STP",
        "UNCERTAIN,    UNKNOWN,   NOT_FOUND,    -, REVIEW,     -, ORDER_NOT_FOUND",
        "TRANSMITTED,  SUBMITTED, UNRECOGNIZED, X, REVIEW,     -, RESULT_CODE_UNKNOWN",
        "TRANSMITTING, PENDING,   APPLIED,      X, REVIEW,     -, ORDER_NOT_SENT",
        "TRANSMITTING, SUBMITTING, APPLIED,     X, REVIEW,     -, ORDER_NOT_SENT",
        "FAILED,       NOT_SENT,  APPLIED,      X, REVIEW,     -, ORDER_NOT_SENT",
      })
  void anAnswerChangesOnlyWhatItProves(
      TreasuryProcessingStatus line,
      OrderStatus order,
      Meaning meaning,
      String status,
      TreasuryResponses.Effect effect,
      TreasuryProcessingStatus next,
      String code) {
    var decision =
        StpTransactionStatusService.decide(order(line, order), event(meaning, status, null, null));
    assertEquals(effect, decision.effect());
    assertEquals(next, decision.next());
    assertEquals(code, decision.code());
  }

  @Test
  void anAnswerMustBeAboutThisOrder() {
    var order = order(TreasuryProcessingStatus.TRANSMITTED, OrderStatus.SUBMITTED);
    assertEquals(
        "REFERENCE_UNMATCHED",
        StpTransactionStatusService.decide(null, event(Meaning.APPLIED, "X", null, null)).code());
    assertEquals(
        "AMOUNT_MISMATCH",
        StpTransactionStatusService.decide(order, event(Meaning.APPLIED, "X", "10.01", "MXN"))
            .code());
    assertEquals(
        "AMOUNT_MISMATCH",
        StpTransactionStatusService.decide(order, event(Meaning.APPLIED, "X", "10", "USD")).code());
    assertNull(
        StpTransactionStatusService.decide(order, event(Meaning.APPLIED, "X", "10.000", "MXN"))
            .code());
  }

  /** No answer of STP settles a payment, whatever it says. */
  @ParameterizedTest
  @EnumSource(Meaning.class)
  void nothingIsSettledByAnAnswer(Meaning meaning) {
    for (var line : TreasuryProcessingStatus.values())
      assertNotEquals(
          TreasuryProcessingStatus.SETTLED,
          StpTransactionStatusService.decide(
                  order(line, OrderStatus.SUBMITTED), event(meaning, "X", null, null))
              .next());
  }

  @ParameterizedTest
  @CsvSource({
    "999180000000000206, true",
    "999180000000000207, false",
    "032180000118359719, true",
    "032180000118359718, false",
    "99918000000000020, false",
    "9991800000000002O6, false"
  })
  void checksTheDigitOfAClabe(String account, boolean valid) {
    assertEquals(valid, StpOutboundTransactionService.isClabe(account));
  }

  @ParameterizedTest
  @EnumSource(TreasuryTransactionType.class)
  void onlyTheMoneyOfCustomersIsReserved(TreasuryTransactionType type) {
    assertEquals(
        type == TreasuryTransactionType.STP_OUTGOING
            || type == TreasuryTransactionType.CUSTOMER_WITHDRAWAL,
        StpOutboundTransactionService.isPaidByCustomer(type));
  }

  @Test
  void codesThatDoNotFitALineStayWithTheOrder() {
    assertEquals("SYN-NO", StpTransactionStatusService.code("SYN-NO"));
    assertEquals("SEE_ORDER", StpTransactionStatusService.code("Rejected: the account is closed"));
    assertEquals("SEE_ORDER", StpTransactionStatusService.code(null));
  }

  @Test
  void accountsAppearByTheirLastDigitsOnly() {
    assertEquals("****0206", StpData.masked("999180000000000206"));
    assertEquals("****", StpData.masked("0206"));
    assertNull(StpData.masked(null));
    assertEquals("a b", StpData.text(" a\nb ", 10));
    assertEquals("abc", StpData.text("abcdef", 3));
    assertNull(StpData.text(" \t", 3));
    var order = order(TreasuryProcessingStatus.TRANSMITTED, OrderStatus.SUBMITTED);
    for (Object value :
        new Object[] {
          order,
          order.toProvider(),
          event(Meaning.APPLIED, "X", "10", "MXN"),
          new StpProvider.Party("999180000000000206", "Name", "1"),
          new StpProvider.Message(java.util.Map.of("h", "999180000000000206"), new byte[3])
        }) {
      assertFalse(value.toString().contains("999180000000000206"), value::toString);
      assertFalse(value.toString().contains("Name"), value::toString);
    }
  }

  @Test
  void aRefusalWithoutACodeIsNoRefusal() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new StpProvider.Submission(StpProvider.Result.REFUSED, "R", " "));
  }

  private static StpOrders.Row order(TreasuryProcessingStatus line, OrderStatus status) {
    return new StpOrders.Row(
        1,
        2,
        3,
        status,
        1,
        null,
        20L,
        10L,
        2,
        "TRX-1",
        line,
        "STP-1",
        null,
        LocalDate.of(2026, 12, 23),
        "MXN",
        new BigDecimal("10.000000"),
        "Name",
        "999180000000000206",
        null,
        "Rent");
  }

  private static StpEvents.Row event(
      Meaning meaning, String status, String amount, String currency) {
    return new StpEvents.Row(
        1,
        Kind.ORDER_STATUS,
        "STP-1",
        null,
        status,
        meaning,
        currency,
        amount == null ? null : new BigDecimal(amount),
        "999180000000000206",
        null,
        null,
        LocalDate.of(2026, 12, 23),
        EventStatus.RECEIVED,
        null,
        null,
        null,
        null);
  }
}
