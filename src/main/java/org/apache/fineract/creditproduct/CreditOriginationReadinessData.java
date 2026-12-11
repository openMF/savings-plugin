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
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.CapabilityStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparison;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Amounts;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.CollateralEvidence;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.PolicyReference;
import org.apache.fineract.creditproduct.CreditProductPolicyData.CreditLine;
import org.apache.fineract.creditproduct.CreditProductPolicyData.CustomerType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.LiquidCollateralBasis;
import org.apache.fineract.creditproduct.CreditProductPolicyData.LtvExposureBasis;

/** Read-only, versioned assessment of a reviewed cost quotation. */
public final class CreditOriginationReadinessData {
  private CreditOriginationReadinessData() {}

  public record Request(
      CreditAmortizationPreviewData.Request quotation,
      String costPreviewHash,
      CreditLine creditLine,
      String valuationReference,
      String previousAssessmentHash) {}

  public record Customer(long clientId, CustomerType type, boolean active, boolean eligible) {}

  public record Valuation(
      String reference,
      String currencyCode,
      BigDecimal appraisedValue,
      LocalDate effectiveFrom,
      LocalDate validThrough,
      long approvedBy) {}

  public record Ltv(
      boolean required,
      boolean ready,
      LtvExposureBasis exposureBasis,
      Valuation valuation,
      BigDecimal maximumLtvPercentage,
      BigDecimal proposedLtvPercentage,
      BigDecimal proposedExposure,
      BigDecimal maximumCollateralBackedExposure,
      BigDecimal maximumPermissibleExposure,
      BigDecimal remainingCapacity,
      BigDecimal excessExposure,
      List<Blocker> blockers) {}

  public record FinancingLimits(
      BigDecimal minimumNativePrincipal,
      BigDecimal maximumNativePrincipal,
      BigDecimal maximumCreditLinePrincipal,
      BigDecimal maximumPermissiblePrincipal,
      List<Blocker> blockers) {}

  public record LiquidCollateral(
      boolean required,
      boolean balanceSufficient,
      boolean ready,
      LiquidCollateralBasis basis,
      BigDecimal percentage,
      BigDecimal requiredAmount,
      BigDecimal verifiedAvailableAmount,
      BigDecimal shortfall,
      List<CollateralEvidence> evidence,
      List<Blocker> blockers) {}

  public enum EvidenceStatus {
    CONFIGURATION_VERIFIED,
    UNVERIFIED
  }

  public record ServicingCheck(String operation, EvidenceStatus evidenceStatus, String reason) {}

  public enum SimulatorParity {
    APPROVAL_EVIDENCE_UNAVAILABLE
  }

  public record Assessment(
      PolicyReference policy,
      LocalDate businessDate,
      String currencyCode,
      CreditLine creditLine,
      Customer customer,
      boolean productEligible,
      String costPreviewHash,
      String financingPreviewHash,
      String amortizationPreviewHash,
      Terms terms,
      Amounts amounts,
      FinancingLimits financingLimits,
      Ltv ltv,
      LiquidCollateral liquidCollateral,
      List<CreditFinancingPreviewData.FeeAssessment> bonusedFees,
      CreditCostPreviewData.AccountingReadiness accounting,
      List<ServicingCheck> servicing,
      NativeComparison nativeComparison,
      SimulatorParity simulatorParity,
      CreditFinancialAnalysisData.Rate tir,
      CreditFinancialAnalysisData.Rate cat,
      List<CapabilityStatus> capabilities,
      boolean readyForOrigination,
      List<Blocker> blockers,
      String assessmentHash) {}
}
