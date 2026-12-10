/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.*;
import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeAssessment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class CreditFeeScheduleTest {
  private static final LocalDate DISBURSEMENT = LocalDate.of(2024, 2, 29);
  private static final Terms TERMS =
      new Terms(
          AmortizationType.PD,
          DayCountConvention.THIRTY_360,
          new BigDecimal("20"),
          30,
          1,
          RepaymentFrequency.MONTHS,
          GraceMode.NONE,
          0,
          DeferredInterestTreatment.NOT_APPLICABLE,
          DISBURSEMENT,
          DISBURSEMENT.plusMonths(1),
          DISBURSEMENT.plusMonths(30));
  private static final VatPolicy VAT = new VatPolicy(31L, false, true);

  @ParameterizedTest
  @EnumSource(FeeCategory.class)
  void everyCategoryKeepsItsNativeReferenceAndAmount(FeeCategory category) {
    var recurrence =
        category == FeeCategory.GPS_SUBSEQUENT_YEARS
            ? FeeRecurrence.ANNUAL
            : FeeRecurrence.ONE_TIME;
    var fee =
        fee(
            category,
            recurrence,
            recurrence == FeeRecurrence.ANNUAL
                ? FeeTreatment.FINANCED
                : FeeTreatment.PAID_SEPARATELY,
            recurrence == FeeRecurrence.ANNUAL
                ? AnnualFeeFinancing.FINANCE_FIRST_YEAR_ONLY
                : AnnualFeeFinancing.NOT_APPLICABLE,
            null);
    var preview = price(fee, charge(1, "100", null, null, null), date -> null);
    assertFalse(preview.feeAssessments().isEmpty());
    for (var line : preview.feeAssessments()) {
      assertEquals(category, line.category());
      assertEquals(fee.chargeId().longValue(), line.chargeId());
      assertEquals(money("100.00"), line.total());
    }
    assertEquals(money("900000.00"), preview.amounts().totalFinancedPrincipal());
  }

  @ParameterizedTest
  @CsvSource({
    "FINANCE_FULL_TERM,FINANCED,FINANCED_UPFRONT,300.00,0.00,0.00",
    "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT,DEDUCTED_FROM_DISBURSEMENT,REPAYMENT_INSTALLMENT,0.00,100.00,0.00",
    "FINANCE_FIRST_YEAR_ONLY,FINANCED,PAID_SEPARATELY,100.00,0.00,0.00",
    "EXCLUDE_FUTURE_YEARS,PAID_SEPARATELY,EXCLUDED,0.00,0.00,100.00"
  })
  void assessesEachAnnualCoverageOnce(
      AnnualFeeFinancing rule,
      FeeTreatment initial,
      CreditFinancingPreviewData.FeeCollection future,
      String financed,
      String deducted,
      String separate) {
    var fee =
        fee(FeeCategory.TRUST_ANNUAL_ADMINISTRATION, FeeRecurrence.ANNUAL, initial, rule, null);
    var preview = price(fee, charge(1, "100", null, null, null), date -> null);
    var lines = preview.feeAssessments();
    assertEquals(List.of(1, 2, 3), lines.stream().map(FeeAssessment::coverageYear).toList());
    assertEquals(DISBURSEMENT.plusYears(1), lines.get(1).coverageFrom());
    assertEquals(future, lines.get(1).collection());
    var due =
        switch (future) {
          case FINANCED_UPFRONT -> DISBURSEMENT;
          case EXCLUDED -> null;
          default -> LocalDate.of(2025, 2, 28);
        };
    assertEquals(due, lines.get(1).collectionDate());
    assertEquals(money(future == EXCLUDED ? "0.00" : "100.00"), lines.get(1).total());
    assertEquals(money(financed), preview.amounts().financedCharges());
    assertEquals(money(deducted), preview.amounts().customerPaidDeductions());
    assertEquals(money(separate), preview.amounts().separatelyPaidCosts());
    assertEquals(
        money("900000.00").subtract(money(deducted)), preview.amounts().netCustomerProceeds());
  }

  @ParameterizedTest
  @CsvSource({
    "FINANCED,110.20,0.00,0.00",
    "DEDUCTED_FROM_DISBURSEMENT,0.00,110.20,0.00",
    "PAID_SEPARATELY,0.00,0.00,110.20"
  })
  void pricesCappedTaxExclusivePercentageByTreatment(
      FeeTreatment treatment, String financed, String deducted, String separate) {
    var fee =
        fee(
            FeeCategory.ORIGINATION_COMMISSION,
            FeeRecurrence.ONE_TIME,
            treatment,
            AnnualFeeFinancing.NOT_APPLICABLE,
            VatAmountMode.TAX_EXCLUSIVE);
    var preview =
        price(
            fee,
            charge(2, "5.75", null, money("95"), 31L),
            date -> new NativeTaxGroup(31, "IVA", money("16"), 1));
    var line = preview.feeAssessments().getFirst();
    assertEquals(money("95.00"), line.feeAmount());
    assertEquals(money("15.20"), line.feeVat());
    assertEquals(money(financed), preview.amounts().financedCharges());
    assertEquals(money(deducted), preview.amounts().customerPaidDeductions());
    assertEquals(money(separate), preview.amounts().separatelyPaidCosts());
  }

  @Test
  void backsTaxOutOfInclusiveAmountsAtTheCollectionDate() {
    var fee =
        fee(
            FeeCategory.PROPERTY_INSURANCE,
            FeeRecurrence.ANNUAL,
            FeeTreatment.FINANCED,
            AnnualFeeFinancing.FINANCE_FIRST_YEAR_ONLY,
            VatAmountMode.TAX_INCLUSIVE);
    var preview =
        price(
            fee,
            charge(1, "116.005", null, null, 31L),
            date ->
                new NativeTaxGroup(31, "IVA", money(date.equals(DISBURSEMENT) ? "16" : "8"), 1));
    assertEquals(money("116.00"), preview.amounts().financedCharges());
    assertEquals(money("16.00"), preview.feeAssessments().getFirst().feeVat());
    assertEquals(money("8.59"), preview.feeAssessments().get(1).feeVat());
    assertEquals(money("107.41"), preview.feeAssessments().get(1).feeAmount());
  }

  @Test
  void missingEffectiveRateBlocksEvenSeparatelyPaidFees() {
    var fee =
        fee(
            FeeCategory.LIFE_INSURANCE,
            FeeRecurrence.ONE_TIME,
            FeeTreatment.PAID_SEPARATELY,
            AnnualFeeFinancing.NOT_APPLICABLE,
            VatAmountMode.TAX_EXCLUSIVE);
    var preview = price(fee, charge(1, "100", null, null, 31L), date -> null);
    assertFalse(preview.complete());
    assertNull(preview.feeAssessments().getFirst().total());
    assertNull(preview.amounts().separatelyPaidCosts());
    assertTrue(
        preview.blockers().stream().anyMatch(b -> b.code().startsWith("FEE_VAT_RATE_UNAVAILABLE")));
  }

  @Test
  void coversAnAnniversaryDuringZeroPaymentGraceAndCollectsAtTheFirstPayableInstallment() {
    var fee =
        fee(
            FeeCategory.PROPERTY_INSURANCE,
            FeeRecurrence.ANNUAL,
            FeeTreatment.DEDUCTED_FROM_DISBURSEMENT,
            AnnualFeeFinancing.CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT,
            null);
    var terms =
        new Terms(
            AmortizationType.PF,
            TERMS.dayCountConvention(),
            TERMS.annualInterestRate(),
            30,
            1,
            TERMS.repaymentFrequency(),
            GraceMode.ZERO_PAYMENT,
            12,
            DeferredInterestTreatment.DISTRIBUTE_EVENLY,
            DISBURSEMENT,
            TERMS.firstRepaymentDate(),
            TERMS.maturityDate());
    var preview = price(fee, charge(1, "100", null, null, null), date -> null, terms);
    var secondYear = preview.feeAssessments().get(1);
    assertEquals(LocalDate.of(2025, 2, 28), secondYear.coverageFrom());
    assertEquals(LocalDate.of(2025, 3, 29), secondYear.collectionDate());
  }

  @Test
  void doesNotPrepayAnAnniversaryThatStartsAtMaturity() {
    var fee =
        fee(
            FeeCategory.TRUST_ANNUAL_ADMINISTRATION,
            FeeRecurrence.ANNUAL,
            FeeTreatment.FINANCED,
            AnnualFeeFinancing.FINANCE_FULL_TERM,
            null);
    var maturity = LocalDate.of(2025, 2, 28);
    // In this case maturity is exactly the first coverage anniversary.
    var terms =
        new Terms(
            TERMS.amortizationType(),
            TERMS.dayCountConvention(),
            TERMS.annualInterestRate(),
            12,
            1,
            TERMS.repaymentFrequency(),
            TERMS.graceMode(),
            0,
            TERMS.deferredInterestTreatment(),
            DISBURSEMENT,
            DISBURSEMENT.plusMonths(1),
            maturity);
    assertEquals(
        1,
        CreditFeeSchedule.occurrences(fee, FeeTreatment.FINANCED, DISBURSEMENT, terms, List.of())
            .size());
  }

  private static CreditFinancingPreviewData.Preview price(
      FeePolicy fee, NativeCharge charge, Function<LocalDate, NativeTaxGroup> tax) {
    return price(fee, charge, tax, TERMS);
  }

  private static CreditFinancingPreviewData.Preview price(
      FeePolicy fee, NativeCharge charge, Function<LocalDate, NativeTaxGroup> tax, Terms terms) {
    var base = CreditProductPolicyFixtures.policy();
    var policy = CreditAmortizationScheduleCalculatorTest.withVatAndFees(base, VAT, List.of(fee));
    var baseContext =
        CreditProductPolicyFixtures.context(CreditProductPolicyFixtures.nativeProduct());
    var context =
        new NativeContext(
            baseContext.product(),
            List.of(charge),
            new NativeTaxGroup(31, "IVA", money("16"), 1),
            baseContext.renewalLoanProducts(),
            baseContext.collateralSavingsProducts());
    return CreditFinancingPreviewCalculator.calculate(
        new CreditFinancingPreviewCalculator.Inputs(
            CreditFinancingPreviewFixtures.request(Map.of()),
            CreditFinancingPreviewFixtures.version(policy, context, 1),
            context.product(),
            context.charges(),
            null,
            List.of(),
            false,
            CreditFinancingPreviewFixtures.DATE,
            RoundingMode.HALF_EVEN,
            terms,
            tax));
  }

  private static FeePolicy fee(
      FeeCategory category,
      FeeRecurrence recurrence,
      FeeTreatment treatment,
      AnnualFeeFinancing annual,
      VatAmountMode vat) {
    return new FeePolicy(
        category.name(),
        category,
        21L,
        recurrence,
        treatment,
        List.of(FeeTreatment.values()),
        annual,
        vat != null,
        vat);
  }

  private static NativeCharge charge(
      int calculation, String amount, BigDecimal min, BigDecimal max, Long taxGroupId) {
    return new NativeCharge(
        21, "Fee", "MXN", money(amount), 1, 1, calculation, 0, false, true, min, max, taxGroupId);
  }

  private static BigDecimal money(String value) {
    return new BigDecimal(value);
  }
}
