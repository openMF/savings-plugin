/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculatorTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Component;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.InstallmentBasis;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Period;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculator.Inputs;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

/**
 * PD (decreasing payments). Expected amounts come from an independent decimal recomputation of the
 * documented formulas; the specification's PD reference figures are checked where they are
 * consistent.
 */
class CreditAmortizationDecreasingPaymentsTest {
  static Terms pd(
      GraceMode mode,
      int grace,
      int repayments,
      String rate,
      DayCountConvention convention,
      LocalDate disbursement,
      LocalDate first) {
    return new Terms(
        AmortizationType.PD,
        convention,
        new BigDecimal(rate),
        repayments,
        1,
        RepaymentFrequency.MONTHS,
        mode,
        grace,
        DeferredInterestTreatment.NOT_APPLICABLE,
        disbursement,
        first,
        CreditAmortizationTerms.dueDate(first, 1, repayments));
  }

  /** The reference PD shape: 60 monthly payments at 20% with 12 interest-only grace periods. */
  static Terms pdReference() {
    return pd(
        GraceMode.INTEREST_ONLY, 12, 60, "20", DayCountConvention.THIRTY_360, DISBURSEMENT, FIRST);
  }

  static Schedule pdSchedule(Terms terms, String principal, Component vat) {
    return CreditAmortizationScheduleCalculator.calculate(
        new Inputs(terms, money(principal), 2, RoundingMode.HALF_EVEN, vat, NO_CHARGES));
  }

  /** PD never defers, capitalizes or waives interest, and has no level installment. */
  static void noPfBehaviour(Schedule s) {
    reconciles(s);
    assertNull(s.levelInstallment());
    assertNull(s.fixedInstallment());
    for (var p : s.periods()) {
      assertEquals(0, p.deferredInterest().signum());
      assertEquals(0, p.deferredInterestBalance().signum());
      assertEquals(0, p.capitalizedInterest().signum());
      assertEquals(0, p.waivedInterest().signum());
      assertEquals(p.interestAccrued(), p.interest());
    }
    assertEquals(0, s.totals().deferredInterest().signum());
    assertEquals(s.totals().interestAccrued(), s.totals().interest());
  }

  @Test
  void interestOnlyGracePaysInterestAndVatOnTheSpecificationPrincipal() {
    var s = pdSchedule(pdReference(), "950000.00", VAT_16);
    noPfBehaviour(s);
    for (int k = 0; k < 12; k++) {
      var p = s.periods().get(k);
      assertTrue(p.grace());
      assertEquals(0, p.principal().signum());
      assertEquals(money("15833.33"), p.interest());
      assertEquals(money("2533.33"), p.interestVat());
      // The specification's 18,366.67 rounds VAT on the combined amount; the schedule shows each
      // component rounded once, and they add to 18,366.66.
      assertEquals(money("18366.66"), p.totalPayment());
      assertEquals(money("950000.00"), p.closingPrincipal());
    }
    assertEquals(money("19791.67"), s.principalInstallment());
  }

  @Test
  void theSpecificationPortionIsTheEqualShareOf951170() {
    var s = pdSchedule(pdReference(), "951170.00", VAT_16);
    noPfBehaviour(s);
    assertEquals(money("19816.04"), s.principalInstallment());
    assertEquals(money("19816.12"), s.periods().getLast().principal());
    assertEquals(money("0.08"), s.finalInstallmentCorrection());
  }

  @Test
  void referencePolicyAmortizesTheActualFinancedPrincipalInEqualPortions() {
    var s = pdSchedule(pdReference(), "951750.00", VAT_16);
    noPfBehaviour(s);
    assertEquals(InstallmentBasis.PRINCIPAL_INTEREST_AND_VAT, s.installmentBasis());
    assertEquals(money("951750.00"), s.amortizedPrincipal());
    assertEquals(money("19828.12"), s.principalInstallment());
    var grace = s.periods().getFirst();
    assertEquals(money("15862.50"), grace.interest());
    assertEquals(money("2538.00"), grace.interestVat());
    assertEquals(money("18400.50"), grace.totalPayment());
    var p13 = s.periods().get(12);
    assertFalse(p13.grace());
    assertEquals(money("19828.12"), p13.principal());
    assertEquals(money("15862.50"), p13.interest());
    assertEquals(money("2538.00"), p13.interestVat());
    assertEquals(money("38228.62"), p13.totalPayment());
    assertEquals(money("15532.03"), s.periods().get(13).interest());
    for (int k = 12; k < 59; k++)
      assertEquals(money("19828.12"), s.periods().get(k).principal(), "period " + (k + 1));
    assertEquals(money("19828.36"), s.periods().getLast().principal());
    assertEquals(money("0.24"), s.finalInstallmentCorrection());
    assertEquals(money("578981.34"), s.totals().interest());
    assertEquals(money("92637.04"), s.totals().interestVat());
    assertEquals(money("1623368.38"), s.totals().payments());
  }

  @Test
  void interestAndInstallmentsDecreaseAfterGrace() {
    var s = pdSchedule(pdReference(), "951750.00", VAT_16);
    var amortizing = s.periods().subList(12, 60);
    for (int i = 1; i < amortizing.size(); i++) {
      var previous = amortizing.get(i - 1);
      var current = amortizing.get(i);
      assertTrue(
          current.interest().compareTo(previous.interest()) < 0, "period " + current.period());
      assertTrue(current.interestVat().compareTo(previous.interestVat()) <= 0);
      if (i < amortizing.size() - 1)
        assertTrue(
            current.totalPayment().compareTo(previous.totalPayment()) < 0,
            "period " + current.period());
    }
  }

  @Test
  void withoutGraceOrVatTheScheduleIsTheTextbookEqualPrincipalLoan() {
    var s =
        pdSchedule(
            pd(GraceMode.NONE, 0, 12, "12", DayCountConvention.THIRTY_360, DISBURSEMENT, FIRST),
            "120000.00",
            NO_VAT);
    noPfBehaviour(s);
    assertEquals(InstallmentBasis.PRINCIPAL_AND_INTEREST, s.installmentBasis());
    assertEquals(money("10000.00"), s.principalInstallment());
    assertEquals(
        List.of(money("1200.00"), money("1100.00"), money("1000.00")),
        s.periods().subList(0, 3).stream().map(Period::interest).toList());
    assertEquals(money("10100.00"), s.periods().getLast().totalPayment());
    assertEquals(money("7800.00"), s.totals().interest());
    assertEquals(0, s.totals().interestVat().signum());
    assertEquals(0, s.finalInstallmentCorrection().signum());
  }

  @Test
  void theLastPortionTakesTheRoundingRemainder() {
    var s =
        pdSchedule(
            pd(GraceMode.NONE, 0, 3, "12", DayCountConvention.THIRTY_360, DISBURSEMENT, FIRST),
            "1000.00",
            NO_VAT);
    noPfBehaviour(s);
    assertEquals(
        List.of(money("333.33"), money("333.33"), money("333.34")),
        s.periods().stream().map(Period::principal).toList());
    assertEquals(
        List.of(money("10.00"), money("6.67"), money("3.33")),
        s.periods().stream().map(Period::interest).toList());
    assertEquals(money("0.01"), s.finalInstallmentCorrection());

    var halfUp =
        CreditAmortizationScheduleCalculator.calculate(
            new Inputs(
                pdReference(), money("951750.00"), 2, RoundingMode.HALF_UP, VAT_16, NO_CHARGES));
    noPfBehaviour(halfUp);
    assertEquals(money("19828.13"), halfUp.principalInstallment());
    assertEquals(money("19827.89"), halfUp.periods().getLast().principal());
  }

  @Test
  void brokenFirstPeriodsAccrueForTheirActualLength() {
    var disbursement = LocalDate.of(2026, 12, 9);
    var s =
        pdSchedule(
            pd(
                GraceMode.INTEREST_ONLY,
                2,
                24,
                "20",
                DayCountConvention.ACTUAL_365,
                disbursement,
                LocalDate.of(2027, 1, 20)),
            "100000.00",
            VAT_16);
    noPfBehaviour(s);
    var p1 = s.periods().getFirst();
    assertEquals(42, p1.days());
    assertEquals(money("2301.37"), p1.interest());
    assertEquals(money("368.22"), p1.interestVat());
    assertEquals(31, s.periods().get(1).days());
  }

  @Test
  void unavailableVatOmitsTotalsButKeepsThePrincipalSchedule() {
    var unavailable =
        new Component(ComponentStatus.UNAVAILABLE, null, "NATIVE_TAX_GROUP:31", "No component.");
    var s = pdSchedule(pdReference(), "951750.00", unavailable);
    assertEquals(InstallmentBasis.PRINCIPAL_AND_INTEREST, s.installmentBasis());
    assertNull(s.totals().interestVat());
    assertNull(s.totals().payments());
    assertTrue(s.periods().stream().allMatch(p -> p.totalPayment() == null));
    assertEquals(money("19828.12"), s.principalInstallment());
    assertEquals(money("951750.00"), s.totals().principal());
  }

  @Test
  void deferredGraceIsRefusedRatherThanBorrowedFromPf() {
    var terms =
        pd(
            GraceMode.ZERO_PAYMENT,
            12,
            60,
            "20",
            DayCountConvention.THIRTY_360,
            DISBURSEMENT,
            FIRST);
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class, () -> pdSchedule(terms, "951750.00", VAT_16));
    assertEquals("graceMode", failure.getErrors().getFirst().getParameterName());
  }

  @Test
  void pfAndPdScheduleTheSamePrincipalDifferently() {
    var pf = schedule(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951750.00", VAT_16);
    var pd = pdSchedule(pdReference(), "951750.00", VAT_16);
    assertEquals(pf.totals().principal(), pd.totals().principal());
    assertNotNull(pf.levelInstallment());
    assertNull(pf.principalInstallment());
    assertNull(pd.levelInstallment());
    assertNotNull(pd.principalInstallment());
    assertEquals(AmortizationType.PF, pf.terms().amortizationType());
    assertEquals(AmortizationType.PD, pd.terms().amortizationType());
  }

  @Test
  void equalInputsGiveEqualSchedules() {
    assertEquals(
        pdSchedule(pdReference(), "951750.00", VAT_16),
        pdSchedule(pdReference(), "951750.00", VAT_16));
  }
}
