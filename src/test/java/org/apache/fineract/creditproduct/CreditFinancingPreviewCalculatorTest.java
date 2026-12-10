/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeCharge;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class CreditFinancingPreviewCalculatorTest {
  static BigDecimal money(String value) {
    return new BigDecimal(value);
  }

  static Preview preview(Map<String, ?> changes) {
    return CreditFinancingPreviewCalculator.calculate(inputs(request(changes)));
  }

  static Map<String, Object> changes(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  static String rejected(CreditFinancingPreviewCalculator.Inputs inputs) {
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> CreditFinancingPreviewCalculator.calculate(inputs));
    assertEquals(CreditFinancingPreviewValidation.INVALID, failure.getGlobalisationMessageCode());
    return failure.getErrors().getFirst().getParameterName();
  }

  static String rejected(Map<String, ?> changes) {
    return rejected(inputs(request(changes)));
  }

  static List<String> codes(Preview p, BlockerType type) {
    return p.blockers().stream().filter(b -> b.type() == type).map(Blocker::code).toList();
  }

  static Blocker blocker(Preview p, String code) {
    return p.blockers().stream().filter(b -> b.code().equals(code)).findFirst().orElseThrow();
  }

  /** The reconciliation steps must reproduce every "=" total exactly. */
  static void assertReconciles(Preview p) {
    BigDecimal running = null;
    for (var line : p.reconciliation()) {
      running =
          switch (line.operation()) {
            case "=" -> {
              if (running != null && !line.step().equals("QUOTATION"))
                assertEquals(running, line.amount(), line.step());
              yield line.amount();
            }
            case "+" -> running.add(line.amount());
            case "-" -> running.subtract(line.amount());
            default -> throw new AssertionError(line.operation());
          };
      assertEquals(running, line.result(), line.step());
    }
  }

  @Test
  void simulatorReferenceCaseIsItemizedWithoutInventedAdjustments() {
    var p = preview(Map.of("referenceAmountToDisburse", 950000));
    var a = p.amounts();
    assertEquals(money("1000000.00"), a.quotationAmount());
    assertEquals(money("100000.00"), a.downPaymentAmount());
    assertEquals(money("10.000000"), a.downPaymentPercentage());
    assertEquals(money("0.00"), a.renewalSettlementAmount());
    assertEquals(money("0.00"), a.approvedAdjustmentsNet());
    assertEquals(money("900000.00"), a.baseAmountToFinance());
    // Origination commission 5.75% is financed: calculated on the amount to finance.
    assertEquals(money("51750.00"), a.financedCharges());
    assertEquals(money("951750.00"), a.totalFinancedPrincipal());
    assertEquals(money("951750.00"), a.grossDisbursement());
    // Life insurance 21,500 is deducted from the disbursement.
    assertEquals(money("21500.00"), a.customerPaidDeductions());
    assertEquals(money("878500.00"), a.netCustomerProceeds());
    assertEquals(money("0.00"), a.separatelyPaidCosts());
    assertEquals(DownPaymentSource.PERCENTAGE, p.downPaymentSource());
    assertTrue(p.complete());
    assertFalse(p.readyForOrigination());
    assertReconciles(p);

    var commission = p.charges().getFirst();
    assertEquals(FeeTreatment.FINANCED, commission.treatment());
    assertEquals(CalculationBase.BASE_AMOUNT_TO_FINANCE, commission.calculationBase());
    assertEquals(money("900000.00"), commission.baseAmount());
    assertEquals(money("5.75"), commission.rate());
    var insurance = p.charges().get(1);
    assertEquals(CalculationBase.NOT_APPLICABLE, insurance.calculationBase());
    assertEquals(money("21500.00"), insurance.amount());

    // The simulator's 950,000 "amount to disburse" is not forced: the gap is reported.
    var gap = blocker(p, "REFERENCE_AMOUNT_UNRECONCILED");
    assertEquals(BlockerType.RECONCILIATION, gap.type());
    assertEquals(money("-1750.00"), gap.amount());
    assertTrue(
        codes(p, BlockerType.EXECUTION)
            .containsAll(
                List.of(
                    "FINANCED_FEE_CAPITALIZATION_NOT_NATIVE:ORIGINATION_COMMISSION",
                    "PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED")));
  }

  @Test
  void financedPrincipalGrossDisbursementAndNetProceedsStayDistinct() {
    var deducted =
        preview(
            Map.of(
                "fees",
                List.of(
                    Map.of(
                        "code",
                        "ORIGINATION_COMMISSION",
                        "treatment",
                        "DEDUCTED_FROM_DISBURSEMENT"))));
    var a = deducted.amounts();
    assertEquals(money("0.00"), a.financedCharges());
    assertEquals(money("900000.00"), a.totalFinancedPrincipal());
    // Customer-paid percentage charges use the native loan principal.
    assertEquals(
        CalculationBase.TOTAL_FINANCED_PRINCIPAL, deducted.charges().getFirst().calculationBase());
    assertEquals(money("73250.00"), a.customerPaidDeductions());
    assertEquals(money("826750.00"), a.netCustomerProceeds());
    assertReconciles(deducted);

    var separate =
        preview(
            Map.of(
                "fees", List.of(Map.of("code", "LIFE_INSURANCE", "treatment", "PAID_SEPARATELY"))));
    assertEquals(money("21500.00"), separate.amounts().separatelyPaidCosts());
    assertEquals(money("0.00"), separate.amounts().customerPaidDeductions());
    assertEquals(money("900000.00"), separate.amounts().netCustomerProceeds());
    assertReconciles(separate);

    assertEquals(
        "fees[0].treatment",
        rejected(
            Map.of(
                "fees",
                List.of(
                    Map.of("code", "ORIGINATION_COMMISSION", "treatment", "PAID_SEPARATELY")))));
    assertEquals(
        "fees[0].code",
        rejected(Map.of("fees", List.of(Map.of("code", "GPS", "treatment", "FINANCED")))));
  }

  @Test
  void downPaymentAcceptsPercentageAmountOrBothWhenConsistent() {
    var amount = preview(changes("-downPaymentPercentage", "", "downPaymentAmount", 150000));
    assertEquals(DownPaymentSource.AMOUNT, amount.downPaymentSource());
    assertEquals(money("15.000000"), amount.amounts().downPaymentPercentage());
    assertEquals(money("850000.00"), amount.amounts().baseAmountToFinance());
    var both = preview(Map.of("downPaymentPercentage", 20, "downPaymentAmount", 200000));
    assertEquals(DownPaymentSource.PERCENTAGE_AND_AMOUNT, both.downPaymentSource());
    assertEquals(
        "downPaymentAmount",
        rejected(Map.of("downPaymentPercentage", 20, "downPaymentAmount", 200000.01)));
    var defaulted = preview(changes("-downPaymentPercentage", ""));
    assertEquals(DownPaymentSource.POLICY_DEFAULT, defaulted.downPaymentSource());
    assertEquals(money("100000.00"), defaulted.amounts().downPaymentAmount());
  }

  @Test
  void downPaymentMustRespectPolicyBounds() {
    assertEquals("downPaymentPercentage", rejected(Map.of("downPaymentPercentage", 9.99)));
    var maximum = preview(Map.of("downPaymentPercentage", 50));
    assertEquals(money("500000.00"), maximum.amounts().baseAmountToFinance());
    assertEquals("downPaymentPercentage", rejected(Map.of("downPaymentPercentage", 50.01)));
    assertEquals(
        "downPaymentAmount",
        rejected(changes("-downPaymentPercentage", "", "downPaymentAmount", 99999.99)));
    var bounded =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(
                    0,
                    Map.of(
                        "downPayment.minimumAmount", 120000, "downPayment.maximumAmount", 300000)))
            .policy();
    var request = request(Map.of());
    assertEquals("downPaymentPercentage", rejected(inputs(request, bounded, null, List.of())));
    var fixed = request(changes("-downPaymentPercentage", "", "downPaymentAmount", 120000));
    assertEquals(
        money("120000.00"),
        CreditFinancingPreviewCalculator.calculate(inputs(fixed, bounded, null, List.of()))
            .amounts()
            .downPaymentAmount());
  }

  @Test
  void zeroDownPaymentIsAllowedOnlyWhenThePolicyDoesNotRequireOne() {
    var optional =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(
                    0,
                    changes(
                        "downPayment.required",
                        false,
                        "downPayment.minimumPercentage",
                        0,
                        "downPayment.defaultPercentage",
                        null)))
            .policy();
    var none =
        CreditFinancingPreviewCalculator.calculate(
            inputs(request(changes("-downPaymentPercentage", "")), optional, null, List.of()));
    assertEquals(DownPaymentSource.NOT_REQUIRED, none.downPaymentSource());
    assertEquals(money("0.00"), none.amounts().downPaymentAmount());
    assertEquals(money("1000000.00"), none.amounts().baseAmountToFinance());
    var zero =
        CreditFinancingPreviewCalculator.calculate(
            inputs(request(Map.of("downPaymentPercentage", 0)), optional, null, List.of()));
    assertEquals(money("0.00"), zero.amounts().downPaymentAmount());
    assertEquals("downPaymentPercentage", rejected(Map.of("downPaymentPercentage", 0)));
  }

  @Test
  void renewalSettlementComesOnlyFromNativeEvidence() {
    var evidence =
        new RenewalEvidence(91, 11, money("200000.00"), DATE, "NATIVE_PREPAYMENT_TEMPLATE");
    var renewal =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of("renewalLoanId", 91)),
                CreditProductPolicyFixtures.policy(),
                evidence,
                List.of()));
    assertEquals(money("200000.00"), renewal.amounts().renewalSettlementAmount());
    assertEquals(money("700000.00"), renewal.amounts().baseAmountToFinance());
    assertEquals(money("40250.00"), renewal.amounts().financedCharges());
    assertReconciles(renewal);
    assertEquals(
        "expectedRenewalSettlement",
        rejected(
            inputs(
                request(Map.of("renewalLoanId", 91, "expectedRenewalSettlement", 199999.99)),
                CreditProductPolicyFixtures.policy(),
                evidence,
                List.of())));
    var matching =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of("renewalLoanId", 91, "expectedRenewalSettlement", 200000)),
                CreditProductPolicyFixtures.policy(),
                evidence,
                List.of()));
    assertEquals(renewal.amounts(), matching.amounts());
    var tooLarge =
        new RenewalEvidence(91, 11, money("900000.00"), DATE, "NATIVE_PREPAYMENT_TEMPLATE");
    assertEquals(
        "baseAmountToFinance",
        rejected(
            inputs(
                request(Map.of("renewalLoanId", 91)),
                CreditProductPolicyFixtures.policy(),
                tooLarge,
                List.of())));
    var limited =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(
                    0, Map.of("renewal.maximumShareOfQuotationPercentage", 15)))
            .policy();
    assertEquals(
        "renewalLoanId",
        rejected(inputs(request(Map.of("renewalLoanId", 91)), limited, evidence, List.of())));
  }

  @Test
  void unavailableRenewalEvidenceLeavesDependentAmountsUnknown() {
    var missing = new RenewalEvidence(91, 11, null, DATE, "NATIVE_PREPAYMENT_TEMPLATE");
    var p =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of("renewalLoanId", 91)),
                CreditProductPolicyFixtures.policy(),
                missing,
                List.of()));
    assertFalse(p.complete());
    assertFalse(p.readyForOrigination());
    assertNull(p.amounts().renewalSettlementAmount());
    assertNull(p.amounts().baseAmountToFinance());
    assertNull(p.amounts().totalFinancedPrincipal());
    assertNull(p.amounts().grossDisbursement());
    assertNull(p.amounts().netCustomerProceeds());
    assertNull(p.amounts().requiredLiquidCollateral());
    assertEquals(BlockerType.EVIDENCE, blocker(p, "RENEWAL_SETTLEMENT_UNAVAILABLE").type());
    assertEquals(money("100000.00"), p.amounts().downPaymentAmount());
  }

  @Test
  void approvedAdjustmentsAreExplicitAndFlaggedUntilVerified() {
    var p =
        preview(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code",
                        "DEALER_BONUS",
                        "direction",
                        "DECREASE",
                        "amount",
                        10000,
                        "approvalReference",
                        "MEMO-1"),
                    Map.of(
                        "code",
                        "ACCESSORIES",
                        "direction",
                        "INCREASE",
                        "amount",
                        2500.5,
                        "approvalReference",
                        "MEMO-2"))));
    assertEquals(money("-7499.50"), p.amounts().approvedAdjustmentsNet());
    assertEquals(money("892500.50"), p.amounts().baseAmountToFinance());
    assertEquals(
        List.of(
            "ADJUSTMENT_APPROVAL_UNVERIFIED:DEALER_BONUS",
            "ADJUSTMENT_APPROVAL_UNVERIFIED:ACCESSORIES"),
        codes(p, BlockerType.EVIDENCE).stream().filter(c -> c.startsWith("ADJUSTMENT")).toList());
    assertFalse(p.adjustments().getFirst().approvalVerified());
    assertReconciles(p);
    assertEquals(
        "baseAmountToFinance",
        rejected(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code",
                        "X",
                        "direction",
                        "DECREASE",
                        "amount",
                        900000,
                        "approvalReference",
                        "M")))));
    assertEquals(
        "adjustments[0].amount",
        rejected(
            Map.of(
                "adjustments",
                List.of(
                    Map.of(
                        "code",
                        "X",
                        "direction",
                        "DECREASE",
                        "amount",
                        0.001,
                        "approvalReference",
                        "M")))));
  }

  @Test
  void liquidCollateralUsesOnlyVerifiedBalancesAndReportsShortfalls() {
    var none = preview(Map.of());
    assertEquals(money("95175.00"), none.amounts().requiredLiquidCollateral());
    assertEquals(money("0.00"), none.amounts().verifiedLiquidCollateral());
    assertEquals(money("95175.00"), blocker(none, "LIQUID_COLLATERAL_EVIDENCE_MISSING").amount());

    var policy = CreditProductPolicyFixtures.policy();
    var partial =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of()),
                policy,
                null,
                List.of(
                    new CollateralEvidence(
                        61, 41, money("50000.00"), "NATIVE_SAVINGS_AVAILABLE_BALANCE"))));
    assertEquals(money("50000.00"), partial.amounts().verifiedLiquidCollateral());
    assertEquals(money("45175.00"), partial.amounts().liquidCollateralShortfall());
    assertEquals(money("45175.00"), blocker(partial, "LIQUID_COLLATERAL_SHORTFALL").amount());

    var covered =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of()),
                policy,
                null,
                List.of(
                    new CollateralEvidence(
                        61, 41, money("50000.00"), "NATIVE_SAVINGS_AVAILABLE_BALANCE"),
                    new CollateralEvidence(
                        62, 41, money("45175"), "NATIVE_SAVINGS_AVAILABLE_BALANCE"))));
    assertEquals(money("0.00"), covered.amounts().liquidCollateralShortfall());
    assertFalse(covered.blockers().stream().anyMatch(b -> b.code().startsWith("LIQUID")));

    var unavailable =
        CreditFinancingPreviewCalculator.calculate(
            inputs(
                request(Map.of()),
                policy,
                null,
                List.of(new CollateralEvidence(61, 41, null, "NATIVE_SAVINGS_AVAILABLE_BALANCE"))));
    assertNull(unavailable.amounts().verifiedLiquidCollateral());
    assertNull(unavailable.amounts().liquidCollateralShortfall());
    assertEquals(
        BlockerType.EVIDENCE, blocker(unavailable, "COLLATERAL_BALANCE_UNAVAILABLE:61").type());

    var onBase =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(
                    0, Map.of("collateral.liquidCollateralBasis", "BASE_AMOUNT_TO_FINANCE")))
            .policy();
    assertEquals(
        money("90000.00"),
        CreditFinancingPreviewCalculator.calculate(
                inputs(request(Map.of()), onBase, null, List.of()))
            .amounts()
            .requiredLiquidCollateral());
  }

  @Test
  void roundingFollowsTheTenantModeOncePerLine() {
    var even = inputs(request(Map.of("quotationAmount", 333333.35)));
    var down =
        new CreditFinancingPreviewCalculator.Inputs(
            even.request(),
            even.version(),
            even.product(),
            even.charges(),
            null,
            List.of(),
            false,
            DATE,
            RoundingMode.HALF_DOWN);
    var halfEven = CreditFinancingPreviewCalculator.calculate(even);
    var halfDown = CreditFinancingPreviewCalculator.calculate(down);
    assertEquals(money("33333.34"), halfEven.amounts().downPaymentAmount());
    assertEquals(money("33333.33"), halfDown.amounts().downPaymentAmount());
    assertEquals("HALF_EVEN", halfEven.roundingMode());
    assertEquals(2, halfEven.amounts().netCustomerProceeds().scale());
    assertReconciles(halfEven);
    assertReconciles(halfDown);
    assertEquals("quotationAmount", rejected(Map.of("quotationAmount", 1000000.005)));
  }

  @Test
  void recalculationIsDeterministicAndPinnedToThePolicyVersion() {
    var first = preview(Map.of());
    var second = preview(Map.of());
    assertEquals(first, second);
    assertEquals(64, first.previewHash().length());
    assertEquals(1, first.policy().version());
    var revised =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(0, Map.of("downPayment.defaultPercentage", 20)))
            .policy();
    var request = request(changes("-downPaymentPercentage", ""));
    var before = CreditFinancingPreviewCalculator.calculate(inputs(request));
    var after =
        CreditFinancingPreviewCalculator.calculate(inputs(request, revised, null, List.of()));
    assertEquals(money("100000.00"), before.amounts().downPaymentAmount());
    assertEquals(money("200000.00"), after.amounts().downPaymentAmount());
    assertNotEquals(before.policy().policyHash(), after.policy().policyHash());
    assertNotEquals(before.previewHash(), after.previewHash());
  }

  @Test
  void nativeLimitsAndUnsupportedChargesAreReportedNotGuessed() {
    var base = inputs(request(Map.of("quotationAmount", 6000000)));
    var large = CreditFinancingPreviewCalculator.calculate(base);
    assertEquals(money("5710500.00"), blocker(large, "PRINCIPAL_OUTSIDE_NATIVE_BOUNDS").amount());
    assertEquals(BlockerType.NATIVE, blocker(large, "PRINCIPAL_OUTSIDE_NATIVE_BOUNDS").type());

    var interestBased =
        new NativeCharge(
            21, "Commission", "MXN", money("5.75"), 1, 1, 4, 0, false, true, null, null, null);
    var schedule =
        CreditFinancingPreviewCalculator.calculate(
            new CreditFinancingPreviewCalculator.Inputs(
                base.request(),
                base.version(),
                base.product(),
                List.of(interestBased, base.charges().get(1)),
                null,
                List.of(),
                true,
                DATE,
                RoundingMode.HALF_EVEN));
    assertFalse(schedule.complete());
    assertNull(schedule.charges().getFirst().amount());
    assertNull(schedule.amounts().totalFinancedPrincipal());
    assertTrue(
        codes(schedule, BlockerType.EXECUTION)
            .contains("CHARGE_REQUIRES_SCHEDULE:ORIGINATION_COMMISSION"));
    assertTrue(
        codes(schedule, BlockerType.NATIVE)
            .contains("NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION"));

    var capped =
        new NativeCharge(
            21,
            "Commission",
            "MXN",
            money("5.75"),
            1,
            1,
            2,
            0,
            false,
            true,
            null,
            money("40000"),
            null);
    var cappedPreview =
        CreditFinancingPreviewCalculator.calculate(
            new CreditFinancingPreviewCalculator.Inputs(
                request(Map.of()),
                base.version(),
                base.product(),
                List.of(capped, base.charges().get(1)),
                null,
                List.of(),
                false,
                DATE,
                RoundingMode.HALF_EVEN));
    assertEquals(money("40000.00"), cappedPreview.amounts().financedCharges());

    var insurance =
        new NativeCharge(
            22, "Insurance", "MXN", money("950000"), 1, 1, 1, 0, false, true, null, null, null);
    assertEquals(
        "fees",
        rejected(
            new CreditFinancingPreviewCalculator.Inputs(
                request(Map.of()),
                base.version(),
                base.product(),
                List.of(base.charges().getFirst(), insurance),
                null,
                List.of(),
                false,
                DATE,
                RoundingMode.HALF_EVEN)));
  }

  @Test
  void annualFeesIncludeOnlyTheFirstYearAndVatIsNotInvented() {
    var policy =
        new CreditProductPolicyValidation()
            .parse(
                CreditProductPolicyFixtures.request(
                    0,
                    changes(
                        "fees[1].recurrence",
                        "ANNUAL",
                        "fees[1].annualFinancing",
                        "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT",
                        "fees[1].allowedTreatments",
                        List.of("DEDUCTED_FROM_DISBURSEMENT", "FINANCED"),
                        "fees[0].vatApplicable",
                        true,
                        "vat.applyToFees",
                        true)))
            .policy();
    var p =
        CreditFinancingPreviewCalculator.calculate(
            inputs(request(Map.of()), policy, null, List.of()));
    assertEquals(money("21500.00"), p.amounts().customerPaidDeductions());
    assertTrue(
        codes(p, BlockerType.EXECUTION)
            .contains("ANNUAL_FEE_FUTURE_YEARS_NOT_PREVIEWED:LIFE_INSURANCE"));
    assertTrue(
        codes(p, BlockerType.EVIDENCE)
            .contains("FEE_VAT_AMOUNT_MODE_UNAVAILABLE:ORIGINATION_COMMISSION"));
    assertNull(p.amounts().financedCharges());
    assertFalse(p.complete());
    assertEquals(
        "fees",
        rejected(
            inputs(
                request(
                    Map.of(
                        "fees",
                        List.of(Map.of("code", "LIFE_INSURANCE", "treatment", "FINANCED")))),
                policy,
                null,
                List.of())));
  }
}
