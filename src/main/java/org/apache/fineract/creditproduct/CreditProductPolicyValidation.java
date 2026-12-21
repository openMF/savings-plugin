/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

/**
 * Rejects contradictory or unsupported policies. Native capability gaps are not rejected here; the
 * assessment preserves the draft and reports them as blockers instead.
 */
@Component
public class CreditProductPolicyValidation {
  static final String INVALID = "error.msg.credit.product.policy.invalid";
  static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

  /** Sanity ceiling; Mexican microcredit annual rates can legitimately exceed 100%. */
  static final BigDecimal MAXIMUM_ANNUAL_RATE = BigDecimal.valueOf(1000);

  static final int MAXIMUM_REPAYMENTS = 600;
  static final int MAXIMUM_REPAYMENT_EVERY = 100;
  static final int MAXIMUM_FEES = 30;
  static final int MAXIMUM_BONUSES = 10;
  private static final String CODE = "[A-Z0-9_]{1,40}";

  public WriteRequest parse(String json) {
    var request =
        CreditProductJson.parse(
            json, WriteRequest.class, 64000, CreditProductPolicyValidation::invalid);
    if (request.expectedRevision() == null)
      throw invalid("expectedRevision", "The expected draft revision is required (0 to create).");
    validate(request.policy());
    return request;
  }

  public PublishRequest parsePublish(String json) {
    var request =
        CreditProductJson.parse(
            json, PublishRequest.class, 1000, CreditProductPolicyValidation::invalid);
    if (request.expectedRevision() == null || request.expectedRevision() < 1)
      throw invalid("expectedRevision", "A positive draft revision is required.");
    if (request.effectiveFrom() == null)
      throw invalid("effectiveFrom", "An ISO yyyy-MM-dd effective date is required.");
    return request;
  }

  public void validate(Policy p) {
    if (p == null) throw invalid("policy", "Policy is required.");
    text(p.productCode(), "productCode", "[A-Z0-9_-]{2,30}");
    if (p.displayName() == null
        || p.displayName().isBlank()
        || p.displayName().length() > 100
        || p.displayName().chars().anyMatch(Character::isISOControl))
      throw invalid("displayName", "A display name of 1–100 printable characters is required.");
    unique(p.applicability(), "applicability", 1);
    unique(p.targetCustomerTypes(), "targetCustomerTypes", 1);
    text(p.currencyCode(), "currencyCode", "[A-Z]{3}");
    amortization(p);
    interest(p);
    term(p.term());
    grace(p);
    downPayment(p.downPayment(), p.accountOverrides());
    renewal(p.renewal());
    fees(p);
    vat(p.vat());
    lateInterest(p);
    collateral(p.collateral());
    bonuses(p.bonuses());
    if (p.creditLineLimits() != null) {
      Set<CreditLine> lines = new HashSet<>();
      for (var limit : p.creditLineLimits()) {
        if (limit == null
            || !p.applicability().contains(limit.creditLine())
            || !lines.add(limit.creditLine())
            || limit.maximumFinancedPrincipal() == null
            || limit.maximumFinancedPrincipal().signum() <= 0)
          throw invalid(
              "creditLineLimits",
              "Each applicable credit line can have one positive principal cap.");
      }
    }
  }

  private static void amortization(Policy p) {
    unique(p.supportedAmortizationTypes(), "supportedAmortizationTypes", 1);
    require(p.defaultAmortizationType(), "defaultAmortizationType");
    if (!p.supportedAmortizationTypes().contains(p.defaultAmortizationType()))
      throw invalid(
          "defaultAmortizationType", "The default amortization type must be a supported type.");
    var overrides = require(p.accountOverrides(), "accountOverrides");
    boolean selectable =
        flag(overrides.amortizationTypeSelectable(), "accountOverrides.amortizationTypeSelectable");
    flag(overrides.interestRateOverridable(), "accountOverrides.interestRateOverridable");
    flag(
        overrides.numberOfRepaymentsOverridable(),
        "accountOverrides.numberOfRepaymentsOverridable");
    flag(overrides.principalGraceOverridable(), "accountOverrides.principalGraceOverridable");
    flag(overrides.downPaymentOverridable(), "accountOverrides.downPaymentOverridable");
    // PF and PD are exclusive per account: offering both only makes sense as an explicit choice.
    if (selectable != p.supportedAmortizationTypes().size() > 1)
      throw invalid(
          "accountOverrides.amortizationTypeSelectable",
          "Account-level amortization selection requires, and is required by, both PF and PD.");
  }

  private static void interest(Policy p) {
    var rate = require(p.interestRate(), "interestRate");
    var def = require(rate.defaultAnnualRate(), "interestRate.defaultAnnualRate");
    var min = require(rate.minimumAnnualRate(), "interestRate.minimumAnnualRate");
    var max = require(rate.maximumAnnualRate(), "interestRate.maximumAnnualRate");
    require(rate.interestMethod(), "interestRate.interestMethod");
    require(rate.dayCountConvention(), "interestRate.dayCountConvention");
    if (min.compareTo(def) > 0 || def.compareTo(max) > 0 || max.compareTo(MAXIMUM_ANNUAL_RATE) > 0)
      throw invalid(
          "interestRate",
          "Annual rates must satisfy 0 ≤ minimum ≤ default ≤ maximum ≤ "
              + MAXIMUM_ANNUAL_RATE
              + ".");
    if (!p.accountOverrides().interestRateOverridable()
        && (min.compareTo(def) != 0 || max.compareTo(def) != 0))
      throw invalid(
          "interestRate",
          "A rate range requires interestRateOverridable; fixed rates need minimum = default ="
              + " maximum.");
    // Flat interest on equal principal never decreases; it cannot express PD.
    if (rate.interestMethod() == InterestMethod.FLAT
        && p.supportedAmortizationTypes().contains(AmortizationType.PD))
      throw invalid(
          "interestRate.interestMethod", "Decreasing payments (PD) require declining balance.");
  }

  private static void term(TermPolicy term) {
    require(term, "term");
    int def = require(term.defaultNumberOfRepayments(), "term.defaultNumberOfRepayments");
    int min = require(term.minimumNumberOfRepayments(), "term.minimumNumberOfRepayments");
    int max = require(term.maximumNumberOfRepayments(), "term.maximumNumberOfRepayments");
    int every = require(term.repaymentEvery(), "term.repaymentEvery");
    var frequency = require(term.repaymentFrequency(), "term.repaymentFrequency");
    if (min < 1 || min > def || def > max || max > MAXIMUM_REPAYMENTS)
      throw invalid(
          "term",
          "Repayments must satisfy 1 ≤ minimum ≤ default ≤ maximum ≤ " + MAXIMUM_REPAYMENTS + ".");
    if (every < 1 || every > MAXIMUM_REPAYMENT_EVERY)
      throw invalid("term.repaymentEvery", "Repayment interval must be 1–100.");
    if (frequency == RepaymentFrequency.SEMI_MONTHLY && every != 1)
      throw invalid("term.repaymentEvery", "Semi-monthly repayments require an interval of 1.");
  }

  private static void grace(Policy p) {
    var policies = require(p.gracePolicies(), "gracePolicies");
    var overrides = p.accountOverrides();
    var types = new HashSet<AmortizationType>();
    for (int i = 0; i < policies.size(); i++) {
      var g = policies.get(i);
      String field = "gracePolicies[" + i + "]";
      var type = require(g.amortizationType(), field + ".amortizationType");
      if (!types.add(type) || !p.supportedAmortizationTypes().contains(type))
        throw invalid(
            field + ".amortizationType",
            "Exactly one grace policy is required per supported amortization type.");
      var mode = require(g.graceMode(), field + ".graceMode");
      int principal = require(g.principalGracePeriods(), field + ".principalGracePeriods");
      int interest =
          require(g.interestPaymentGracePeriods(), field + ".interestPaymentGracePeriods");
      int maximum =
          require(g.maximumPrincipalGracePeriods(), field + ".maximumPrincipalGracePeriods");
      var treatment = require(g.deferredInterestTreatment(), field + ".deferredInterestTreatment");
      switch (mode) {
        case NONE -> {
          if (principal != 0 || interest != 0 || maximum != 0)
            throw invalid(field, "NONE grace cannot contain grace periods.");
        }
        case INTEREST_ONLY -> {
          if (principal < 1 || interest != 0)
            throw invalid(
                field,
                "INTEREST_ONLY grace needs principal grace periods and collects interest during"
                    + " them.");
        }
        case ZERO_PAYMENT -> {
          if (principal < 1 || interest != principal)
            throw invalid(
                field,
                "ZERO_PAYMENT grace defers interest for exactly the principal grace periods.");
        }
      }
      if ((mode == GraceMode.ZERO_PAYMENT)
          == (treatment == DeferredInterestTreatment.NOT_APPLICABLE))
        throw invalid(
            field + ".deferredInterestTreatment",
            "Only ZERO_PAYMENT grace defers interest and it must say how it is recovered.");
      if (maximum < principal)
        throw invalid(
            field + ".maximumPrincipalGracePeriods", "Maximum grace must cover the default.");
      if (!overrides.principalGraceOverridable() && maximum != principal)
        throw invalid(
            field + ".maximumPrincipalGracePeriods",
            "A grace range requires principalGraceOverridable.");
      // At least one amortizing installment must remain in the shortest allowed term.
      if (maximum >= p.term().minimumNumberOfRepayments())
        throw invalid(
            field + ".maximumPrincipalGracePeriods",
            "Grace periods must be shorter than the minimum number of repayments.");
    }
    if (!types.containsAll(p.supportedAmortizationTypes()))
      throw invalid(
          "gracePolicies", "Exactly one grace policy is required per supported amortization type.");
  }

  private static void downPayment(DownPaymentPolicy d, AccountOverrides overrides) {
    require(d, "downPayment");
    boolean required = flag(d.required(), "downPayment.required");
    var min = require(d.minimumPercentage(), "downPayment.minimumPercentage");
    var max = require(d.maximumPercentage(), "downPayment.maximumPercentage");
    var def = d.defaultPercentage();
    unique(d.inputModes(), "downPayment.inputModes", 1);
    if (min.compareTo(max) > 0 || max.compareTo(HUNDRED) >= 0)
      throw invalid(
          "downPayment", "Percentages must satisfy 0 ≤ minimum ≤ maximum < 100 of the quotation.");
    if (def != null && (def.compareTo(min) < 0 || def.compareTo(max) > 0))
      throw invalid("downPayment.defaultPercentage", "Default must lie within the range.");
    if (d.minimumAmount() != null
        && d.maximumAmount() != null
        && d.minimumAmount().compareTo(d.maximumAmount()) > 0)
      throw invalid("downPayment.maximumAmount", "Maximum amount must cover the minimum.");
    boolean minimumPositive =
        min.signum() > 0 || (d.minimumAmount() != null && d.minimumAmount().signum() > 0);
    if (required != minimumPositive)
      throw invalid(
          "downPayment.required",
          "A required down payment needs a positive minimum; an optional one cannot have one.");
    if (!overrides.downPaymentOverridable()
        && (def == null || min.compareTo(def) != 0 || max.compareTo(def) != 0))
      throw invalid(
          "downPayment",
          "Without downPaymentOverridable a default percentage equal to both bounds is required.");
  }

  private static void renewal(RenewalPolicy r) {
    require(r, "renewal");
    if (!flag(r.allowed(), "renewal.allowed")) {
      if ((r.eligibleLoanProductIds() != null && !r.eligibleLoanProductIds().isEmpty())
          || r.maximumShareOfQuotationPercentage() != null)
        throw invalid("renewal", "Disabled renewal cannot contain renewal rules.");
      return;
    }
    var ids = unique(r.eligibleLoanProductIds(), "renewal.eligibleLoanProductIds", 1);
    positiveIds(ids, "renewal.eligibleLoanProductIds");
    var share = r.maximumShareOfQuotationPercentage();
    if (share != null && (share.signum() <= 0 || share.compareTo(HUNDRED) > 0))
      throw invalid("renewal.maximumShareOfQuotationPercentage", "A percentage in (0, 100].");
  }

  private static void fees(Policy p) {
    var fees = require(p.fees(), "fees");
    if (fees.size() > MAXIMUM_FEES) throw invalid("fees", "At most 30 fee policies are supported.");
    Set<String> codes = new HashSet<>();
    Set<Long> charges = new HashSet<>();
    for (int i = 0; i < fees.size(); i++) {
      var f = fees.get(i);
      String field = "fees[" + i + "]";
      text(f.code(), field + ".code", CODE);
      if (!codes.add(f.code())) throw invalid(field + ".code", "Fee codes must be unique.");
      require(f.category(), field + ".category");
      long charge = require(f.chargeId(), field + ".chargeId");
      if (charge < 1 || !charges.add(charge))
        throw invalid(field + ".chargeId", "Each fee references a distinct native charge.");
      var recurrence = require(f.recurrence(), field + ".recurrence");
      var allowed = unique(f.allowedTreatments(), field + ".allowedTreatments", 1);
      var treatment = require(f.defaultTreatment(), field + ".defaultTreatment");
      if (!allowed.contains(treatment))
        throw invalid(field + ".defaultTreatment", "Default treatment must be allowed.");
      var annual = require(f.annualFinancing(), field + ".annualFinancing");
      if ((recurrence == FeeRecurrence.ANNUAL) == (annual == AnnualFeeFinancing.NOT_APPLICABLE))
        throw invalid(
            field + ".annualFinancing", "Only ANNUAL fees, and every ANNUAL fee, need a policy.");
      boolean financedYearOne =
          annual == AnnualFeeFinancing.FINANCE_FULL_TERM
              || annual == AnnualFeeFinancing.FINANCE_FIRST_YEAR_ONLY;
      if (financedYearOne && treatment != FeeTreatment.FINANCED)
        throw invalid(field + ".defaultTreatment", "This annual policy finances the first year.");
      if (annual == AnnualFeeFinancing.CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT
          && (treatment == FeeTreatment.FINANCED || !allowed.contains(FeeTreatment.FINANCED)))
        throw invalid(
            field + ".allowedTreatments",
            "The customer pays the first year and later years must be financeable.");
      if (f.category() == FeeCategory.GPS_FIRST_YEAR && recurrence != FeeRecurrence.ONE_TIME)
        throw invalid(field + ".recurrence", "Initial GPS is a one-time charge.");
      if (f.category() == FeeCategory.GPS_SUBSEQUENT_YEARS && recurrence != FeeRecurrence.ANNUAL)
        throw invalid(field + ".recurrence", "Subsequent-year GPS requires annual recurrence.");
      if (!Boolean.TRUE.equals(f.vatApplicable()) && f.vatAmountMode() != null)
        throw invalid(field + ".vatAmountMode", "Specify a tax amount mode only for taxable fees.");
      if (flag(f.vatApplicable(), field + ".vatApplicable")
          && (p.vat() == null || !Boolean.TRUE.equals(p.vat().applyToFees())))
        throw invalid(field + ".vatApplicable", "VAT on fees requires a VAT policy for fees.");
    }
  }

  private static void vat(VatPolicy vat) {
    if (vat == null) return;
    long group = require(vat.taxGroupId(), "vat.taxGroupId");
    if (group < 1) throw invalid("vat.taxGroupId", "A native tax group ID is required.");
    boolean interest = flag(vat.applyToInterest(), "vat.applyToInterest");
    boolean fees = flag(vat.applyToFees(), "vat.applyToFees");
    if (!interest && !fees)
      throw invalid("vat", "A VAT policy must apply to interest, fees or both.");
  }

  private static void lateInterest(Policy p) {
    if (p.lateInterest() == null) return;
    var ids = unique(p.lateInterest().penaltyChargeIds(), "lateInterest.penaltyChargeIds", 1);
    if (ids.size() > MAXIMUM_FEES || ids.contains(null))
      throw invalid(
          "lateInterest.penaltyChargeIds", "At most 30 penalty charge IDs are supported.");
    positiveIds(ids, "lateInterest.penaltyChargeIds");
    for (long id : ids)
      if (p.fees().stream().anyMatch(f -> f.chargeId() != null && f.chargeId() == id))
        throw invalid(
            "lateInterest.penaltyChargeIds", "A charge cannot be both a fee and late interest.");
  }

  private static void collateral(CollateralPolicy c) {
    if (c == null) return;
    var ltv = c.maximumLoanToValuePercentage();
    if (ltv != null && (ltv.signum() <= 0 || ltv.compareTo(HUNDRED) > 0))
      throw invalid("collateral.maximumLoanToValuePercentage", "A percentage in (0, 100].");
    if (ltv == null && c.ltvExposureBasis() != null)
      throw invalid(
          "collateral.ltvExposureBasis", "An LTV basis requires a maximum LTV percentage.");
    var liquid = require(c.liquidCollateralPercentage(), "collateral.liquidCollateralPercentage");
    if (liquid.signum() < 0 || liquid.compareTo(HUNDRED) > 0)
      throw invalid("collateral.liquidCollateralPercentage", "A percentage in [0, 100].");
    var products = c.eligibleCollateralSavingsProductIds();
    if (liquid.signum() == 0) {
      if (c.liquidCollateralBasis() != null || (products != null && !products.isEmpty()))
        throw invalid("collateral", "Liquid collateral rules require a positive percentage.");
      if (ltv == null) throw invalid("collateral", "An empty collateral policy must be omitted.");
      return;
    }
    require(c.liquidCollateralBasis(), "collateral.liquidCollateralBasis");
    positiveIds(
        unique(products, "collateral.eligibleCollateralSavingsProductIds", 1),
        "collateral.eligibleCollateralSavingsProductIds");
  }

  private static void bonuses(List<BonusPolicy> bonuses) {
    require(bonuses, "bonuses");
    if (bonuses.size() > MAXIMUM_BONUSES) throw invalid("bonuses", "At most 10 bonuses.");
    Set<String> codes = new HashSet<>();
    for (int i = 0; i < bonuses.size(); i++) {
      var b = bonuses.get(i);
      String field = "bonuses[" + i + "]";
      text(b.code(), field + ".code", CODE);
      if (!codes.add(b.code())) throw invalid(field + ".code", "Bonus codes must be unique.");
      require(b.type(), field + ".type");
      var max = require(b.maximumPercentage(), field + ".maximumPercentage");
      if (max.signum() <= 0 || max.compareTo(HUNDRED) > 0)
        throw invalid(field + ".maximumPercentage", "A percentage in (0, 100].");
      flag(b.requiresAuthorization(), field + ".requiresAuthorization");
    }
  }

  /** Rules that need the linked native product; they reject rather than flag. */
  public void validateAgainstNative(Policy p, NativeLoanProduct product) {
    validate(p);
    if (!p.currencyCode().equals(product.currencyCode()))
      throw invalid("currencyCode", "Currency must match the linked native loan product.");
    if (product.currencyDigits() < 0 || product.currencyDigits() > 6)
      throw invalid("currencyCode", "Native precision is outside the supported monetary range.");
    money(p.downPayment().minimumAmount(), "downPayment.minimumAmount", product.currencyDigits());
    money(p.downPayment().maximumAmount(), "downPayment.maximumAmount", product.currencyDigits());
    if (p.creditLineLimits() != null)
      for (var limit : p.creditLineLimits())
        money(
            limit.maximumFinancedPrincipal(),
            "creditLineLimits.maximumFinancedPrincipal",
            product.currencyDigits());
  }

  static void money(BigDecimal value, String field, int digits) {
    if (value != null && value.stripTrailingZeros().scale() > digits)
      throw invalid(field, "Amount must respect the native currency precision without rounding.");
  }

  private static <T> List<T> unique(List<T> values, String field, int minimum) {
    if (values == null || values.size() < minimum)
      throw invalid(field, "At least " + minimum + " value is required.");
    if (new HashSet<>(values).size() != values.size())
      throw invalid(field, "Values must be unique.");
    return values;
  }

  private static void positiveIds(Collection<Long> ids, String field) {
    if (ids.stream().anyMatch(id -> id < 1))
      throw invalid(field, "Positive native IDs are required.");
  }

  private static void text(String value, String field, String pattern) {
    if (value == null || !value.matches(pattern))
      throw invalid(field, "A value matching " + pattern + " is required.");
  }

  private static boolean flag(Boolean value, String field) {
    return require(value, field);
  }

  static <T> T require(T value, String field) {
    if (value == null) throw invalid(field, "Required configuration is missing.");
    return value;
  }

  public static PlatformApiDataValidationException invalid(String field, String message) {
    return new PlatformApiDataValidationException(
        INVALID, message, List.of(ApiParameterError.parameterError(INVALID, message, field)));
  }
}
