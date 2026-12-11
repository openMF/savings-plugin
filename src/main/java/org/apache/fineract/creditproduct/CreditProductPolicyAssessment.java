/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compares a valid policy with the native configuration it would rely on. CONFIGURATION blockers
 * mean native Fineract contradicts the policy and block publication. EXECUTION blockers mean native
 * Fineract cannot execute part of the policy at all; they never block saving or publication, but
 * are reported everywhere so no caller mistakes persistence for executable PF/PD support.
 */
public final class CreditProductPolicyAssessment {
  /** Native PeriodFrequencyType ordinals for the interest rate period. */
  static final int MONTHS = 2;

  static final int YEARS = 3;

  /** Native ChargeTimeType.DISBURSEMENT. */
  static final int CHARGE_TIME_DISBURSEMENT = 1;

  /** Native ChargeCalculationType values the financing preview can evaluate at origination. */
  static final List<Integer> ORIGINATION_CALCULATIONS = List.of(1, 2, 5);

  private CreditProductPolicyAssessment() {}

  public static List<Capability> capabilities() {
    return List.of(
        new Capability(
            "PRODUCT_CLASSIFICATION", true, true, "Plugin metadata only; no native effect."),
        new Capability(
            "PF_FIXED_PAYMENTS",
            true,
            false,
            "Maps to native EQUAL_INSTALLMENTS; simulator parity schedules are not implemented."),
        new Capability(
            "PD_DECREASING_PAYMENTS",
            true,
            false,
            "Maps to native EQUAL_PRINCIPAL; simulator parity schedules are not implemented."),
        new Capability(
            "INTEREST_ONLY_GRACE",
            true,
            false,
            "Maps to native principal grace; parity with simulator VAT columns is unverified."),
        new Capability(
            "ZERO_PAYMENT_GRACE",
            true,
            false,
            "Maps to native principal plus interest-payment grace; even distribution and"
                + " capitalization of deferred interest have no native equivalent."),
        new Capability("VAT_ON_INTEREST", true, false, "Native loans have no tax on interest."),
        new Capability(
            "FEE_POLICY_REFERENCES",
            true,
            false,
            "References native loan charges; financed (capitalized) fees are not native."),
        new Capability(
            "ANNUAL_RECURRING_FEES", true, false, "Native loans have no annual recurring fee."),
        new Capability(
            "DOWN_PAYMENT_RULES",
            true,
            false,
            "Quotation-level rules; native BNPL down payment is a different concept."),
        new Capability(
            "CREDIT_RENEWAL_RULES",
            true,
            false,
            "Eligibility only; renewed loans are never settled automatically."),
        new Capability(
            "LIQUID_COLLATERAL_RULES",
            true,
            false,
            "Native guarantee hold is compared; collateral is never reserved here."),
        new Capability("LTV_RULES", true, false, "No native loan-to-value enforcement."),
        new Capability(
            "COMMISSION_AND_INSURANCE_BONUSES",
            true,
            false,
            "Supported charge reductions are priced in quotations. Native posting is unverified."),
        new Capability(
            "ACCOUNT_LEVEL_OVERRIDES",
            true,
            false,
            "Checked against native override switches; native silently uses product values when"
                + " an override is disabled."),
        new Capability(
            "FINANCIAL_EXECUTION", false, false, "No loan, charge or accounting is posted."));
  }

  /**
   * @param invalidReason null for a policy valid against the current native product; otherwise why
   *     the stored draft no longer validates (native drift never makes a read fail)
   */
  public static Readiness assess(
      Policy p, NativeContext context, LocalDate asOf, String invalidReason, boolean changed) {
    List<Blocker> b = new ArrayList<>();
    boolean policyValid = invalidReason == null;
    if (!policyValid) config(b, "POLICY_INVALID_AGAINST_NATIVE", "policy", invalidReason);
    if (changed)
      config(
          b,
          "NATIVE_CONFIGURATION_CHANGED_SINCE_SAVE",
          "nativeContext",
          "Review and save the draft against the current native configuration.");
    var n = context.product();
    if (n.closeDate() != null && n.closeDate().isBefore(asOf))
      config(b, "NATIVE_PRODUCT_CLOSED", "loanProductId", "Closed on " + n.closeDate() + ".");
    if (n.startDate() != null && n.startDate().isAfter(asOf))
      config(b, "NATIVE_PRODUCT_NOT_YET_OPEN", "loanProductId", "Opens on " + n.startDate() + ".");
    if (policyValid) {
      amortization(b, p, n);
      interest(b, p, n);
      term(b, p, n);
      grace(b, p, n);
      references(b, p, context);
    }
    if (n.nativeDownPaymentEnabled())
      config(
          b,
          "NATIVE_DOWN_PAYMENT_CONFLICT",
          "downPayment",
          "Native BNPL down payment would also be collected from the disbursed principal.");
    if (!"CUMULATIVE".equals(n.loanScheduleType()))
      execution(
          b,
          "NATIVE_SCHEDULE_TYPE_PARITY_UNVERIFIED",
          "loanProductId",
          "Only cumulative schedules were assessed: " + n.loanScheduleType() + ".");
    execution(
        b,
        "PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED",
        "supportedAmortizationTypes",
        "Native schedules are not verified to match the simulator PF/PD tables.");
    boolean configurationReady = b.stream().noneMatch(x -> x.type() == BlockerType.CONFIGURATION);
    return new Readiness(policyValid, configurationReady, false, changed, List.copyOf(b));
  }

  private static void amortization(List<Blocker> b, Policy p, NativeLoanProduct n) {
    if (!Objects.equals(
        n.amortizationMethod(), p.defaultAmortizationType().nativeAmortizationMethod()))
      config(
          b,
          "NATIVE_DEFAULT_AMORTIZATION_MISMATCH",
          "defaultAmortizationType",
          "Native amortization method " + n.amortizationMethod() + " differs.");
    for (var type : p.supportedAmortizationTypes())
      if (!Objects.equals(n.amortizationMethod(), type.nativeAmortizationMethod())
          && !allowed(n, n.overrides() == null ? null : n.overrides().amortization()))
        config(
            b,
            "NATIVE_AMORTIZATION_OVERRIDE_DISABLED:" + type,
            "supportedAmortizationTypes",
            "Native would silently apply the product amortization instead of " + type + ".");
    if (n.equalAmortization())
      config(
          b,
          "NATIVE_EQUAL_AMORTIZATION_UNSUPPORTED",
          "loanProductId",
          "Native equal amortization changes how interest is spread.");
  }

  private static void interest(List<Blocker> b, Policy p, NativeLoanProduct n) {
    var rate = p.interestRate();
    if (!Objects.equals(n.interestMethod(), rate.interestMethod().nativeValue()))
      config(b, "NATIVE_INTEREST_METHOD_MISMATCH", "interestRate.interestMethod", null);
    if (n.floatingInterestRate())
      config(b, "NATIVE_FLOATING_RATE_UNSUPPORTED", "interestRate", null);
    var dayCount = rate.dayCountConvention();
    if (!Objects.equals(n.daysInMonth(), dayCount.nativeDaysInMonth())
        || !Objects.equals(n.daysInYear(), dayCount.nativeDaysInYear()))
      config(
          b,
          "NATIVE_DAY_COUNT_MISMATCH",
          "interestRate.dayCountConvention",
          "Native days in month/year " + n.daysInMonth() + "/" + n.daysInYear() + ".");
    Integer period = n.interestPeriodFrequency();
    BigDecimal factor =
        Objects.equals(period, MONTHS)
            ? BigDecimal.valueOf(12)
            : Objects.equals(period, YEARS) ? BigDecimal.ONE : null;
    if (factor == null) {
      config(
          b,
          "NATIVE_RATE_PERIOD_UNVERIFIABLE",
          "interestRate",
          "Only monthly or yearly native rate periods convert exactly to annual rates.");
      return;
    }
    var min = n.minimumNominalInterestRatePerPeriod();
    var max = n.maximumNominalInterestRatePerPeriod();
    if (min != null && rate.minimumAnnualRate().compareTo(min.multiply(factor)) < 0)
      config(
          b,
          "NATIVE_MINIMUM_RATE_EXCEEDED",
          "interestRate.minimumAnnualRate",
          "Native accepts at least "
              + min.multiply(factor).stripTrailingZeros().toPlainString()
              + ".");
    if (max != null && rate.maximumAnnualRate().compareTo(max.multiply(factor)) > 0)
      config(
          b,
          "NATIVE_MAXIMUM_RATE_EXCEEDED",
          "interestRate.maximumAnnualRate",
          "Native accepts at most "
              + max.multiply(factor).stripTrailingZeros().toPlainString()
              + ".");
  }

  private static void term(List<Blocker> b, Policy p, NativeLoanProduct n) {
    var t = p.term();
    if (!Objects.equals(n.repaymentFrequency(), t.repaymentFrequency().nativeValue()))
      config(
          b,
          "NATIVE_REPAYMENT_FREQUENCY_MISMATCH",
          "term.repaymentFrequency",
          "Native frequency " + n.repaymentFrequency() + ".");
    if (!Objects.equals(n.repaymentEvery(), t.repaymentEvery())
        && !allowed(n, n.overrides() == null ? null : n.overrides().repaymentEvery()))
      config(b, "NATIVE_REPAYMENT_EVERY_OVERRIDE_DISABLED", "term.repaymentEvery", null);
    if (n.minimumNumberOfRepayments() != null
        && t.minimumNumberOfRepayments() < n.minimumNumberOfRepayments())
      config(b, "NATIVE_MINIMUM_REPAYMENTS_EXCEEDED", "term.minimumNumberOfRepayments", null);
    if (n.maximumNumberOfRepayments() != null
        && t.maximumNumberOfRepayments() > n.maximumNumberOfRepayments())
      config(b, "NATIVE_MAXIMUM_REPAYMENTS_EXCEEDED", "term.maximumNumberOfRepayments", null);
  }

  private static void grace(List<Blocker> b, Policy p, NativeLoanProduct n) {
    Boolean moratorium = n.overrides() == null ? null : n.overrides().moratorium();
    if (p.accountOverrides().principalGraceOverridable() && !allowed(n, moratorium))
      config(
          b,
          "NATIVE_GRACE_OVERRIDE_DISABLED",
          "accountOverrides.principalGraceOverridable",
          "Native would silently apply product grace values.");
    for (var g : p.gracePolicies()) {
      String type = g.amortizationType().name();
      int interestFree =
          g.deferredInterestTreatment() == DeferredInterestTreatment.WAIVE
              ? g.principalGracePeriods()
              : 0;
      boolean matchesNative =
          zero(n.graceOnPrincipalPeriods()) == g.principalGracePeriods()
              && zero(n.graceOnInterestPeriods()) == g.interestPaymentGracePeriods()
              && zero(n.graceInterestFreePeriods()) == interestFree;
      if (!matchesNative && !allowed(n, moratorium))
        config(
            b,
            "NATIVE_GRACE_MISMATCH:" + type,
            "gracePolicies",
            "Native defaults principal/interest/interest-free grace "
                + zero(n.graceOnPrincipalPeriods())
                + "/"
                + zero(n.graceOnInterestPeriods())
                + "/"
                + zero(n.graceInterestFreePeriods())
                + " cannot be overridden.");
      switch (g.deferredInterestTreatment()) {
        case DISTRIBUTE_EVENLY ->
            execution(
                b,
                "GRACE_INTEREST_EVEN_DISTRIBUTION_NOT_NATIVE:" + type,
                "gracePolicies",
                "Native collects deferred grace interest with the first post-grace installment.");
        case CAPITALIZE ->
            execution(
                b,
                "GRACE_INTEREST_CAPITALIZATION_NOT_NATIVE:" + type,
                "gracePolicies",
                "Native cumulative loans do not capitalize grace interest.");
        default -> {}
      }
    }
  }

  private static void references(List<Blocker> b, Policy p, NativeContext context) {
    var n = context.product();
    for (int i = 0; i < p.fees().size(); i++) {
      var fee = p.fees().get(i);
      var charge = context.charges().get(i);
      String code = fee.code(), field = "fees[" + i + "]";
      if (!charge.active()) config(b, "CHARGE_INACTIVE:" + code, field + ".chargeId", null);
      if (!n.currencyCode().equals(charge.currencyCode()))
        config(b, "CHARGE_CURRENCY_MISMATCH:" + code, field + ".chargeId", null);
      if (fee.allowedTreatments().contains(FeeTreatment.DEDUCTED_FROM_DISBURSEMENT)
          && charge.chargeTime() != CHARGE_TIME_DISBURSEMENT)
        config(
            b,
            "CHARGE_NOT_COLLECTED_AT_DISBURSEMENT:" + code,
            field + ".allowedTreatments",
            "Native charge time " + charge.chargeTime() + " is not DISBURSEMENT.");
      if (Boolean.TRUE.equals(fee.vatApplicable())
          && !Objects.equals(charge.taxGroupId(), p.vat().taxGroupId()))
        config(b, "FEE_VAT_NOT_CONFIGURED_NATIVELY:" + code, field + ".vatApplicable", null);
      if (!ORIGINATION_CALCULATIONS.contains(charge.calculation()))
        execution(
            b,
            "CHARGE_CALCULATION_REQUIRES_SCHEDULE:" + code,
            field + ".chargeId",
            "Native calculation type " + charge.calculation() + " depends on interest.");
      if (fee.allowedTreatments().contains(FeeTreatment.FINANCED))
        execution(
            b,
            "FINANCED_FEE_CAPITALIZATION_NOT_NATIVE:" + code,
            field + ".allowedTreatments",
            "Native loans do not add charges to principal.");
      if (fee.recurrence() == FeeRecurrence.ANNUAL)
        execution(b, "ANNUAL_RECURRING_FEE_NOT_NATIVE:" + code, field + ".recurrence", null);
    }
    if (p.vat() != null) {
      if (context.taxGroup().activeComponents() == 0)
        config(b, "VAT_TAX_GROUP_HAS_NO_ACTIVE_COMPONENT", "vat.taxGroupId", null);
      if (p.vat().applyToInterest())
        execution(b, "VAT_ON_INTEREST_NOT_NATIVE", "vat.applyToInterest", null);
    }
    for (var product : context.renewalLoanProducts())
      if (!n.currencyCode().equals(product.currencyCode()))
        config(
            b,
            "RENEWAL_PRODUCT_CURRENCY_MISMATCH:" + product.productId(),
            "renewal.eligibleLoanProductIds",
            null);
    if (p.renewal().allowed())
      execution(
          b,
          "RENEWAL_SETTLEMENT_NOT_AUTOMATED",
          "renewal",
          "Renewed loans are never settled, closed or refinanced automatically.");
    var c = p.collateral();
    if (c != null) {
      for (var product : context.collateralSavingsProducts())
        if (!n.currencyCode().equals(product.currencyCode()))
          config(
              b,
              "COLLATERAL_PRODUCT_CURRENCY_MISMATCH:" + product.productId(),
              "collateral.eligibleCollateralSavingsProductIds",
              null);
      if (c.liquidCollateralPercentage().signum() > 0) {
        if (!n.holdGuaranteeFunds())
          execution(
              b,
              "NATIVE_GUARANTEE_HOLD_DISABLED",
              "collateral.liquidCollateralPercentage",
              "Native will not hold liquid collateral for this product.");
        else if (n.mandatoryGuaranteePercentage() == null
            || n.mandatoryGuaranteePercentage().compareTo(c.liquidCollateralPercentage()) != 0)
          config(
              b,
              "NATIVE_GUARANTEE_PERCENTAGE_MISMATCH",
              "collateral.liquidCollateralPercentage",
              "Native mandatory guarantee " + n.mandatoryGuaranteePercentage() + "%.");
        if (c.liquidCollateralBasis() == LiquidCollateralBasis.BASE_AMOUNT_TO_FINANCE)
          execution(
              b,
              "LIQUID_COLLATERAL_BASIS_DIFFERS_FROM_NATIVE",
              "collateral.liquidCollateralBasis",
              "Native guarantees are a percentage of the loan principal.");
      }
      if (c.maximumLoanToValuePercentage() != null)
        execution(
            b, "LTV_LIMIT_NOT_ENFORCED_NATIVELY", "collateral.maximumLoanToValuePercentage", null);
    }
    for (var bonus : p.bonuses())
      execution(
          b,
          "BONUS_APPLICATION_NOT_IMPLEMENTED:" + bonus.code(),
          "bonuses",
          "Native posting of this quotation bonus is unverified.");
  }

  /** Native Fineract treats a missing override row as "not verifiable", never as allowed. */
  private static boolean allowed(NativeLoanProduct n, Boolean flag) {
    return n.overrides() != null && Boolean.TRUE.equals(flag);
  }

  private static int zero(Integer value) {
    return value == null ? 0 : value;
  }

  private static void config(List<Blocker> b, String code, String field, String detail) {
    b.add(new Blocker(code, BlockerType.CONFIGURATION, field, detail));
  }

  private static void execution(List<Blocker> b, String code, String field, String detail) {
    b.add(new Blocker(code, BlockerType.EXECUTION, field, detail));
  }
}
