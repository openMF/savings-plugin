/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.apache.fineract.creditproduct.CreditProductPolicyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CreditProductPolicyAssessmentTest {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 9);

  static Readiness assess(Policy p, NativeContext context) {
    return CreditProductPolicyAssessment.assess(p, context, TODAY, null, false);
  }

  static Readiness assess(NativeLoanProduct product) {
    return assess(policy(), context(product));
  }

  static List<String> codes(Readiness r, BlockerType type) {
    return r.blockers().stream().filter(b -> b.type() == type).map(Blocker::code).toList();
  }

  static Policy changed(Map<String, ?> changes) {
    return new CreditProductPolicyValidation().parse(request(0, changes)).policy();
  }

  /** Rebuilds the compatible native product with named components changed. */
  static NativeLoanProduct with(Object... pairs) {
    var components = NativeLoanProduct.class.getRecordComponents();
    var names = Arrays.stream(components).map(RecordComponent::getName).toList();
    var n = nativeProduct();
    Object[] values = new Object[components.length];
    try {
      for (int i = 0; i < components.length; i++) values[i] = components[i].getAccessor().invoke(n);
      for (int i = 0; i < pairs.length; i += 2) {
        int index = names.indexOf((String) pairs[i]);
        assertTrue(index >= 0, (String) pairs[i]);
        values[index] = pairs[i + 1];
      }
      var types = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
      return NativeLoanProduct.class.getDeclaredConstructor(types).newInstance(values);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void compatibleProductIsConfigurationReadyButNeverExecutionReady() {
    var r = assess(nativeProduct());
    assertTrue(r.policyValid());
    assertTrue(r.configurationReady());
    assertFalse(r.nativeExecutionReady());
    assertFalse(r.nativeConfigurationChanged());
    assertEquals(List.of(), codes(r, BlockerType.CONFIGURATION));
    assertEquals(
        List.of(
            "GRACE_INTEREST_EVEN_DISTRIBUTION_NOT_NATIVE:PF",
            "FINANCED_FEE_CAPITALIZATION_NOT_NATIVE:ORIGINATION_COMMISSION",
            "VAT_ON_INTEREST_NOT_NATIVE",
            "RENEWAL_SETTLEMENT_NOT_AUTOMATED",
            "LTV_LIMIT_NOT_ENFORCED_NATIVELY",
            "BONUS_APPLICATION_NOT_IMPLEMENTED:COMMISSION_DISCOUNT",
            "PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"),
        codes(r, BlockerType.EXECUTION));
  }

  @Test
  void capabilityMatrixNeverClaimsNativeExecution() {
    var capabilities = CreditProductPolicyAssessment.capabilities();
    var pf = capabilities.stream().filter(c -> c.feature().equals("PF_FIXED_PAYMENTS")).findFirst();
    var pd =
        capabilities.stream().filter(c -> c.feature().equals("PD_DECREASING_PAYMENTS")).findFirst();
    assertFalse(pf.orElseThrow().nativeExecutionSupported());
    assertFalse(pd.orElseThrow().nativeExecutionSupported());
    assertTrue(
        capabilities.stream()
            .filter(c -> !c.feature().equals("PRODUCT_CLASSIFICATION"))
            .noneMatch(Capability::nativeExecutionSupported));
    var execution =
        capabilities.stream().filter(c -> c.feature().equals("FINANCIAL_EXECUTION")).findFirst();
    assertFalse(execution.orElseThrow().configurationSupported());
  }

  @Test
  void amortizationOverridesMustBeEnabledForSelectableTypes() {
    var locked = assess(nativeProduct(1, new NativeOverrides(false, true, true, true)));
    assertEquals(
        List.of("NATIVE_AMORTIZATION_OVERRIDE_DISABLED:PD"),
        codes(locked, BlockerType.CONFIGURATION));
    assertFalse(locked.configurationReady());
    // A product without an override row is not verifiable, so it is never assumed to allow PD.
    var unknown = assess(nativeProduct(1, null));
    assertTrue(
        codes(unknown, BlockerType.CONFIGURATION)
            .contains("NATIVE_AMORTIZATION_OVERRIDE_DISABLED:PD"));
    var pdDefault = assess(nativeProduct(0, new NativeOverrides(true, true, true, true)));
    assertEquals(
        List.of("NATIVE_DEFAULT_AMORTIZATION_MISMATCH"),
        codes(pdDefault, BlockerType.CONFIGURATION));
    assertTrue(
        codes(assess(with("equalAmortization", true)), BlockerType.CONFIGURATION)
            .contains("NATIVE_EQUAL_AMORTIZATION_UNSUPPORTED"));
  }

  @Test
  void interestConfigurationIsComparedWithNativeBounds() {
    assertEquals(
        List.of("NATIVE_INTEREST_METHOD_MISMATCH"),
        codes(assess(with("interestMethod", 1)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_FLOATING_RATE_UNSUPPORTED"),
        codes(assess(with("floatingInterestRate", true)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_DAY_COUNT_MISMATCH"),
        codes(assess(with("daysInYear", 365)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_MINIMUM_RATE_EXCEEDED"),
        codes(
            assess(with("minimumNominalInterestRatePerPeriod", new BigDecimal("1.5"))),
            BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_MAXIMUM_RATE_EXCEEDED"),
        codes(
            assess(with("maximumNominalInterestRatePerPeriod", new BigDecimal("2.5"))),
            BlockerType.CONFIGURATION));
    // Yearly native rates compare directly with annual policy rates.
    var yearly =
        with(
            "interestPeriodFrequency", 3,
            "minimumNominalInterestRatePerPeriod", new BigDecimal("12"),
            "maximumNominalInterestRatePerPeriod", new BigDecimal("36"));
    assertEquals(List.of(), codes(assess(yearly), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_RATE_PERIOD_UNVERIFIABLE"),
        codes(assess(with("interestPeriodFrequency", 1)), BlockerType.CONFIGURATION));
  }

  @Test
  void termAndFrequencyAreComparedWithNativeBounds() {
    assertEquals(
        List.of("NATIVE_REPAYMENT_FREQUENCY_MISMATCH"),
        codes(assess(with("repaymentFrequency", 1)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_MINIMUM_REPAYMENTS_EXCEEDED"),
        codes(assess(with("minimumNumberOfRepayments", 36)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_MAXIMUM_REPAYMENTS_EXCEEDED"),
        codes(assess(with("maximumNumberOfRepayments", 72)), BlockerType.CONFIGURATION));
    var lockedEvery =
        with("repaymentEvery", 2, "overrides", new NativeOverrides(true, true, false, true));
    assertEquals(
        List.of("NATIVE_REPAYMENT_EVERY_OVERRIDE_DISABLED"),
        codes(assess(lockedEvery), BlockerType.CONFIGURATION));
  }

  @Test
  void gracePoliciesNeedNativeOverridesWhenTheyDifferFromTheProduct() {
    // PF matches native 12/12/0; PD interest-only needs the moratorium override.
    var locked = assess(nativeProduct(1, new NativeOverrides(true, true, true, false)));
    assertEquals(List.of("NATIVE_GRACE_MISMATCH:PD"), codes(locked, BlockerType.CONFIGURATION));
    var overridable =
        changed(
            Map.of(
                "accountOverrides.principalGraceOverridable",
                true,
                "gracePolicies[0].maximumPrincipalGracePeriods",
                18));
    var r =
        assess(
            overridable, context(nativeProduct(1, new NativeOverrides(true, true, true, false))));
    assertTrue(codes(r, BlockerType.CONFIGURATION).contains("NATIVE_GRACE_OVERRIDE_DISABLED"));
    var capitalize = changed(Map.of("gracePolicies[0].deferredInterestTreatment", "CAPITALIZE"));
    assertTrue(
        codes(assess(capitalize, context(nativeProduct())), BlockerType.EXECUTION)
            .contains("GRACE_INTEREST_CAPITALIZATION_NOT_NATIVE:PF"));
    // WAIVE maps to native interest-free grace, which this native product does not configure.
    var waive = changed(Map.of("gracePolicies[0].deferredInterestTreatment", "WAIVE"));
    var waived =
        assess(waive, context(nativeProduct(1, new NativeOverrides(true, true, true, false))));
    assertTrue(codes(waived, BlockerType.CONFIGURATION).contains("NATIVE_GRACE_MISMATCH:PF"));
    assertFalse(
        codes(waived, BlockerType.EXECUTION).stream()
            .anyMatch(c -> c.startsWith("GRACE_INTEREST")));
  }

  @Test
  void productLifecycleAndBnplDownPaymentBlockPublication() {
    assertEquals(
        List.of("NATIVE_PRODUCT_CLOSED"),
        codes(assess(with("closeDate", TODAY.minusDays(1))), BlockerType.CONFIGURATION));
    assertEquals(List.of(), codes(assess(with("closeDate", TODAY)), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_PRODUCT_NOT_YET_OPEN"),
        codes(assess(with("startDate", TODAY.plusDays(1))), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_DOWN_PAYMENT_CONFLICT"),
        codes(assess(with("nativeDownPaymentEnabled", true)), BlockerType.CONFIGURATION));
    assertTrue(
        codes(assess(with("loanScheduleType", "PROGRESSIVE")), BlockerType.EXECUTION)
            .contains("NATIVE_SCHEDULE_TYPE_PARITY_UNVERIFIED"));
  }

  @Test
  void chargeReferencesAreCheckedForOriginationUse() {
    var p = policy();
    var product = nativeProduct();
    var base = context(product);
    var inactive =
        new NativeCharge(
            22, "Insurance", "MXN", BigDecimal.TEN, 1, 1, 1, 0, false, false, null, null, null);
    var usd =
        new NativeCharge(
            22, "Insurance", "USD", BigDecimal.TEN, 1, 1, 1, 0, false, true, null, null, null);
    var specifiedDue =
        new NativeCharge(
            22, "Insurance", "MXN", BigDecimal.TEN, 1, 2, 1, 0, false, true, null, null, null);
    var interestBased = charge(21, 4, BigDecimal.ONE);
    assertEquals(
        List.of("CHARGE_INACTIVE:LIFE_INSURANCE"),
        codes(
            assess(p, withCharges(base, base.charges().getFirst(), inactive)),
            BlockerType.CONFIGURATION));
    assertEquals(
        List.of("CHARGE_CURRENCY_MISMATCH:LIFE_INSURANCE"),
        codes(
            assess(p, withCharges(base, base.charges().getFirst(), usd)),
            BlockerType.CONFIGURATION));
    assertEquals(
        List.of("CHARGE_NOT_COLLECTED_AT_DISBURSEMENT:LIFE_INSURANCE"),
        codes(
            assess(p, withCharges(base, base.charges().getFirst(), specifiedDue)),
            BlockerType.CONFIGURATION));
    assertTrue(
        codes(
                assess(p, withCharges(base, interestBased, base.charges().get(1))),
                BlockerType.EXECUTION)
            .contains("CHARGE_CALCULATION_REQUIRES_SCHEDULE:ORIGINATION_COMMISSION"));
    var vatFees = changed(Map.of("fees[0].vatApplicable", true, "vat.applyToFees", true));
    assertEquals(
        List.of("FEE_VAT_NOT_CONFIGURED_NATIVELY:ORIGINATION_COMMISSION"),
        codes(assess(vatFees, base), BlockerType.CONFIGURATION));
    var taxed =
        new NativeCharge(
            21,
            "Commission",
            "MXN",
            new BigDecimal("5.75"),
            1,
            1,
            2,
            0,
            false,
            true,
            null,
            null,
            31L);
    assertEquals(
        List.of(),
        codes(
            assess(vatFees, withCharges(base, taxed, base.charges().get(1))),
            BlockerType.CONFIGURATION));
    var annual =
        changed(
            Map.of(
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT",
                "fees[1].allowedTreatments", List.of("DEDUCTED_FROM_DISBURSEMENT", "FINANCED")));
    assertTrue(
        codes(assess(annual, base), BlockerType.EXECUTION)
            .containsAll(
                List.of(
                    "ANNUAL_RECURRING_FEE_NOT_NATIVE:LIFE_INSURANCE",
                    "FINANCED_FEE_CAPITALIZATION_NOT_NATIVE:LIFE_INSURANCE")));
  }

  @Test
  void taxGroupRenewalAndCollateralReferencesAreChecked() {
    var p = policy();
    var base = context(nativeProduct());
    var noComponent =
        new NativeContext(
            base.product(),
            base.charges(),
            new NativeTaxGroup(31, "IVA", null, 0),
            base.renewalLoanProducts(),
            base.collateralSavingsProducts());
    assertEquals(
        List.of("VAT_TAX_GROUP_HAS_NO_ACTIVE_COMPONENT"),
        codes(assess(p, noComponent), BlockerType.CONFIGURATION));
    var foreign =
        new NativeContext(
            base.product(),
            base.charges(),
            base.taxGroup(),
            List.of(new NativeProductReference(11, "Prior", "USD", null)),
            List.of(new NativeProductReference(41, "TCG", "USD", null)));
    assertEquals(
        List.of("RENEWAL_PRODUCT_CURRENCY_MISMATCH:11", "COLLATERAL_PRODUCT_CURRENCY_MISMATCH:41"),
        codes(assess(p, foreign), BlockerType.CONFIGURATION));
    assertEquals(
        List.of("NATIVE_GUARANTEE_PERCENTAGE_MISMATCH"),
        codes(
            assess(with("mandatoryGuaranteePercentage", BigDecimal.ONE)),
            BlockerType.CONFIGURATION));
    var noHold = assess(with("holdGuaranteeFunds", false));
    assertEquals(List.of(), codes(noHold, BlockerType.CONFIGURATION));
    assertTrue(codes(noHold, BlockerType.EXECUTION).contains("NATIVE_GUARANTEE_HOLD_DISABLED"));
    var baseAmount = changed(Map.of("collateral.liquidCollateralBasis", "BASE_AMOUNT_TO_FINANCE"));
    assertTrue(
        codes(assess(baseAmount, base), BlockerType.EXECUTION)
            .contains("LIQUID_COLLATERAL_BASIS_DIFFERS_FROM_NATIVE"));
  }

  @Test
  void invalidOrDriftedDraftsAreReportedWithoutRunningComparisons() {
    var r =
        CreditProductPolicyAssessment.assess(
            policy(), context(nativeProduct()), TODAY, "Currency must match.", true);
    assertFalse(r.policyValid());
    assertFalse(r.configurationReady());
    assertTrue(r.nativeConfigurationChanged());
    assertEquals(
        List.of("POLICY_INVALID_AGAINST_NATIVE", "NATIVE_CONFIGURATION_CHANGED_SINCE_SAVE"),
        codes(r, BlockerType.CONFIGURATION));
    assertEquals("Currency must match.", r.blockers().getFirst().detail());
  }

  static NativeContext withCharges(NativeContext c, NativeCharge first, NativeCharge second) {
    return new NativeContext(
        c.product(),
        List.of(first, second),
        c.taxGroup(),
        c.renewalLoanProducts(),
        c.collateralSavingsProducts());
  }
}
