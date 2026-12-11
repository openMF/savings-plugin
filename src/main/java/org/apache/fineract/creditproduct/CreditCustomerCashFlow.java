/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancialAnalysisData.CashFlowKind.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewCalculator.add;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.EXCLUDED;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.CashFlowKind;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.CashFlowLine;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.DatedCashFlow;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.FinancialSummary;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeCategory;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;

/** Builds dated financial cash flows from the authoritative assessments and schedule. */
final class CreditCustomerCashFlow {
  private CreditCustomerCashFlow() {}

  record Result(List<DatedCashFlow> days, FinancialSummary summary, boolean complete) {}

  static Result build(CreditCostPreviewData.Preview cost) {
    var amortization = cost.amortization();
    var financing = amortization.financing();
    var amounts = financing.amounts();
    var schedule = amortization.schedule();
    var zero = BigDecimal.ZERO.setScale(financing.currencyDigits());
    // When principal could not be determined, retain the requested disbursement date.
    var disbursement = amortization.terms().expectedDisbursementDate();
    var flows = new TreeMap<LocalDate, List<CashFlowLine>>();
    line(
        flows,
        disbursement,
        GROSS_DISBURSEMENT,
        amounts.grossDisbursement() == null ? null : amounts.grossDisbursement().negate(),
        true,
        null,
        null,
        null);
    line(
        flows,
        disbursement,
        DOWN_PAYMENT_APPLIED_TO_FINANCING_BASE,
        amounts.downPaymentAmount(),
        false,
        null,
        null,
        null);
    line(
        flows,
        disbursement,
        RENEWAL_PAYOFF_APPLIED_TO_FINANCING_BASE,
        amounts.renewalSettlementAmount(),
        false,
        null,
        null,
        null);
    line(
        flows,
        disbursement,
        ADJUSTMENTS_APPLIED_TO_FINANCING_BASE,
        amounts.approvedAdjustmentsNet(),
        false,
        null,
        null,
        null);

    var commissions = zero;
    var recurring = zero;
    for (var fee : financing.feeAssessments()) {
      if (fee.collection() == EXCLUDED) continue;
      var kind =
          switch (fee.collection()) {
            case FINANCED_UPFRONT -> FINANCED_FEE_RETAINED;
            case DISBURSEMENT_DEDUCTION -> FEE_DEDUCTED_AT_DISBURSEMENT;
            case PAID_SEPARATELY -> SEPARATELY_PAID_FEE;
            case REPAYMENT_INSTALLMENT -> INSTALLMENT_FEE;
            case EXCLUDED ->
                throw new IllegalStateException("An excluded fee cannot have cash flow.");
          };
      line(
          flows,
          fee.collectionDate(),
          kind,
          fee.feeAmount(),
          true,
          null,
          fee.code(),
          fee.coverageYear());
      if (fee.taxGroupId() != null)
        line(
            flows,
            fee.collectionDate(),
            FEE_VAT,
            fee.feeVat(),
            true,
            null,
            fee.code(),
            fee.coverageYear());
      if (fee.category() == FeeCategory.ORIGINATION_COMMISSION)
        commissions = add(commissions, fee.feeAmount());
      if (fee.recurrence() == FeeRecurrence.ANNUAL) recurring = add(recurring, fee.feeAmount());
    }

    // The installment's fee and fee VAT were already sourced from the dated fee assessments.
    for (var payment : cost.payments()) {
      line(
          flows,
          payment.date(),
          REPAYMENT_PRINCIPAL,
          payment.principal(),
          true,
          payment.period(),
          null,
          null);
      line(
          flows,
          payment.date(),
          INTEREST,
          payment.interestAmount(),
          true,
          payment.period(),
          null,
          null);
      line(
          flows,
          payment.date(),
          RECOVERED_GRACE_INTEREST,
          payment.recoveredGraceInterest(),
          true,
          payment.period(),
          null,
          null);
      line(
          flows,
          payment.date(),
          INTEREST_VAT,
          payment.interestVat(),
          true,
          payment.period(),
          null,
          null);
    }

    var days =
        flows.entrySet().stream()
            .map(
                entry ->
                    new DatedCashFlow(
                        entry.getKey(),
                        List.copyOf(entry.getValue()),
                        entry.getValue().stream()
                            .filter(CashFlowLine::includedInCashFlow)
                            .map(CashFlowLine::amount)
                            .reduce(zero, CreditFinancingPreviewCalculator::add)))
            .toList();
    BigDecimal net =
        days.stream()
            .map(DatedCashFlow::signedNetAmount)
            .reduce(zero, CreditFinancingPreviewCalculator::add);
    boolean complete = cost.complete() && schedule != null && net != null;
    BigDecimal initial = days.getFirst().signedNetAmount();
    if (complete) {
      BigDecimal expectedInitial =
          amounts.netCustomerProceeds().negate().add(amounts.separatelyPaidCosts());
      if (initial.compareTo(expectedInitial) != 0)
        throw new IllegalStateException("Initial customer cash flow failed to reconcile.");
      var separateFuture =
          financing.feeAssessments().stream()
              .filter(
                  fee ->
                      fee.collection() == CreditFinancingPreviewData.FeeCollection.PAID_SEPARATELY
                          && fee.collectionDate().isAfter(disbursement))
              .map(CreditFinancingPreviewData.FeeAssessment::total)
              .reduce(zero, BigDecimal::add);
      BigDecimal expectedNet = initial.add(schedule.totals().payments()).add(separateFuture);
      if (net.compareTo(expectedNet) != 0)
        throw new IllegalStateException("Dated customer cash flows failed to reconcile.");
    }

    var totals = schedule == null ? null : schedule.totals();
    BigDecimal grace =
        totals == null ? null : totals.deferredInterest().add(totals.capitalizedInterest());
    var summary =
        new FinancialSummary(
            initial,
            amounts.totalFinancedPrincipal(),
            amounts.netCustomerProceeds(),
            totals == null ? null : totals.principal(),
            totals == null ? null : totals.interest().add(grace),
            grace,
            cost.vat().totalTax(),
            commissions,
            recurring,
            complete ? net : null);
    return new Result(days, summary, complete);
  }

  private static void line(
      TreeMap<LocalDate, List<CashFlowLine>> flows,
      LocalDate date,
      CashFlowKind kind,
      BigDecimal amount,
      boolean included,
      Integer period,
      String fee,
      Integer coverageYear) {
    flows
        .computeIfAbsent(date, unused -> new ArrayList<>())
        .add(new CashFlowLine(kind, amount, included, period, fee, coverageYear));
  }
}
