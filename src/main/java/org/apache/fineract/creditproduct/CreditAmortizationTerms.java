/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewValidation.invalid;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Request;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.InterestMethod;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;

/**
 * Resolves the schedule terms from the effective policy version. Request values only select within
 * what the policy allows: a bound, a disabled override or a different grace behavior is rejected,
 * never silently replaced.
 */
public final class CreditAmortizationTerms {
  /** How far ahead a quotation may place the disbursement. */
  static final int MAXIMUM_DISBURSEMENT_DAYS_AHEAD = 365;

  private CreditAmortizationTerms() {}

  public static Terms resolve(Request r, Policy p, LocalDate businessDate) {
    var type = r.amortizationType();
    if (!p.supportedAmortizationTypes().contains(type))
      throw invalid(
          "amortizationType",
          "The policy version supports " + p.supportedAmortizationTypes() + " only.");
    if (type != p.defaultAmortizationType() && !p.accountOverrides().amortizationTypeSelectable())
      throw invalid(
          "amortizationType", "The policy version does not allow selecting " + type + ".");

    var rate = p.interestRate();
    if (rate.interestMethod() != InterestMethod.DECLINING_BALANCE)
      throw invalid(
          "policy.interestRate.interestMethod",
          "Quotation schedules support declining-balance interest only.");
    BigDecimal annual =
        r.annualInterestRate() == null ? rate.defaultAnnualRate() : r.annualInterestRate();
    if (annual.compareTo(rate.minimumAnnualRate()) < 0
        || annual.compareTo(rate.maximumAnnualRate()) > 0)
      throw invalid(
          "annualInterestRate",
          "The policy allows "
              + plain(rate.minimumAnnualRate())
              + "% to "
              + plain(rate.maximumAnnualRate())
              + "% per year.");
    if (!p.accountOverrides().interestRateOverridable()
        && annual.compareTo(rate.defaultAnnualRate()) != 0)
      throw invalid("annualInterestRate", "The policy version fixes the rate.");

    var term = p.term();
    int repayments =
        r.numberOfRepayments() == null ? term.defaultNumberOfRepayments() : r.numberOfRepayments();
    if (repayments < term.minimumNumberOfRepayments()
        || repayments > term.maximumNumberOfRepayments())
      throw invalid(
          "numberOfRepayments",
          "The policy allows "
              + term.minimumNumberOfRepayments()
              + " to "
              + term.maximumNumberOfRepayments()
              + " repayments.");
    if (!p.accountOverrides().numberOfRepaymentsOverridable()
        && repayments != term.defaultNumberOfRepayments())
      throw invalid("numberOfRepayments", "The policy version fixes the number of repayments.");
    if (r.repaymentEvery() != null && !r.repaymentEvery().equals(term.repaymentEvery()))
      throw invalid(
          "repaymentEvery", "The policy version repays every " + term.repaymentEvery() + ".");
    if (r.repaymentFrequency() != null && r.repaymentFrequency() != term.repaymentFrequency())
      throw invalid(
          "repaymentFrequency", "The policy version repays in " + term.repaymentFrequency() + ".");
    if (term.repaymentFrequency() != RepaymentFrequency.MONTHS)
      throw invalid(
          "policy.term.repaymentFrequency",
          "Quotation schedules support monthly repayments only; "
              + term.repaymentFrequency()
              + " is unverified.");

    var grace =
        p.gracePolicies().stream()
            .filter(g -> g.amortizationType() == type)
            .findFirst()
            .orElseThrow(
                () -> invalid("policy.gracePolicies", "No grace policy for " + type + "."));
    int periods =
        r.principalGracePeriods() == null
            ? grace.principalGracePeriods()
            : r.principalGracePeriods();
    if (periods != grace.principalGracePeriods()
        && !p.accountOverrides().principalGraceOverridable())
      throw invalid("principalGracePeriods", "The policy version fixes the grace periods.");
    if (periods > grace.maximumPrincipalGracePeriods())
      throw invalid(
          "principalGracePeriods",
          "The policy allows at most " + grace.maximumPrincipalGracePeriods() + " grace periods.");
    if (periods >= repayments)
      throw invalid(
          "principalGracePeriods",
          "Grace periods must be fewer than the " + repayments + " repayments.");
    // Without grace periods there is nothing to defer, whatever the policy grace mode is.
    GraceMode mode = periods == 0 ? GraceMode.NONE : grace.graceMode();
    // Deferred grace interest is a PF treatment; PD keeps paying interest during grace.
    if (type == AmortizationType.PD && mode == GraceMode.ZERO_PAYMENT)
      throw invalid(
          "policy.gracePolicies",
          "Decreasing payment (PD) quotations support interest-only grace; the policy version"
              + " defers PD grace interest.");
    var treatment =
        mode == GraceMode.ZERO_PAYMENT
            ? grace.deferredInterestTreatment()
            : DeferredInterestTreatment.NOT_APPLICABLE;
    if (r.graceMode() != null && r.graceMode() != mode)
      throw invalid("graceMode", "The policy version applies " + mode + " grace.");
    // Deferred interest is only ever treated as the policy says; in particular a client can never
    // turn it into capitalized principal.
    if (r.deferredInterestTreatment() != null && r.deferredInterestTreatment() != treatment)
      throw invalid(
          "deferredInterestTreatment", "The policy version applies " + treatment + " treatment.");

    LocalDate disbursement =
        r.expectedDisbursementDate() == null ? businessDate : r.expectedDisbursementDate();
    if (disbursement.isBefore(businessDate)
        || disbursement.isAfter(businessDate.plusDays(MAXIMUM_DISBURSEMENT_DAYS_AHEAD)))
      throw invalid(
          "expectedDisbursementDate",
          "Quotations disburse from the business date "
              + businessDate
              + " up to "
              + MAXIMUM_DISBURSEMENT_DAYS_AHEAD
              + " days later.");
    int every = term.repaymentEvery();
    LocalDate first =
        r.firstRepaymentDate() == null ? disbursement.plusMonths(every) : r.firstRepaymentDate();
    if (!first.isAfter(disbursement) || first.isAfter(disbursement.plusMonths(2L * every)))
      throw invalid(
          "firstRepaymentDate",
          "The first repayment must fall after the disbursement and within two repayment"
              + " periods.");
    return new Terms(
        type,
        rate.dayCountConvention(),
        annual,
        repayments,
        every,
        term.repaymentFrequency(),
        mode,
        periods,
        treatment,
        disbursement,
        first,
        dueDate(first, every, repayments));
  }

  /** Due dates are anchored on the first repayment so month-end days do not drift. */
  static LocalDate dueDate(LocalDate first, int every, int period) {
    return first.plusMonths((long) (period - 1) * every);
  }

  private static String plain(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }
}
