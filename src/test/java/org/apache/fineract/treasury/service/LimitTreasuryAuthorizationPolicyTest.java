/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Limit;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Outcome;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.apache.fineract.treasury.service.TreasuryAuthorizationPolicy.Figures;
import org.apache.fineract.treasury.service.TreasuryAuthorizationPolicy.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LimitTreasuryAuthorizationPolicyTest {
  private final TreasuryAuthorizationPolicy policy = new LimitTreasuryAuthorizationPolicy();

  @ParameterizedTest
  @CsvSource({
    "1, 0.01,    0.01,    STANDARD,",
    "2, 1500.49, 1000,    STANDARD,",
    "2, 1500.50, 1000,    REINFORCED, WARNING_AMOUNT_REACHED",
    "3, 2000.00, 1000.00, REINFORCED, WARNING_AMOUNT_REACHED",
    "3, 2000.01, 1000.00, EXCEPTION,  BATCH_LIMIT_EXCEEDED",
    "1, 1000.01, 1000.01, EXCEPTION,  TRANSACTION_LIMIT_EXCEEDED",
    "4, 100,     25,      EXCEPTION,  ITEM_LIMIT_EXCEEDED"
  })
  void limitsAreInclusiveMaximums(
      int items, BigDecimal total, BigDecimal largest, Requirement requirement, String reason) {
    var result =
        policy.evaluate(
            TreasuryFixtures.configuration(Map.of()),
            new Figures("CUSTOMER_PAYMENTS", items, total, largest),
            Map.of());
    assertTrue(result.permitted());
    assertEquals(requirement, result.requirement());
    assertEquals(reason == null ? List.of() : List.of(reason), result.reasons());
  }

  @Test
  void exceedingALimitIsProhibitedUnlessExceptionsAreConfigured() {
    Map<String, Object> changes = new HashMap<>();
    changes.put("authorization.limitExceeded", null);
    var result =
        policy.evaluate(
            TreasuryFixtures.configuration(changes),
            new Figures(
                "CUSTOMER_PAYMENTS", 4, new BigDecimal("2000.01"), new BigDecimal("1000.01")),
            Map.of());
    assertFalse(result.permitted());
    assertNull(result.requirement());
    assertEquals(
        List.of("TRANSACTION_LIMIT_EXCEEDED", "BATCH_LIMIT_EXCEEDED", "ITEM_LIMIT_EXCEEDED"),
        result.reasons());
  }

  @Test
  void anUnknownServiceIsNeverPermitted() {
    var result =
        policy.evaluate(
            TreasuryFixtures.configuration(Map.of()),
            new Figures("PAYROLL", 1, BigDecimal.ONE, BigDecimal.ONE),
            Map.of());
    assertFalse(result.permitted());
    assertEquals(List.of("SERVICE_NOT_CONFIGURED"), result.reasons());
  }

  @ParameterizedTest
  @CsvSource({
    // Up to the ceiling an executive may decide; beyond it nobody can.
    "6, 6000.00, 5000.00, EXCEPTION,",
    "1, 5000.01, 5000.01,,          TRANSACTION_CEILING_EXCEEDED",
    "6, 6000.01, 1000.00,,          BATCH_CEILING_EXCEEDED",
    "7, 100,     25,,               ITEM_CEILING_EXCEEDED"
  })
  void nobodyCanOverrideACeiling(
      int items, BigDecimal total, BigDecimal largest, Requirement requirement, String reason) {
    var result = evaluate(items, total, largest, Map.of());
    assertEquals(requirement, result.requirement());
    assertEquals(TreasuryRisk.RED, result.risk());
    if (reason != null) assertTrue(result.reasons().contains(reason), result.reasons().toString());
  }

  @Test
  void theDailyLimitsCountWhatOthersAlreadySubmitted() {
    var used =
        Map.of(
            TreasuryClassification.CUSTOMER, new Usage(new BigDecimal("8000"), 10),
            TreasuryClassification.ENTITY, new Usage(new BigDecimal("900"), 5));
    assertEquals(TreasuryRisk.GREEN, evaluate(1, "99.99", used).risk());
    var warned = evaluate(1, "100", used);
    assertEquals(TreasuryRisk.AMBER, warned.risk());
    assertEquals(Requirement.REINFORCED, warned.requirement());
    assertEquals(List.of("DAILY_WARNING_REACHED"), warned.reasons());

    var daily = warned.checks().stream().filter(check -> check.limit() == Limit.DAILY).toList();
    assertEquals(1, daily.size(), "the limit of the entity group does not apply to customers");
    assertEquals(0, daily.getFirst().evaluated().compareTo(new BigDecimal("9000")));

    var full = Map.of(TreasuryClassification.CREDIT_ACCESSORY, new Usage(money("9999.99"), 1));
    assertEquals(Requirement.REINFORCED, evaluate(1, "0.01", full).requirement());
    assertEquals(List.of("DAILY_LIMIT_EXCEEDED"), evaluate(1, "0.02", full).reasons());
    var beyond = Map.of(TreasuryClassification.CUSTOMER, new Usage(money("11999.99"), 1));
    assertFalse(evaluate(1, "0.02", beyond).permitted());
    assertEquals(List.of("DAILY_CEILING_EXCEEDED"), evaluate(1, "0.02", beyond).reasons());
    var many = Map.of(TreasuryClassification.CUSTOMER, new Usage(BigDecimal.ONE, 50));
    assertEquals(List.of("DAILY_OPERATION_LIMIT_EXCEEDED"), evaluate(1, "1", many).reasons());
  }

  @Test
  void aGroupHasItsOwnDailyLimit() {
    var used =
        Map.of(
            TreasuryClassification.CUSTOMER, new Usage(money("5000"), 1),
            TreasuryClassification.ENTITY, new Usage(money("2999"), 1));
    var figures = new Figures("SUPPLIER_PAYMENTS", 1, money("1.01"), money("1.01"));
    var result = policy.evaluate(TreasuryFixtures.configuration(Map.of()), figures, used);
    assertEquals(Requirement.EXCEPTION, result.requirement());
    var exceeded =
        result.checks().stream().filter(check -> check.outcome() == Outcome.EXCEEDED).toList();
    assertEquals(1, exceeded.size());
    assertEquals(TreasuryClassification.ENTITY, exceeded.getFirst().classification());
  }

  @Test
  void aMissingLimitIsNeverUnlimited() {
    for (String missing :
        List.of(
            "services.0.limits.maximumTransactionAmount",
            "services.0.limits.maximumBatchAmount",
            "services.0.limits.maximumBatchItems",
            "services.0.limits.ceilingTransactionAmount",
            "services.0.limits.ceilingBatchAmount",
            "services.0.limits.ceilingBatchItems",
            "dailyLimits.0.maximumAmount",
            "dailyLimits.0.ceilingAmount",
            "dailyLimits.0.maximumOperations",
            "dailyLimits")) {
      Map<String, Object> changes = new HashMap<>();
      changes.put(missing, null);
      var result =
          policy.evaluate(
              TreasuryFixtures.configuration(changes),
              new Figures("CUSTOMER_PAYMENTS", 1, BigDecimal.ONE, BigDecimal.ONE),
              Map.of());
      assertFalse(result.permitted(), missing);
      assertEquals(TreasuryRisk.UNAVAILABLE, result.risk(), missing);
      assertTrue(result.reasons().getFirst().endsWith("_NOT_CONFIGURED"), missing);
    }
  }

  private TreasuryLimitEvaluation evaluate(
      int items, String amount, Map<TreasuryClassification, Usage> used) {
    return evaluate(items, money(amount), money(amount), used);
  }

  private TreasuryLimitEvaluation evaluate(
      int items, BigDecimal total, BigDecimal largest, Map<TreasuryClassification, Usage> used) {
    return policy.evaluate(
        TreasuryFixtures.configuration(Map.of()),
        new Figures("CUSTOMER_PAYMENTS", items, total, largest),
        used);
  }

  private static BigDecimal money(String value) {
    return new BigDecimal(value);
  }
}
