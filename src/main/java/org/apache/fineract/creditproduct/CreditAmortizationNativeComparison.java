/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Difference;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.FullComparison;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparison;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativePeriod;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;

/**
 * Decides whether native Fineract can express a quotation and compares the two schedules. A match
 * proves only that native principal, interest and due dates agree; VAT and other charges have no
 * native counterpart and never count as verified.
 */
public final class CreditAmortizationNativeComparison {
  /** Native PeriodFrequencyType values for the interest rate period. */
  static final int MONTHS = 2;

  static final int YEARS = 3;

  /** Native InterestCalculationPeriodMethod values. */
  static final int DAILY = 0;

  static final int SAME_AS_REPAYMENT_PERIOD = 1;

  /** Native loans store the rate per period with six decimals. */
  static final int NATIVE_RATE_SCALE = 6;

  private CreditAmortizationNativeComparison() {}

  /**
   * Why native Fineract cannot reproduce the quotation's principal and interest; empty if it can.
   */
  public static List<String> nonEquivalence(Schedule s) {
    List<String> reasons = new ArrayList<>();
    var t = s.terms();
    if (t.amortizationType() == AmortizationType.PF
        && s.interestVat().status() == ComponentStatus.APPLIED)
      reasons.add("PF_LEVEL_INSTALLMENT_INCLUDES_VAT");
    // Native interest-payment grace collects deferred interest inside the first post-grace EMI
    // (principal = EMI - interest - deferred) and refuses terms where it exceeds the EMI; PF adds
    // it
    // on top of the level installment instead.
    if (t.amortizationType() == AmortizationType.PF
        && t.deferredInterestTreatment() == DeferredInterestTreatment.COLLECT_AT_FIRST_INSTALLMENT)
      reasons.add("PF_DEFERRED_INTEREST_OUTSIDE_NATIVE_EMI");
    if (t.deferredInterestTreatment() == DeferredInterestTreatment.DISTRIBUTE_EVENLY)
      reasons.add("DEFERRED_INTEREST_DISTRIBUTION_NOT_NATIVE");
    if (t.deferredInterestTreatment() == DeferredInterestTreatment.CAPITALIZE)
      reasons.add("GRACE_INTEREST_CAPITALIZATION_NOT_NATIVE");
    return List.copyOf(reasons);
  }

  /**
   * The native loan terms a loan officer would enter: the rate in the product's rate period,
   * principal grace, interest-payment grace for deferred interest and interest-free grace for
   * waived interest.
   */
  public static NativeTerms terms(
      Schedule s, NativeLoanProduct product, long clientId, LocalDate submittedOn) {
    var t = s.terms();
    boolean monthly = Objects.equals(product.interestPeriodFrequency(), MONTHS);
    BigDecimal rate =
        monthly
            ? t.annualInterestRate()
                .divide(BigDecimal.valueOf(12), NATIVE_RATE_SCALE, RoundingMode.HALF_UP)
            : t.annualInterestRate();
    int grace = t.principalGracePeriods();
    return new NativeTerms(
        product.loanProductId(),
        clientId,
        s.financedPrincipal(),
        t.numberOfRepayments(),
        t.repaymentEvery(),
        rate,
        monthly ? MONTHS : YEARS,
        t.amortizationType().nativeAmortizationMethod(),
        t.dayCountConvention() == DayCountConvention.THIRTY_360 ? SAME_AS_REPAYMENT_PERIOD : DAILY,
        grace,
        t.graceMode() == GraceMode.ZERO_PAYMENT ? grace : 0,
        t.deferredInterestTreatment() == DeferredInterestTreatment.WAIVE ? grace : 0,
        submittedOn,
        t.expectedDisbursementDate(),
        t.firstRepaymentDate());
  }

  /**
   * A native rate per period that cannot hold the annual rate exactly is a known source of drift.
   */
  static List<String> notes(Schedule s, NativeTerms terms) {
    if (terms.interestRateFrequencyType() == MONTHS
        && terms
                .interestRatePerPeriod()
                .multiply(BigDecimal.valueOf(12))
                .compareTo(s.terms().annualInterestRate())
            != 0)
      return List.of(
          "NATIVE_RATE_PER_PERIOD_ROUNDED:" + terms.interestRatePerPeriod().toPlainString());
    return List.of();
  }

  public static NativeComparison compare(Schedule s, NativeTerms terms, NativeSchedule n) {
    int method = s.terms().amortizationType().nativeAmortizationMethod();
    List<String> notes = notes(s, terms);
    if (n.periods() == null) {
      List<String> reasons = new ArrayList<>(notes);
      reasons.addFirst(n.detail() == null ? "NATIVE_SCHEDULE_UNAVAILABLE" : n.detail());
      return new NativeComparison(
          NativeComparisonStatus.UNAVAILABLE, method, List.copyOf(reasons), 0, 0, List.of());
    }
    int digits = s.financedPrincipal().scale();
    List<Difference> differences = new ArrayList<>();
    int count = 0;
    var quoted = s.periods();
    List<NativePeriod> periods = n.periods();
    if (quoted.size() != periods.size()) {
      count++;
      differences.add(
          new Difference(
              0, "periods", String.valueOf(quoted.size()), String.valueOf(periods.size())));
    }
    int compared = Math.min(quoted.size(), periods.size());
    for (int i = 0; i < compared; i++) {
      var q = quoted.get(i);
      var p = periods.get(i);
      if (!q.dueDate().equals(p.dueDate())) {
        count++;
        add(
            differences,
            q.period(),
            "dueDate",
            q.dueDate().toString(),
            String.valueOf(p.dueDate()));
      }
      BigDecimal principal = amount(p.principal(), digits);
      if (q.principal().compareTo(principal) != 0) {
        count++;
        add(
            differences,
            q.period(),
            "principal",
            q.principal().toPlainString(),
            principal.toPlainString());
      }
      // Native collects deferred grace interest as interest of the installment.
      BigDecimal interest = q.interest().add(q.deferredInterest());
      BigDecimal nativeInterest = amount(p.interest(), digits);
      if (interest.compareTo(nativeInterest) != 0) {
        count++;
        add(
            differences,
            q.period(),
            "interest",
            interest.toPlainString(),
            nativeInterest.toPlainString());
      }
    }
    return new NativeComparison(
        count == 0 ? NativeComparisonStatus.MATCHED : NativeComparisonStatus.MISMATCHED,
        method,
        notes,
        compared,
        count,
        List.copyOf(differences));
  }

  /**
   * The original comparison is retained for existing preview callers. Origination also requires
   * native values for every remaining financial column and reproducible charge terms.
   */
  static NativeComparison compareFinancialColumns(
      Schedule schedule,
      NativeTerms terms,
      NativeSchedule nativeSchedule,
      CreditFinancingPreviewData.Preview financing,
      NativeLoanProduct product) {
    var core = compare(schedule, terms, nativeSchedule);
    if (nativeSchedule.periods() == null) return core;
    var differences = new ArrayList<>(core.differences());
    var reasons = new LinkedHashSet<>(core.reasons());
    int count =
        core.differenceCount()
            + compareColumn(
                differences,
                reasons,
                0,
                "grossDisbursement",
                financing.amounts().grossDisbursement(),
                nativeSchedule.disbursedPrincipal());
    if (!"CUMULATIVE".equals(product.loanScheduleType())
        || product.interestRecalculationEnabled()
        || product.multipleDisbursals()
        || product.nativeDownPaymentEnabled()
        || product.floatingInterestRate()
        || product.equalAmortization()) reasons.add("NATIVE_PRODUCT_FEATURES_UNVERIFIED");
    if (!Objects.equals(
            product.daysInMonth(), schedule.terms().dayCountConvention().nativeDaysInMonth())
        || !Objects.equals(
            product.daysInYear(), schedule.terms().dayCountConvention().nativeDaysInYear()))
      reasons.add("NATIVE_DAY_COUNT_MISMATCH");
    if (financing.feeAssessments().stream()
        .anyMatch(
            f ->
                f.total() != null
                    && f.total().signum() != 0
                    && f.collection() != CreditFinancingPreviewData.FeeCollection.EXCLUDED))
      reasons.add("NATIVE_QUOTED_CHARGE_TERMS_UNVERIFIED");
    if (financing.blockers().stream()
        .anyMatch(b -> b.code().equals("NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION")))
      reasons.add("NATIVE_PRODUCT_CONFIGURATION_CHANGED");
    var feeVat = new java.util.HashMap<LocalDate, BigDecimal>();
    for (var fee : financing.feeAssessments())
      if (fee.collection() == CreditFinancingPreviewData.FeeCollection.REPAYMENT_INSTALLMENT)
        feeVat.merge(fee.collectionDate(), fee.feeVat(), BigDecimal::add);
    for (int i = 0; i < core.comparedPeriods(); i++) {
      var q = schedule.periods().get(i);
      var p = nativeSchedule.periods().get(i);
      if (q.period() != p.period()) {
        count++;
        add(
            differences,
            q.period(),
            "period",
            String.valueOf(q.period()),
            String.valueOf(p.period()));
      }
      if (q.deferredInterest().signum() != 0 || q.deferredInterestBalance().signum() != 0) {
        reasons.add("NATIVE_GRACE_INTEREST_BREAKDOWN_UNAVAILABLE");
        count +=
            compareColumn(
                differences, reasons, q.period(), "graceInterest", q.deferredInterest(), null);
      }
      var taxOnFees = feeVat.getOrDefault(q.dueDate(), BigDecimal.ZERO);
      var vat = q.interestVat().add(taxOnFees);
      if (vat.signum() != 0) {
        reasons.add("NATIVE_INSTALLMENT_VAT_UNAVAILABLE");
        count += compareColumn(differences, reasons, q.period(), "vat", vat, null);
      }
      count +=
          compareColumn(
              differences,
              reasons,
              q.period(),
              "fees",
              q.otherCharges().subtract(taxOnFees),
              p.fees());
      count +=
          compareColumn(
              differences, reasons, q.period(), "totalPayment", q.totalPayment(), p.totalPayment());
      count +=
          compareColumn(
              differences,
              reasons,
              q.period(),
              "closingBalance",
              q.closingPrincipal(),
              p.closingPrincipal());
    }
    var full =
        new FullComparison(
            count != 0
                ? NativeComparisonStatus.MISMATCHED
                : reasons.isEmpty()
                    ? NativeComparisonStatus.MATCHED
                    : NativeComparisonStatus.NOT_EQUIVALENT,
            CreditProductJson.sha256(CreditProductJson.JSON.toJson(nativeSchedule)),
            List.copyOf(reasons),
            count,
            List.copyOf(differences));
    return new NativeComparison(
        core.status(),
        core.nativeAmortizationMethod(),
        core.reasons(),
        core.comparedPeriods(),
        core.differenceCount(),
        core.differences(),
        full);
  }

  private static int compareColumn(
      List<Difference> differences,
      java.util.Set<String> reasons,
      int period,
      String field,
      BigDecimal quoted,
      BigDecimal nativeValue) {
    if (nativeValue == null) {
      reasons.add("NATIVE_PERIOD_COLUMN_UNAVAILABLE:" + field);
      add(differences, period, field, quoted.toPlainString(), null);
      return 1;
    }
    if (quoted.compareTo(nativeValue) == 0) return 0;
    add(differences, period, field, quoted.toPlainString(), nativeValue.toPlainString());
    return 1;
  }

  private static void add(
      List<Difference> differences, int period, String field, String quoted, String value) {
    if (differences.size() < NativeComparison.MAXIMUM_DIFFERENCES)
      differences.add(new Difference(period, field, quoted, value));
  }

  /** Native amounts carry the currency scale or more; a missing amount is zero. */
  private static BigDecimal amount(BigDecimal value, int digits) {
    return value == null
        ? BigDecimal.ZERO.setScale(digits)
        : value.stripTrailingZeros().scale() <= digits
            ? value.setScale(digits, RoundingMode.UNNECESSARY)
            : value;
  }
}
