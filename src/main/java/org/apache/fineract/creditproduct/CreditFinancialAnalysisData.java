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

public final class CreditFinancialAnalysisData {
  private CreditFinancialAnalysisData() {}

  public record Request(CreditAmortizationPreviewData.Request quotation, String costPreviewHash) {}

  public enum CashFlowKind {
    GROSS_DISBURSEMENT,
    DOWN_PAYMENT_APPLIED_TO_FINANCING_BASE,
    RENEWAL_PAYOFF_APPLIED_TO_FINANCING_BASE,
    ADJUSTMENTS_APPLIED_TO_FINANCING_BASE,
    FINANCED_FEE_RETAINED,
    FEE_DEDUCTED_AT_DISBURSEMENT,
    SEPARATELY_PAID_FEE,
    INSTALLMENT_FEE,
    REPAYMENT_PRINCIPAL,
    INTEREST,
    RECOVERED_GRACE_INTEREST,
    INTEREST_VAT,
    FEE_VAT
  }

  /** Amounts received by the borrower are negative under the simulator convention. */
  public record CashFlowLine(
      CashFlowKind kind,
      BigDecimal amount,
      boolean includedInCashFlow,
      Integer repaymentPeriod,
      String feeCode,
      Integer coverageYear) {}

  /** The lines included in cash flow sum to signedNetAmount when every amount is determined. */
  public record DatedCashFlow(
      LocalDate date, List<CashFlowLine> lines, BigDecimal signedNetAmount) {}

  public enum RateStatus {
    CALCULATED,
    METHODOLOGY_UNAPPROVED,
    INCOMPLETE_CASH_FLOW,
    INVALID_CASH_FLOW,
    AMBIGUOUS_CASH_FLOW,
    NON_CONVERGENT
  }

  public record Rate(
      RateStatus status,
      BigDecimal annualPercentage,
      String method,
      String methodVersion,
      Integer annualizationDays,
      Integer workingPrecision,
      Integer presentationDigits,
      BigDecimal relativeResidualTolerance,
      BigDecimal relativeResidual,
      Integer iterations) {}

  public record FinancialSummary(
      BigDecimal initialCustomerCashFlow,
      BigDecimal totalFinancedPrincipal,
      BigDecimal netDisbursement,
      BigDecimal totalRepaymentPrincipal,
      BigDecimal totalInterest,
      BigDecimal totalGraceInterest,
      BigDecimal totalVat,
      BigDecimal totalCommissions,
      BigDecimal totalRecurringCharges,
      BigDecimal totalCustomerFinancingCost) {}

  public record Analysis(
      long loanProductId,
      long clientId,
      String currencyCode,
      PolicyReference policy,
      String costPreviewHash,
      String amortizationPreviewHash,
      String financingPreviewHash,
      String cashFlowConvention,
      String methodologyVersion,
      List<DatedCashFlow> cashFlows,
      FinancialSummary summary,
      Rate tir,
      Rate cat,
      boolean cashFlowComplete,
      boolean financialReady,
      List<Blocker> blockers) {}
}
