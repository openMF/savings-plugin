/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewFixtures.json;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CreditAmortizationPreviewValidationTest {
  final CreditAmortizationPreviewValidation validation = new CreditAmortizationPreviewValidation();

  String rejected(Map<String, ?> changes) {
    return rejectedJson(json(changes));
  }

  String rejectedJson(String json) {
    var failure =
        assertThrows(PlatformApiDataValidationException.class, () -> validation.parse(json));
    return failure.getErrors().getFirst().getParameterName();
  }

  static Map<String, Object> changes(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  @Test
  void referenceRequestParsesWithPolicyDefaultsLeftOpen() {
    var r =
        validation.parse(
            json(
                Map.of(
                    "annualInterestRate",
                    24,
                    "numberOfRepayments",
                    48,
                    "expectedDisbursementDate",
                    "2026-12-09",
                    "firstRepaymentDate",
                    "2027-01-09")));
    assertEquals(AmortizationType.PF, r.amortizationType());
    assertEquals(7L, r.financing().loanProductId());
    assertEquals(0, new BigDecimal("24").compareTo(r.annualInterestRate()));
    assertEquals(48, r.numberOfRepayments());
    assertEquals(LocalDate.of(2027, 1, 9), r.firstRepaymentDate());
    assertNull(r.principalGracePeriods());
    assertNull(r.deferredInterestTreatment());
  }

  @Test
  void financingInputsAreRequiredAndValidatedWithTheirNestedNames() {
    assertEquals("financing", rejectedJson("{\"amortizationType\":\"PF\"}"));
    assertEquals(
        "financing.quotationAmount",
        rejectedJson(
            json(
                CreditFinancingPreviewFixtures.json(7, 5, Map.of("quotationAmount", -1)),
                Map.of())));
    assertEquals(
        "financing.quotationAmount",
        rejectedJson(
            json(
                CreditFinancingPreviewFixtures.json(7, 5, Map.of("quotationAmount", 0)),
                Map.of())));
    assertEquals(
        "financing.downPaymentPercentage",
        rejectedJson(
            json(
                CreditFinancingPreviewFixtures.json(7, 5, Map.of("downPaymentPercentage", 100)),
                Map.of())));
    assertEquals(
        "financing.verifiedTcgBalance",
        rejectedJson(
            json(
                CreditFinancingPreviewFixtures.json(7, 5, Map.of("verifiedTcgBalance", 5)),
                Map.of())));
  }

  @Test
  void exactlyOneSupportedAmortizationTypeIsRequired() {
    assertEquals("amortizationType", rejected(Map.of("-amortizationType", "")));
    assertEquals("amortizationType", rejected(Map.of("amortizationType", "PX")));
    assertEquals("amortizationType", rejected(Map.of("amortizationType", "PF,PD")));
    assertEquals(
        "amortizationType", rejected(Map.of("amortizationType", java.util.List.of("PF", "PD"))));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "schedule",
        "periods",
        "totals",
        "fixedInstallment",
        "interestVatRate",
        "financedPrincipal"
      })
  void clientSuppliedResultsAreRejected(String field) {
    assertEquals(field, rejected(Map.of(field, 1)));
  }

  @Test
  void invalidRatesTermsAndDatesAreRejected() {
    assertEquals("annualInterestRate", rejected(Map.of("annualInterestRate", -1)));
    assertEquals("annualInterestRate", rejected(Map.of("annualInterestRate", "20")));
    assertEquals("numberOfRepayments", rejected(Map.of("numberOfRepayments", 0)));
    assertEquals("numberOfRepayments", rejected(Map.of("numberOfRepayments", 12.5)));
    assertEquals("repaymentEvery", rejected(Map.of("repaymentEvery", 0)));
    assertEquals("repaymentFrequency", rejected(Map.of("repaymentFrequency", "FORTNIGHTS")));
    assertEquals("principalGracePeriods", rejected(Map.of("principalGracePeriods", -1)));
    assertEquals("graceMode", rejected(Map.of("graceMode", "PARTIAL")));
    assertEquals(
        "deferredInterestTreatment", rejected(Map.of("deferredInterestTreatment", "FORGIVE")));
    assertEquals("expectedDisbursementDate", rejected(Map.of("expectedDisbursementDate", "9/12")));
    assertEquals(
        "firstRepaymentDate",
        rejected(
            changes("expectedDisbursementDate", "2026-12-09", "firstRepaymentDate", "2026-12-09")));
  }

  @Test
  void financingHashMustBeAHexDigest() {
    assertEquals("financingPreviewHash", rejected(Map.of("financingPreviewHash", "abc")));
    assertEquals("financingPreviewHash", rejected(Map.of("financingPreviewHash", "A".repeat(64))));
    var hash = "0123456789abcdef".repeat(4);
    assertEquals(
        hash, validation.parse(json(Map.of("financingPreviewHash", hash))).financingPreviewHash());
  }

  @Test
  void malformedOrOversizedBodiesAreRejected() {
    assertEquals("request", rejectedJson("{"));
    assertEquals("request", rejectedJson("[]"));
    assertEquals("request", rejectedJson(" "));
    assertEquals("request", rejectedJson("{\"x\":\"" + "a".repeat(25000) + "\"}"));
  }
}
