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
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeCategory;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.VatAmountMode;

/** Typed, read-only financing preview contract for one quotation. */
public final class CreditFinancingPreviewData {
  private CreditFinancingPreviewData() {}

  public enum AdjustmentDirection {
    INCREASE,
    DECREASE
  }

  public enum DownPaymentSource {
    PERCENTAGE,
    AMOUNT,
    PERCENTAGE_AND_AMOUNT,
    POLICY_DEFAULT,
    NOT_REQUIRED
  }

  /** What a percentage charge was applied to. */
  public enum CalculationBase {
    NOT_APPLICABLE,
    BASE_AMOUNT_TO_FINANCE,
    TOTAL_FINANCED_PRINCIPAL
  }

  public enum BlockerType {
    /** Mandatory evidence is missing or cannot be verified from an authoritative source. */
    EVIDENCE,
    /** The native configuration differs from, or limits, the published policy. */
    NATIVE,
    /** An externally supplied reference amount does not reconcile with the calculation. */
    RECONCILIATION,
    /** Native Fineract cannot execute this part of the policy. */
    EXECUTION
  }

  public record Adjustment(
      String code, AdjustmentDirection direction, BigDecimal amount, String approvalReference) {}

  public record FeeSelection(String code, FeeTreatment treatment) {}

  /**
   * Balances are never accepted from the client: renewal settlements and collateral balances come
   * from native accounts referenced by ID.
   */
  public record Request(
      Long loanProductId,
      Long clientId,
      String currencyCode,
      Long policyVersion,
      BigDecimal quotationAmount,
      BigDecimal downPaymentAmount,
      BigDecimal downPaymentPercentage,
      Long renewalLoanId,
      BigDecimal expectedRenewalSettlement,
      List<Long> collateralSavingsAccountIds,
      List<Adjustment> adjustments,
      List<FeeSelection> fees,
      BigDecimal referenceAmountToDisburse) {}

  public record PolicyReference(
      long loanProductId,
      long version,
      String policyHash,
      LocalDate effectiveFrom,
      String productCode) {}

  /** Native payoff of the loan being renewed; settlementAmount is null when unavailable. */
  public record RenewalEvidence(
      long loanId,
      long loanProductId,
      BigDecimal settlementAmount,
      LocalDate asOf,
      String source) {}

  public record CollateralEvidence(
      long savingsAccountId, long savingsProductId, BigDecimal availableBalance, String source) {}

  public record AdjustmentLine(
      String code,
      AdjustmentDirection direction,
      BigDecimal amount,
      String approvalReference,
      boolean approvalVerified) {}

  /** One policy fee; amount is null when it cannot be determined at origination. */
  public record ChargeLine(
      String code,
      long chargeId,
      String name,
      FeeCategory category,
      FeeRecurrence recurrence,
      FeeTreatment treatment,
      int nativeCalculationType,
      BigDecimal rate,
      CalculationBase calculationBase,
      BigDecimal baseAmount,
      BigDecimal amount,
      boolean vatApplicable) {}

  public enum FeeCollection {
    FINANCED_UPFRONT,
    DISBURSEMENT_DEDUCTION,
    PAID_SEPARATELY,
    REPAYMENT_INSTALLMENT,
    EXCLUDED
  }

  /**
   * Coverage date and collection date differ when fees are prepaid or collected in installments.
   */
  public record FeeAssessment(
      String code,
      long chargeId,
      FeeCategory category,
      FeeRecurrence recurrence,
      int coverageYear,
      LocalDate coverageFrom,
      LocalDate collectionDate,
      FeeCollection collection,
      BigDecimal calculationBase,
      Long taxGroupId,
      BigDecimal vatRate,
      VatAmountMode vatAmountMode,
      BigDecimal feeAmount,
      BigDecimal feeVat,
      BigDecimal total,
      CreditBonusAssessment.Applied bonus,
      BigDecimal originalFeeAmount,
      BigDecimal originalFeeVat,
      BigDecimal originalTotal) {}

  /** An explicit arithmetic step; result is the running total after the step. */
  public record ReconciliationLine(
      String step, String operation, BigDecimal amount, BigDecimal result) {}

  public record Blocker(
      String code, BlockerType type, String field, String detail, BigDecimal amount) {}

  /**
   * Separate figures that are never interchangeable. Values that depend on unavailable evidence are
   * null.
   */
  public record Amounts(
      BigDecimal quotationAmount,
      BigDecimal downPaymentAmount,
      BigDecimal downPaymentPercentage,
      BigDecimal renewalSettlementAmount,
      BigDecimal approvedAdjustmentsNet,
      BigDecimal baseAmountToFinance,
      BigDecimal financedCharges,
      BigDecimal totalFinancedPrincipal,
      BigDecimal grossDisbursement,
      BigDecimal customerPaidDeductions,
      BigDecimal netCustomerProceeds,
      BigDecimal separatelyPaidCosts,
      BigDecimal requiredLiquidCollateral,
      BigDecimal verifiedLiquidCollateral,
      BigDecimal liquidCollateralShortfall) {}

  public record Preview(
      long loanProductId,
      long clientId,
      String currencyCode,
      int currencyDigits,
      String roundingMode,
      LocalDate businessDate,
      PolicyReference policy,
      DownPaymentSource downPaymentSource,
      Amounts amounts,
      RenewalEvidence renewal,
      List<CollateralEvidence> collateral,
      List<AdjustmentLine> adjustments,
      List<ChargeLine> charges,
      List<FeeAssessment> feeAssessments,
      List<ReconciliationLine> reconciliation,
      boolean complete,
      boolean readyForOrigination,
      List<Blocker> blockers,
      String previewHash) {}
}
