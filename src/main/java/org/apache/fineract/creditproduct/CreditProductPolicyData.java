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
import java.util.Map;

/**
 * Unified CSAF / C.Simple / Auto credit product policy contracts. A policy is plugin metadata
 * linked to one native Fineract loan product; native Fineract stays the financial authority and
 * nothing here executes or posts financial transactions.
 */
public final class CreditProductPolicyData {
  private CreditProductPolicyData() {}

  public enum CreditLine {
    CSAF,
    C_SIMPLE,
    AUTO
  }

  public enum CustomerType {
    NATURAL_PERSON,
    LEGAL_ENTITY
  }

  /**
   * Mutually exclusive per quotation/account. PF (fixed payments) maps to native
   * AmortizationMethod.EQUAL_INSTALLMENTS (ordinal 1); PD (decreasing payments) maps to native
   * AmortizationMethod.EQUAL_PRINCIPAL (ordinal 0). The mapping never converts one into the other.
   */
  public enum AmortizationType {
    PF(1),
    PD(0);

    private final int nativeAmortizationMethod;

    AmortizationType(int nativeAmortizationMethod) {
      this.nativeAmortizationMethod = nativeAmortizationMethod;
    }

    public int nativeAmortizationMethod() {
      return nativeAmortizationMethod;
    }
  }

  /** Native InterestMethod ordinals: DECLINING_BALANCE=0, FLAT=1. */
  public enum InterestMethod {
    DECLINING_BALANCE(0),
    FLAT(1);

    private final int nativeValue;

    InterestMethod(int nativeValue) {
      this.nativeValue = nativeValue;
    }

    public int nativeValue() {
      return nativeValue;
    }
  }

  /** Native days_in_month_enum / days_in_year_enum pairs. */
  public enum DayCountConvention {
    THIRTY_360(30, 360),
    ACTUAL_360(1, 360),
    ACTUAL_365(1, 365),
    ACTUAL_ACTUAL(1, 1);

    private final int nativeDaysInMonth;
    private final int nativeDaysInYear;

    DayCountConvention(int nativeDaysInMonth, int nativeDaysInYear) {
      this.nativeDaysInMonth = nativeDaysInMonth;
      this.nativeDaysInYear = nativeDaysInYear;
    }

    public int nativeDaysInMonth() {
      return nativeDaysInMonth;
    }

    public int nativeDaysInYear() {
      return nativeDaysInYear;
    }
  }

  /** Native PeriodFrequencyType ordinals as stored in repayment_period_frequency_enum. */
  public enum RepaymentFrequency {
    DAYS(0),
    WEEKS(1),
    MONTHS(2),
    SEMI_MONTHLY(6);

    private final int nativeValue;

    RepaymentFrequency(int nativeValue) {
      this.nativeValue = nativeValue;
    }

    public int nativeValue() {
      return nativeValue;
    }
  }

  /** NONE: no grace; INTEREST_ONLY: interest (and VAT) collected; ZERO_PAYMENT: nothing due. */
  public enum GraceMode {
    NONE,
    INTEREST_ONLY,
    ZERO_PAYMENT
  }

  /** How interest accrued during a zero-payment grace is recovered. */
  public enum DeferredInterestTreatment {
    NOT_APPLICABLE,
    COLLECT_AT_FIRST_INSTALLMENT,
    DISTRIBUTE_EVENLY,
    CAPITALIZE,
    WAIVE
  }

  /** Approved only when selected in the effective published policy. */
  public enum TirConvention {
    DATED_ACTUAL_365_FIXED
  }

  public enum DownPaymentInputMode {
    PERCENTAGE,
    AMOUNT
  }

  public enum FeeCategory {
    ORIGINATION_COMMISSION,
    LIFE_INSURANCE,
    TRUST_ACCEPTANCE,
    TRUST_ANNUAL_ADMINISTRATION,
    EXECUTOR_FEE,
    MEDIATION_AGREEMENT,
    TAX_APPRAISAL,
    COMMERCIAL_APPRAISAL,
    NOTARY_FEES,
    PUBLIC_REGISTRY,
    GPS_FIRST_YEAR,
    GPS_SUBSEQUENT_YEARS,
    PROPERTY_INSURANCE,
    OTHER
  }

  /** FINANCED is added to principal; the others are customer-paid and never financed. */
  public enum FeeTreatment {
    FINANCED,
    DEDUCTED_FROM_DISBURSEMENT,
    PAID_SEPARATELY
  }

  public enum VatAmountMode {
    TAX_INCLUSIVE,
    TAX_EXCLUSIVE
  }

  public enum FeeRecurrence {
    ONE_TIME,
    ANNUAL
  }

  public enum AnnualFeeFinancing {
    NOT_APPLICABLE,
    FINANCE_FULL_TERM,
    CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT,
    FINANCE_FIRST_YEAR_ONLY,
    EXCLUDE_FUTURE_YEARS
  }

  public enum LiquidCollateralBasis {
    BASE_AMOUNT_TO_FINANCE,
    TOTAL_FINANCED_PRINCIPAL
  }

  public enum LtvExposureBasis {
    QUOTATION_AMOUNT,
    BASE_AMOUNT_TO_FINANCE,
    TOTAL_FINANCED_PRINCIPAL,
    GROSS_DISBURSEMENT,
    NET_CUSTOMER_PROCEEDS
  }

  public record CreditLineLimit(CreditLine creditLine, BigDecimal maximumFinancedPrincipal) {}

  public enum BonusType {
    COMMISSION_DISCOUNT,
    LIFE_INSURANCE_BONUS
  }

  public enum Status {
    UNCONFIGURED,
    DRAFT
  }

  /** CONFIGURATION blocks publication; EXECUTION is a native gap carried into every version. */
  public enum BlockerType {
    CONFIGURATION,
    EXECUTION
  }

  public enum VersionStatus {
    SCHEDULED,
    EFFECTIVE,
    SUPERSEDED
  }

  /** Annual nominal percentages, e.g. 20 means 20% per year. */
  public record InterestRatePolicy(
      BigDecimal defaultAnnualRate,
      BigDecimal minimumAnnualRate,
      BigDecimal maximumAnnualRate,
      InterestMethod interestMethod,
      DayCountConvention dayCountConvention) {}

  public record TermPolicy(
      Integer defaultNumberOfRepayments,
      Integer minimumNumberOfRepayments,
      Integer maximumNumberOfRepayments,
      Integer repaymentEvery,
      RepaymentFrequency repaymentFrequency) {}

  /** Exactly one grace policy per supported amortization type. */
  public record GracePolicy(
      AmortizationType amortizationType,
      GraceMode graceMode,
      Integer principalGracePeriods,
      Integer interestPaymentGracePeriods,
      Integer maximumPrincipalGracePeriods,
      DeferredInterestTreatment deferredInterestTreatment) {}

  /** Percentages are of the quotation amount; amounts are in the product currency. */
  public record DownPaymentPolicy(
      Boolean required,
      BigDecimal defaultPercentage,
      BigDecimal minimumPercentage,
      BigDecimal maximumPercentage,
      BigDecimal minimumAmount,
      BigDecimal maximumAmount,
      List<DownPaymentInputMode> inputModes) {}

  /** Renewal payoffs are always native evidence; this policy only scopes eligibility. */
  public record RenewalPolicy(
      Boolean allowed,
      List<Long> eligibleLoanProductIds,
      BigDecimal maximumShareOfQuotationPercentage) {}

  /** References an existing native loan charge (m_charge, applies-to LOAN). */
  public record FeePolicy(
      String code,
      FeeCategory category,
      Long chargeId,
      FeeRecurrence recurrence,
      FeeTreatment defaultTreatment,
      List<FeeTreatment> allowedTreatments,
      AnnualFeeFinancing annualFinancing,
      Boolean vatApplicable,
      VatAmountMode vatAmountMode) {
    public FeePolicy(
        String code,
        FeeCategory category,
        Long chargeId,
        FeeRecurrence recurrence,
        FeeTreatment defaultTreatment,
        List<FeeTreatment> allowedTreatments,
        AnnualFeeFinancing annualFinancing,
        Boolean vatApplicable) {
      this(
          code,
          category,
          chargeId,
          recurrence,
          defaultTreatment,
          allowedTreatments,
          annualFinancing,
          vatApplicable,
          null);
    }
  }

  /** References a native tax group (m_tax_group) whose components carry the VAT rate. */
  public record VatPolicy(Long taxGroupId, Boolean applyToInterest, Boolean applyToFees) {}

  /**
   * Native penalty loan charges (m_charge, applies-to LOAN, is_penalty) the business approved as
   * moratory (late) interest. No penalty is treated as late interest unless listed here; VAT on it
   * is whatever native Fineract recorded for the charge's tax group.
   */
  public record LateInterestPolicy(List<Long> penaltyChargeIds) {}

  /** LTV and liquid (TCG) collateral rules; savings products scope eligible TCG accounts. */
  public record CollateralPolicy(
      BigDecimal maximumLoanToValuePercentage,
      BigDecimal liquidCollateralPercentage,
      LiquidCollateralBasis liquidCollateralBasis,
      List<Long> eligibleCollateralSavingsProductIds,
      LtvExposureBasis ltvExposureBasis) {
    public CollateralPolicy(
        BigDecimal maximumLoanToValuePercentage,
        BigDecimal liquidCollateralPercentage,
        LiquidCollateralBasis liquidCollateralBasis,
        List<Long> eligibleCollateralSavingsProductIds) {
      this(
          maximumLoanToValuePercentage,
          liquidCollateralPercentage,
          liquidCollateralBasis,
          eligibleCollateralSavingsProductIds,
          null);
    }
  }

  public record BonusPolicy(
      String code, BonusType type, BigDecimal maximumPercentage, Boolean requiresAuthorization) {}

  /** Which product defaults a quotation/account may override, always within policy bounds. */
  public record AccountOverrides(
      Boolean amortizationTypeSelectable,
      Boolean interestRateOverridable,
      Boolean numberOfRepaymentsOverridable,
      Boolean principalGraceOverridable,
      Boolean downPaymentOverridable) {}

  public record Policy(
      String productCode,
      String displayName,
      List<CreditLine> applicability,
      List<CustomerType> targetCustomerTypes,
      String currencyCode,
      List<AmortizationType> supportedAmortizationTypes,
      AmortizationType defaultAmortizationType,
      InterestRatePolicy interestRate,
      TermPolicy term,
      List<GracePolicy> gracePolicies,
      DownPaymentPolicy downPayment,
      RenewalPolicy renewal,
      List<FeePolicy> fees,
      VatPolicy vat,
      CollateralPolicy collateral,
      List<BonusPolicy> bonuses,
      AccountOverrides accountOverrides,
      TirConvention tirConvention,
      List<CreditLineLimit> creditLineLimits,
      LateInterestPolicy lateInterest) {
    public Policy(
        String productCode,
        String displayName,
        List<CreditLine> applicability,
        List<CustomerType> targetCustomerTypes,
        String currencyCode,
        List<AmortizationType> supportedAmortizationTypes,
        AmortizationType defaultAmortizationType,
        InterestRatePolicy interestRate,
        TermPolicy term,
        List<GracePolicy> gracePolicies,
        DownPaymentPolicy downPayment,
        RenewalPolicy renewal,
        List<FeePolicy> fees,
        VatPolicy vat,
        CollateralPolicy collateral,
        List<BonusPolicy> bonuses,
        AccountOverrides accountOverrides,
        TirConvention tirConvention,
        List<CreditLineLimit> creditLineLimits) {
      this(
          productCode,
          displayName,
          applicability,
          targetCustomerTypes,
          currencyCode,
          supportedAmortizationTypes,
          defaultAmortizationType,
          interestRate,
          term,
          gracePolicies,
          downPayment,
          renewal,
          fees,
          vat,
          collateral,
          bonuses,
          accountOverrides,
          tirConvention,
          creditLineLimits,
          null);
    }

    public Policy(
        String productCode,
        String displayName,
        List<CreditLine> applicability,
        List<CustomerType> targetCustomerTypes,
        String currencyCode,
        List<AmortizationType> supportedAmortizationTypes,
        AmortizationType defaultAmortizationType,
        InterestRatePolicy interestRate,
        TermPolicy term,
        List<GracePolicy> gracePolicies,
        DownPaymentPolicy downPayment,
        RenewalPolicy renewal,
        List<FeePolicy> fees,
        VatPolicy vat,
        CollateralPolicy collateral,
        List<BonusPolicy> bonuses,
        AccountOverrides accountOverrides,
        TirConvention tirConvention) {
      this(
          productCode,
          displayName,
          applicability,
          targetCustomerTypes,
          currencyCode,
          supportedAmortizationTypes,
          defaultAmortizationType,
          interestRate,
          term,
          gracePolicies,
          downPayment,
          renewal,
          fees,
          vat,
          collateral,
          bonuses,
          accountOverrides,
          tirConvention,
          null);
    }

    public Policy(
        String productCode,
        String displayName,
        List<CreditLine> applicability,
        List<CustomerType> targetCustomerTypes,
        String currencyCode,
        List<AmortizationType> supportedAmortizationTypes,
        AmortizationType defaultAmortizationType,
        InterestRatePolicy interestRate,
        TermPolicy term,
        List<GracePolicy> gracePolicies,
        DownPaymentPolicy downPayment,
        RenewalPolicy renewal,
        List<FeePolicy> fees,
        VatPolicy vat,
        CollateralPolicy collateral,
        List<BonusPolicy> bonuses,
        AccountOverrides accountOverrides) {
      this(
          productCode,
          displayName,
          applicability,
          targetCustomerTypes,
          currencyCode,
          supportedAmortizationTypes,
          defaultAmortizationType,
          interestRate,
          term,
          gracePolicies,
          downPayment,
          renewal,
          fees,
          vat,
          collateral,
          bonuses,
          accountOverrides,
          null);
    }
  }

  public record WriteRequest(Long expectedRevision, Policy policy) {}

  public record PublishRequest(Long expectedRevision, LocalDate effectiveFrom) {}

  /** Native override switches from m_product_loan_configurable_attributes; null when absent. */
  public record NativeOverrides(
      Boolean amortization, Boolean interestMethod, Boolean repaymentEvery, Boolean moratorium) {}

  /** Values as stored in core, including native enum ordinals. */
  public record NativeLoanProduct(
      long loanProductId,
      String name,
      String shortName,
      String currencyCode,
      int currencyDigits,
      Integer currencyMultiple,
      LocalDate startDate,
      LocalDate closeDate,
      BigDecimal defaultPrincipal,
      BigDecimal minimumPrincipal,
      BigDecimal maximumPrincipal,
      BigDecimal annualNominalInterestRate,
      BigDecimal nominalInterestRatePerPeriod,
      BigDecimal minimumNominalInterestRatePerPeriod,
      BigDecimal maximumNominalInterestRatePerPeriod,
      Integer interestPeriodFrequency,
      Integer interestMethod,
      Integer amortizationMethod,
      boolean equalAmortization,
      Integer repaymentEvery,
      Integer repaymentFrequency,
      Integer numberOfRepayments,
      Integer minimumNumberOfRepayments,
      Integer maximumNumberOfRepayments,
      Integer graceOnPrincipalPeriods,
      Integer graceOnInterestPeriods,
      Integer graceInterestFreePeriods,
      Integer daysInMonth,
      Integer daysInYear,
      String loanScheduleType,
      boolean interestRecalculationEnabled,
      boolean floatingInterestRate,
      boolean nativeDownPaymentEnabled,
      BigDecimal nativeDownPaymentPercentage,
      boolean holdGuaranteeFunds,
      BigDecimal mandatoryGuaranteePercentage,
      boolean multipleDisbursals,
      NativeOverrides overrides,
      List<Long> productChargeIds) {}

  public record NativeCharge(
      long chargeId,
      String name,
      String currencyCode,
      BigDecimal amount,
      int appliesTo,
      int chargeTime,
      int calculation,
      Integer paymentMode,
      boolean penalty,
      boolean active,
      BigDecimal minimumCap,
      BigDecimal maximumCap,
      Long taxGroupId) {}

  public record NativeTaxGroup(
      long taxGroupId, String name, BigDecimal activePercentage, int activeComponents) {}

  public record NativeProductReference(
      long productId, String name, String currencyCode, LocalDate closeDate) {}

  /** Everything the policy references, captured together so drift can be detected. */
  public record NativeContext(
      NativeLoanProduct product,
      List<NativeCharge> charges,
      NativeTaxGroup taxGroup,
      List<NativeProductReference> renewalLoanProducts,
      List<NativeProductReference> collateralSavingsProducts,
      List<NativeCharge> lateInterestCharges) {
    public NativeContext(
        NativeLoanProduct product,
        List<NativeCharge> charges,
        NativeTaxGroup taxGroup,
        List<NativeProductReference> renewalLoanProducts,
        List<NativeProductReference> collateralSavingsProducts) {
      this(product, charges, taxGroup, renewalLoanProducts, collateralSavingsProducts, null);
    }
  }

  public record Blocker(String code, BlockerType type, String field, String detail) {}

  /**
   * nativeExecutionReady is never true in PR 01: configuration persistence does not mean native
   * PF/PD execution exists.
   */
  public record Readiness(
      boolean policyValid,
      boolean configurationReady,
      boolean nativeExecutionReady,
      boolean nativeConfigurationChanged,
      List<Blocker> blockers) {}

  public record Capability(
      String feature,
      boolean configurationSupported,
      boolean nativeExecutionSupported,
      String detail) {}

  public record Template(
      List<Capability> capabilities,
      Map<String, List<String>> options,
      String readPermission,
      String updatePermission,
      String publishPermission,
      List<String> restrictions) {}

  public record VersionSummary(
      long version,
      long draftRevision,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      VersionStatus status,
      String policyHash,
      String publishedAtUtc) {}

  public record Configuration(
      long loanProductId,
      long revision,
      Status status,
      Policy policy,
      NativeContext nativeContext,
      Readiness readiness,
      VersionSummary latestVersion,
      VersionSummary effectiveVersion,
      List<Capability> capabilities) {}

  public record ValidationResult(
      long loanProductId,
      long currentRevision,
      Policy policy,
      NativeContext nativeContext,
      Readiness readiness) {}

  public record ReadinessResult(
      long loanProductId,
      long revision,
      Status status,
      boolean publishable,
      Readiness readiness,
      List<Capability> capabilities) {}

  /** An immutable published version. Historical references stay stable after draft edits. */
  public record Version(
      long loanProductId,
      long version,
      long draftRevision,
      LocalDate effectiveFrom,
      LocalDate effectiveTo,
      VersionStatus status,
      String productCode,
      String policyHash,
      long publishedBy,
      String publishedAtUtc,
      LocalDate businessDate,
      Policy policy,
      NativeContext nativeContext,
      Readiness readinessAtPublication) {}

  public record Audit(
      long loanProductId,
      String operation,
      long previousRevision,
      long revision,
      Long publishedVersion,
      LocalDate effectiveFrom,
      long actorId,
      String recordedAtUtc,
      LocalDate businessDate,
      List<String> changedFields,
      Policy previousPolicy,
      Policy newPolicy) {}
}
