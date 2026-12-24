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
import org.apache.fineract.treasury.service.TreasuryAuthorizationPolicy.Figures;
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
            new Figures("CUSTOMER_PAYMENTS", items, total, largest));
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
                "CUSTOMER_PAYMENTS", 4, new BigDecimal("2000.01"), new BigDecimal("1000.01")));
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
            new Figures("PAYROLL", 1, BigDecimal.ONE, BigDecimal.ONE));
    assertFalse(result.permitted());
    assertEquals(List.of("SERVICE_NOT_CONFIGURED"), result.reasons());
  }
}
