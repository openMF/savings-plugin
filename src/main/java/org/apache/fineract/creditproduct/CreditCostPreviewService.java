/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewCalculator.add;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.REPAYMENT_INSTALLMENT;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditCostPreviewData.AccountingReadiness;
import org.apache.fineract.creditproduct.CreditCostPreviewData.Payment;
import org.apache.fineract.creditproduct.CreditCostPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditCostPreviewData.VatBreakdown;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Quotes fee and tax cash obligations with the same policy and dated PF/PD schedule. */
@Service
@RequiredArgsConstructor
public class CreditCostPreviewService {
  public static final String CALCULATE = "CALCULATE_CREDIT_COST_PREVIEW";
  private final CreditAmortizationPreviewService amortization;
  private final CreditCostAccounting accounting;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CALCULATE_CREDIT_COST_PREVIEW')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Preview preview(String json) {
    var actor = amortization.authorize();
    actor.validateHasPermissionTo(CALCULATE);
    var quote = amortization.evaluate(json, actor);
    return breakdown(quote, accounting.assess(quote));
  }

  static Preview breakdown(
      CreditAmortizationPreviewData.Preview quote, AccountingReadiness readiness) {
    var financing = quote.financing();
    BigDecimal zero = BigDecimal.ZERO.setScale(financing.currencyDigits());
    var assessments = financing.feeAssessments();
    var byDueDate =
        assessments.stream()
            .filter(f -> f.collection() == REPAYMENT_INSTALLMENT)
            .collect(
                Collectors.groupingBy(CreditFinancingPreviewData.FeeAssessment::collectionDate));
    var schedule = quote.schedule();
    List<Payment> payments = new ArrayList<>();
    if (schedule != null)
      for (var period : schedule.periods()) {
        BigDecimal net = zero;
        BigDecimal vat = zero;
        for (var fee : byDueDate.getOrDefault(period.dueDate(), List.of())) {
          net = add(net, fee.feeAmount());
          vat = add(vat, fee.feeVat());
        }
        payments.add(
            new Payment(
                period.period(),
                period.dueDate(),
                period.principal(),
                period.interest(),
                period.deferredInterest(),
                period.interestVat(),
                net,
                vat,
                add(period.interestVat(), vat),
                period.totalPayment()));
      }

    BigDecimal interestVat = schedule == null ? null : schedule.totals().interestVat();
    BigDecimal feeVat = zero;
    for (var assessment : assessments) feeVat = add(feeVat, assessment.feeVat());
    var vat = new VatBreakdown(interestVat, feeVat, add(interestVat, feeVat));
    var amounts = financing.amounts();
    BigDecimal nonFinanced = add(amounts.customerPaidDeductions(), amounts.separatelyPaidCosts());
    var blockers = new ArrayList<>(financing.blockers());
    blockers.addAll(quote.blockers());
    blockers.addAll(readiness.blockers());
    var result =
        new Preview(
            quote,
            nonFinanced,
            List.copyOf(payments),
            vat,
            readiness,
            quote.complete(),
            List.copyOf(blockers),
            null);
    return new Preview(
        result.amortization(),
        result.initialNonFinancedFees(),
        result.payments(),
        result.vat(),
        result.accounting(),
        result.complete(),
        result.blockers(),
        CreditProductJson.sha256(CreditProductJson.JSON.toJson(result)));
  }
}
