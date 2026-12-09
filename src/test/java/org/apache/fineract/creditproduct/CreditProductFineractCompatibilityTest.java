/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;

import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.InterestMethod;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;
import org.apache.fineract.portfolio.charge.domain.ChargeAppliesTo;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.common.domain.DaysInMonthType;
import org.apache.fineract.portfolio.common.domain.DaysInYearType;
import org.apache.fineract.portfolio.common.domain.PeriodFrequencyType;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleType;
import org.apache.fineract.portfolio.loanproduct.domain.AmortizationMethod;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.junit.jupiter.api.Test;

/** The stored native enum values the policy compares with, verified against the pinned binary. */
class CreditProductFineractCompatibilityTest {
  @Test
  void pfAndPdMapToNativeAmortizationMethods() {
    assertEquals(
        AmortizationMethod.EQUAL_INSTALLMENTS.getValue(),
        AmortizationType.PF.nativeAmortizationMethod());
    assertEquals(
        AmortizationMethod.EQUAL_PRINCIPAL.getValue(),
        AmortizationType.PD.nativeAmortizationMethod());
  }

  @Test
  void interestMethodsAndDayCountsMatchNativeValues() {
    assertEquals(
        org.apache.fineract.portfolio.loanproduct.domain.InterestMethod.DECLINING_BALANCE
            .getValue(),
        InterestMethod.DECLINING_BALANCE.nativeValue());
    assertEquals(
        org.apache.fineract.portfolio.loanproduct.domain.InterestMethod.FLAT.getValue(),
        InterestMethod.FLAT.nativeValue());
    assertEquals(
        DaysInMonthType.DAYS_30.getValue(), DayCountConvention.THIRTY_360.nativeDaysInMonth());
    assertEquals(
        DaysInYearType.DAYS_360.getValue(), DayCountConvention.THIRTY_360.nativeDaysInYear());
    assertEquals(
        DaysInMonthType.ACTUAL.getValue(), DayCountConvention.ACTUAL_360.nativeDaysInMonth());
    assertEquals(
        DaysInYearType.DAYS_365.getValue(), DayCountConvention.ACTUAL_365.nativeDaysInYear());
    assertEquals(
        DaysInYearType.ACTUAL.getValue(), DayCountConvention.ACTUAL_ACTUAL.nativeDaysInYear());
  }

  @Test
  void repaymentFrequenciesAndRatePeriodsMatchNativeValues() {
    for (var frequency : RepaymentFrequency.values())
      assertEquals(
          PeriodFrequencyType.valueOf(frequency.name()).getValue(), frequency.nativeValue());
    assertEquals(PeriodFrequencyType.MONTHS.getValue(), CreditProductPolicyAssessment.MONTHS);
    assertEquals(PeriodFrequencyType.YEARS.getValue(), CreditProductPolicyAssessment.YEARS);
  }

  @Test
  void chargeAndProductReferencesMatchNativeValues() {
    assertEquals(
        ChargeTimeType.DISBURSEMENT.getValue(),
        CreditProductPolicyAssessment.CHARGE_TIME_DISBURSEMENT);
    assertEquals(
        java.util.List.of(
            ChargeCalculationType.FLAT.getValue(),
            ChargeCalculationType.PERCENT_OF_AMOUNT.getValue(),
            ChargeCalculationType.PERCENT_OF_DISBURSEMENT_AMOUNT.getValue()),
        CreditProductPolicyAssessment.ORIGINATION_CALCULATIONS);
    assertEquals(1, ChargeAppliesTo.LOAN.getValue());
    assertEquals(100, DepositAccountType.SAVINGS_DEPOSIT.getValue());
    assertEquals("CUMULATIVE", LoanScheduleType.CUMULATIVE.name());
  }
}
