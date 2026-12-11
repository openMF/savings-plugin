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

/** Reuses the amortization request and embeds the authoritative financing and schedule response. */
public final class CreditCostPreviewData {
  private CreditCostPreviewData() {}

  public record Payment(
      int period,
      LocalDate date,
      BigDecimal principal,
      BigDecimal interestAmount,
      BigDecimal recoveredGraceInterest,
      BigDecimal interestVat,
      BigDecimal feeAmount,
      BigDecimal feeVat,
      BigDecimal totalTax,
      BigDecimal totalPayment) {}

  public record VatBreakdown(BigDecimal interestVat, BigDecimal feeVat, BigDecimal totalTax) {}

  public record GlMapping(String role, Long chargeId, long accountId, boolean valid) {}

  public record RepaymentEvidence(
      long renewalLoanId,
      long repayments,
      long reversedRepayments,
      long repaymentJournalRows,
      long reversedRepaymentJournalRows) {}

  public record AccountingReadiness(
      String transactionStrategy,
      List<String> allocationOrder,
      boolean allocationVerified,
      Integer accountingRule,
      List<GlMapping> mappings,
      boolean requiredMappingsVerified,
      boolean executionVerified,
      RepaymentEvidence renewalEvidence,
      List<Blocker> blockers) {}

  public record Preview(
      CreditAmortizationPreviewData.Preview amortization,
      BigDecimal initialNonFinancedFees,
      List<Payment> payments,
      VatBreakdown vat,
      AccountingReadiness accounting,
      boolean complete,
      List<Blocker> blockers,
      String previewHash) {}
}
