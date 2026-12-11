/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.PolicyReference;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;

/**
 * One typed, read-only quotation schedule contract shared by fixed payments (PF) and decreasing
 * payments (PD). A preview always contains exactly one schedule, for the selected type.
 */
public final class CreditAmortizationPreviewData {
  private CreditAmortizationPreviewData() {}

  /** Whether a schedule component was determined from a verified source. */
  public enum ComponentStatus {
    /** Calculated from verified configuration; amounts are present. */
    APPLIED,
    /** Nothing of this kind is due; amounts are zero. */
    NOT_APPLICABLE,
    /** Due but not verifiable; amounts and every total that depends on them are null. */
    UNAVAILABLE
  }

  /** What the PF level installment amortizes. */
  public enum InstallmentBasis {
    PRINCIPAL_AND_INTEREST,
    /** The simulator annuity: principal, interest and VAT on interest form one level amount. */
    PRINCIPAL_INTEREST_AND_VAT
  }

  public enum NativeComparisonStatus {
    /** The native calculation reproduces every due date, principal and interest amount. */
    MATCHED,
    MISMATCHED,
    /** The quotation uses behavior native Fineract cannot express, so nothing was compared. */
    NOT_EQUIVALENT,
    /** The quotation is incomplete, so nothing was compared. */
    NOT_COMPARED,
    /** Native Fineract could not calculate the equivalent schedule. */
    UNAVAILABLE
  }

  /** Three separate statements; none of them implies another. */
  public enum ExecutionCapability {
    QUOTATION_SUPPORTED,
    NATIVE_SCHEDULE_VERIFIED,
    FINANCIAL_EXECUTION_SUPPORTED
  }

  /**
   * Financing inputs are the PR 02 contract. Optional terms default to the effective policy version
   * and are checked against its bounds and override switches; the financed principal is never
   * accepted from the client.
   *
   * @param financingPreviewHash the financing preview the client displayed; a different current
   *     result is rejected as a conflict
   * @param graceMode confirms the policy grace behavior; it cannot change it
   * @param deferredInterestTreatment confirms the policy treatment; it cannot change it
   */
  public record Request(
      CreditFinancingPreviewData.Request financing,
      String financingPreviewHash,
      AmortizationType amortizationType,
      BigDecimal annualInterestRate,
      Integer numberOfRepayments,
      Integer repaymentEvery,
      RepaymentFrequency repaymentFrequency,
      Integer principalGracePeriods,
      GraceMode graceMode,
      DeferredInterestTreatment deferredInterestTreatment,
      LocalDate expectedDisbursementDate,
      LocalDate firstRepaymentDate,
      List<CreditBonusAssessment.Selection> bonuses) {
    public Request(
        CreditFinancingPreviewData.Request financing,
        String financingPreviewHash,
        AmortizationType amortizationType,
        BigDecimal annualInterestRate,
        Integer numberOfRepayments,
        Integer repaymentEvery,
        RepaymentFrequency repaymentFrequency,
        Integer principalGracePeriods,
        GraceMode graceMode,
        DeferredInterestTreatment deferredInterestTreatment,
        LocalDate expectedDisbursementDate,
        LocalDate firstRepaymentDate) {
      this(
          financing,
          financingPreviewHash,
          amortizationType,
          annualInterestRate,
          numberOfRepayments,
          repaymentEvery,
          repaymentFrequency,
          principalGracePeriods,
          graceMode,
          deferredInterestTreatment,
          expectedDisbursementDate,
          firstRepaymentDate,
          null);
    }
  }

  /** The terms the schedule was calculated with, after policy defaults and bounds. */
  public record Terms(
      AmortizationType amortizationType,
      DayCountConvention dayCountConvention,
      BigDecimal annualInterestRate,
      int numberOfRepayments,
      int repaymentEvery,
      RepaymentFrequency repaymentFrequency,
      GraceMode graceMode,
      int principalGracePeriods,
      DeferredInterestTreatment deferredInterestTreatment,
      LocalDate expectedDisbursementDate,
      LocalDate firstRepaymentDate,
      LocalDate maturityDate) {}

  /**
   * @param rate a percentage, e.g. 16 for 16%, or null when not applied
   * @param source where the rate comes from, e.g. NATIVE_TAX_GROUP:31
   */
  public record Component(ComponentStatus status, BigDecimal rate, String source, String detail) {}

  /**
   * One repayment period. totalPayment = principal + interest + deferredInterest + interestVat +
   * otherCharges; it is null when a component is unavailable.
   *
   * @param days the day count the interest used (30 per month under THIRTY_360)
   * @param interestAccrued interest generated in the period, whether payable now or deferred
   * @param interest current-period interest payable in this installment
   * @param deferredInterest deferred grace interest collected in this installment
   * @param capitalizedInterest deferred interest added to principal at the end of this period
   * @param waivedInterest deferred interest forgiven at the end of this period
   * @param deferredInterestBalance accrued interest still unpaid after this period
   */
  public record Period(
      int period,
      LocalDate fromDate,
      LocalDate dueDate,
      int days,
      boolean grace,
      BigDecimal openingPrincipal,
      BigDecimal principal,
      BigDecimal interestAccrued,
      BigDecimal interest,
      BigDecimal deferredInterest,
      BigDecimal interestVat,
      BigDecimal otherCharges,
      BigDecimal totalPayment,
      BigDecimal capitalizedInterest,
      BigDecimal waivedInterest,
      BigDecimal closingPrincipal,
      BigDecimal deferredInterestBalance) {}

  /**
   * Sums of the period columns. interestAccrued = interest + deferredInterest + capitalizedInterest
   * + waivedInterest, and principal = financed principal + capitalizedInterest.
   */
  public record Totals(
      BigDecimal principal,
      BigDecimal interestAccrued,
      BigDecimal interest,
      BigDecimal deferredInterest,
      BigDecimal capitalizedInterest,
      BigDecimal waivedInterest,
      BigDecimal interestVat,
      BigDecimal otherCharges,
      BigDecimal payments,
      BigDecimal finalOutstandingPrincipal,
      BigDecimal finalDeferredInterestBalance) {}

  /**
   * @param financedPrincipal the total financed principal of the financing preview
   * @param amortizedPrincipal the principal amortized after grace, including capitalized interest
   * @param installmentBasis PF only
   * @param levelInstallment PF only: the level principal-and-interest (and VAT) amount
   * @param fixedInstallment PF only: the total payment of a regular post-grace period; null when a
   *     component is unavailable
   * @param principalInstallment PD only: the fixed principal portion
   * @param finalInstallmentCorrection how far the last principal differs from the regular amount
   *     because of rounding
   */
  public record Schedule(
      Terms terms,
      BigDecimal financedPrincipal,
      BigDecimal amortizedPrincipal,
      InstallmentBasis installmentBasis,
      BigDecimal levelInstallment,
      BigDecimal fixedInstallment,
      BigDecimal principalInstallment,
      BigDecimal finalInstallmentCorrection,
      Component interestVat,
      Component otherCharges,
      List<Period> periods,
      Totals totals) {}

  /** A value that differs from the native calculation; dates and amounts as plain strings. */
  public record Difference(int period, String field, String quoted, String nativeValue) {}

  /**
   * Native principal and interest compared with the quotation; native interest is compared with
   * interest + deferredInterest. VAT and other charges have no native counterpart.
   *
   * @param differences at most {@link #MAXIMUM_DIFFERENCES} of differenceCount
   */
  public record NativeComparison(
      NativeComparisonStatus status,
      int nativeAmortizationMethod,
      List<String> reasons,
      int comparedPeriods,
      int differenceCount,
      List<Difference> differences,
      FullComparison fullComparison) {
    public NativeComparison(
        NativeComparisonStatus status,
        int nativeAmortizationMethod,
        List<String> reasons,
        int comparedPeriods,
        int differenceCount,
        List<Difference> differences) {
      this(
          status,
          nativeAmortizationMethod,
          reasons,
          comparedPeriods,
          differenceCount,
          differences,
          null);
    }

    public static final int MAXIMUM_DIFFERENCES = 20;
  }

  public record FullComparison(
      NativeComparisonStatus status,
      String nativeScheduleHash,
      List<String> reasons,
      int differenceCount,
      List<Difference> differences) {}

  public record CapabilityStatus(
      ExecutionCapability capability, boolean satisfied, List<String> reasons) {}

  /**
   * @param schedule null only when the financing preview could not determine the principal
   * @param blockers schedule blockers; the financing preview carries its own
   */
  public record Preview(
      long loanProductId,
      long clientId,
      String currencyCode,
      int currencyDigits,
      String roundingMode,
      LocalDate businessDate,
      PolicyReference policy,
      CreditFinancingPreviewData.Preview financing,
      Terms terms,
      Schedule schedule,
      NativeComparison nativeComparison,
      List<CapabilityStatus> capabilities,
      boolean complete,
      List<Blocker> blockers,
      String previewHash) {}

  /** The native loan terms that would reproduce the quotation's principal and interest. */
  public record NativeTerms(
      long loanProductId,
      long clientId,
      BigDecimal principal,
      int numberOfRepayments,
      int repaymentEvery,
      BigDecimal interestRatePerPeriod,
      int interestRateFrequencyType,
      int amortizationMethod,
      int interestCalculationPeriodType,
      int graceOnPrincipalPayment,
      int graceOnInterestPayment,
      int graceOnInterestCharged,
      LocalDate submittedOnDate,
      LocalDate expectedDisbursementDate,
      LocalDate firstRepaymentDate) {}

  public record NativePeriod(
      int period,
      LocalDate dueDate,
      BigDecimal principal,
      BigDecimal interest,
      BigDecimal fees,
      BigDecimal totalPayment,
      BigDecimal closingPrincipal) {
    public NativePeriod(int period, LocalDate dueDate, BigDecimal principal, BigDecimal interest) {
      this(period, dueDate, principal, interest, null, null, null);
    }
  }

  /** periods is null when native Fineract could not calculate; detail then says why. */
  public record NativeSchedule(
      List<NativePeriod> periods, String detail, BigDecimal disbursedPrincipal) {
    public NativeSchedule(List<NativePeriod> periods, String detail) {
      this(periods, detail, null);
    }
  }
}
