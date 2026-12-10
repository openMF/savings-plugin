/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancialAnalysisData.RateStatus.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.DatedCashFlow;
import org.junit.jupiter.api.Test;

class CreditDatedReturnCalculatorTest {
  private static final LocalDate START = LocalDate.of(2024, 2, 29);

  @Test
  void annualizesIrregularDatesAndCombinesSameDayFlows() {
    // Discount factors at 365 and 730 days are 1/1.20 and 1/(1.20^2).
    // A same-day receipt at 141 days offsets the corresponding payment.
    var result =
        CreditDatedReturnCalculator.calculate(
            List.of(
                flow(730, "864"),
                flow(0, "-1000"),
                flow(141, "20"),
                flow(365, "480"),
                flow(141, "-20")));
    assertEquals(CALCULATED, result.status());
    assertEquals(new BigDecimal("20.00000000"), result.annualPercentage());
    assertEquals(365, result.annualizationDays());
    assertTrue(result.relativeResidual().compareTo(result.relativeResidualTolerance()) <= 0);
  }

  @Test
  void discountsIrregularPaymentsUsingTheirActualDates() {
    var result =
        CreditDatedReturnCalculator.calculate(
            List.of(flow(0, "-1000"), flow(182, "600"), flow(365, "600")));
    assertEquals(CALCULATED, result.status());
    assertEquals(new BigDecimal("27.87085013"), result.annualPercentage());
  }

  @Test
  void leapYearAffectsTheActualNumberOfDays() {
    var result =
        CreditDatedReturnCalculator.calculate(List.of(flow(0, "-1000"), flow(366, "1200")));
    assertEquals(CALCULATED, result.status());
    assertEquals(new BigDecimal("19.94023733"), result.annualPercentage());
  }

  @Test
  void handlesNegativeAndZeroAnnualizedReturn() {
    assertEquals(
        new BigDecimal("-10.00000000"),
        CreditDatedReturnCalculator.calculate(List.of(flow(0, "-1000"), flow(365, "900")))
            .annualPercentage());
    var zero = CreditDatedReturnCalculator.calculate(List.of(flow(0, "-1000"), flow(31, "1000")));
    assertEquals(CALCULATED, zero.status());
    assertEquals(new BigDecimal("0.00000000"), zero.annualPercentage());
    assertEquals(0, zero.iterations());
  }

  @Test
  void retainsCentPrecisionOnLargeFlows() {
    var result =
        CreditDatedReturnCalculator.calculate(
            List.of(flow(0, "-500000000.12"), flow(365, "500000000.17")));
    assertEquals(CALCULATED, result.status());
    assertEquals(new BigDecimal("0.00000001"), result.annualPercentage());
  }

  @Test
  void rejectsSameSignAndSingleDateFlows() {
    assertEquals(
        INVALID_CASH_FLOW,
        CreditDatedReturnCalculator.calculate(List.of(flow(0, "-100"), flow(30, "-110"))).status());
    assertEquals(
        INVALID_CASH_FLOW,
        CreditDatedReturnCalculator.calculate(List.of(flow(0, "-100"), flow(0, "110"))).status());
    assertEquals(INVALID_CASH_FLOW, CreditDatedReturnCalculator.calculate(List.of()).status());
  }

  @Test
  void doesNotChooseBetweenTwoFinancialRoots() {
    // -100 + 230/(1+r) - 132/(1+r)^2 is zero at both 10% and 20%.
    var result =
        CreditDatedReturnCalculator.calculate(
            List.of(flow(0, "-100"), flow(365, "230"), flow(730, "-132")));
    assertEquals(AMBIGUOUS_CASH_FLOW, result.status());
    assertNull(result.annualPercentage());
  }

  @Test
  void doesNotEmitANumberOutsideAchievablePrecision() {
    var result = CreditDatedReturnCalculator.calculate(List.of(flow(0, "-100"), flow(1, "1")));
    assertEquals(NON_CONVERGENT, result.status());
    assertNull(result.annualPercentage());
  }

  private static DatedCashFlow flow(int days, String value) {
    return new DatedCashFlow(START.plusDays(days), List.of(), new BigDecimal(value));
  }
}
