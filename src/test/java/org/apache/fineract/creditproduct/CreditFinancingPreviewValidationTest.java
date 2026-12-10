/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CreditFinancingPreviewValidationTest {
  final CreditFinancingPreviewValidation validation = new CreditFinancingPreviewValidation();

  String rejected(Map<String, ?> changes) {
    return rejectedJson(json(7, 5, changes));
  }

  String rejectedJson(String json) {
    var failure =
        assertThrows(PlatformApiDataValidationException.class, () -> validation.parse(json));
    assertEquals(CreditFinancingPreviewValidation.INVALID, failure.getGlobalisationMessageCode());
    return failure.getErrors().getFirst().getParameterName();
  }

  static Map<String, Object> changes(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  @Test
  void referenceRequestParses() {
    var r =
        validation.parse(
            json(7, 5, Map.of("policyVersion", 1, "referenceAmountToDisburse", 950000)));
    assertEquals(7L, r.loanProductId());
    assertEquals(0, new BigDecimal("1000000").compareTo(r.quotationAmount()));
    assertEquals(1L, r.policyVersion());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "verifiedTcgBalance",
        "requiredLiquidCollateral",
        "renewalSettlementAmount",
        "grossDisbursement",
        "availableBalance"
      })
  void clientSuppliedBalancesAndResultsAreRejected(String field) {
    assertEquals(field, rejected(Map.of(field, 100000)));
  }

  @Test
  void negativeOrMalformedAmountsAreRejected() {
    for (String field :
        List.of(
            "quotationAmount",
            "downPaymentAmount",
            "downPaymentPercentage",
            "referenceAmountToDisburse",
            "expectedRenewalSettlement")) assertEquals(field, rejected(Map.of(field, -1)), field);
    assertEquals("quotationAmount", rejected(Map.of("quotationAmount", 0)));
    assertEquals("quotationAmount", rejected(changes("quotationAmount", null)));
    assertEquals("downPaymentPercentage", rejected(Map.of("downPaymentPercentage", 100)));
    assertEquals("referenceAmountToDisburse", rejected(Map.of("referenceAmountToDisburse", 0)));
    assertEquals("quotationAmount", rejected(Map.of("quotationAmount", "1000000")));
    assertEquals("quotationAmount", rejected(Map.of("quotationAmount", 1.0000001)));
  }

  @Test
  void identifiersAndCurrencyAreRequired() {
    assertEquals(
        "loanProductId",
        rejectedJson(json(7, 5, Map.of()).replace("\"loanProductId\":7", "\"loanProductId\":0")));
    assertEquals("clientId", rejected(changes("clientId", null)));
    assertEquals("currencyCode", rejected(Map.of("currencyCode", "mxn")));
    assertEquals("policyVersion", rejected(Map.of("policyVersion", 0)));
  }

  @Test
  void renewalAndCollateralReferencesAreChecked() {
    assertEquals("expectedRenewalSettlement", rejected(Map.of("expectedRenewalSettlement", 1)));
    assertEquals("renewalLoanId", rejected(Map.of("renewalLoanId", 0)));
    assertEquals(
        "collateralSavingsAccountIds",
        rejected(Map.of("collateralSavingsAccountIds", List.of(3, 3))));
    assertEquals(
        "collateralSavingsAccountIds[0]",
        rejected(Map.of("collateralSavingsAccountIds", List.of(0))));
    assertEquals(
        "collateralSavingsAccountIds",
        rejected(
            Map.of("collateralSavingsAccountIds", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11))));
  }

  @Test
  void adjustmentsNeedCodesDirectionsAmountsAndApprovals() {
    var valid =
        Map.of("code", "A", "direction", "INCREASE", "amount", 1, "approvalReference", "M-1");
    validation.parse(json(7, 5, Map.of("adjustments", List.of(valid))));
    assertEquals("adjustments[1].code", rejected(Map.of("adjustments", List.of(valid, valid))));
    assertEquals(
        "adjustments[0].direction",
        rejected(
            Map.of(
                "adjustments",
                List.of(Map.of("code", "A", "amount", 1, "approvalReference", "M")))));
    assertEquals(
        "adjustments[0].amount",
        rejected(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code",
                        "A",
                        "direction",
                        "DECREASE",
                        "amount",
                        0,
                        "approvalReference",
                        "M")))));
    assertEquals(
        "adjustments[0].approvalReference",
        rejected(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code",
                        "A",
                        "direction",
                        "DECREASE",
                        "amount",
                        1,
                        "approvalReference",
                        " ")))));
    assertEquals(
        "adjustments[0].direction",
        rejected(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code", "A", "direction", "UP", "amount", 1, "approvalReference", "M")))));
  }

  @Test
  void feeSelectionsAreUniqueAndTyped() {
    var fee = Map.of("code", "LIFE_INSURANCE", "treatment", "PAID_SEPARATELY");
    validation.parse(json(7, 5, Map.of("fees", List.of(fee))));
    assertEquals("fees[1].code", rejected(Map.of("fees", List.of(fee, fee))));
    assertEquals(
        "fees[0].treatment", rejected(Map.of("fees", List.of(Map.of("code", "LIFE_INSURANCE")))));
  }
}
