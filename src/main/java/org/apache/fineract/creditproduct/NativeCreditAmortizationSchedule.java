/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativePeriod;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;
import org.apache.fineract.infrastructure.core.api.JsonQuery;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.portfolio.loanaccount.loanschedule.data.LoanSchedulePeriodData;
import org.apache.fineract.portfolio.loanaccount.loanschedule.service.LoanScheduleCalculationPlatformService;
import org.springframework.stereotype.Component;

/**
 * Reuses the native schedule calculation behind {@code POST /loans?command=calculateLoanSchedule}:
 * it assembles loan terms from the native product and generates the schedule in memory without
 * creating a loan. A native failure becomes missing evidence, never a guessed schedule.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NativeCreditAmortizationSchedule implements CreditAmortizationNativeSchedule {
  static final String DATE_FORMAT = "yyyy-MM-dd";

  private final LoanScheduleCalculationPlatformService schedules;
  private final FromJsonHelper fromJsonHelper;

  @Override
  public NativeSchedule calculate(NativeTerms terms) {
    String json = json(terms);
    try {
      var model =
          schedules.calculateLoanSchedule(
              JsonQuery.from(json, fromJsonHelper.parse(json), fromJsonHelper), false);
      var rows = model.toData().getPeriods();
      var disbursements =
          rows.stream()
              .filter(p -> p.getPeriod() == null)
              .map(LoanSchedulePeriodData::getPrincipalDisbursed)
              .filter(java.util.Objects::nonNull)
              .toList();
      return new NativeSchedule(
          periods(rows), null, disbursements.size() == 1 ? disbursements.getFirst() : null);
    } catch (RuntimeException e) {
      String detail =
          "NATIVE_SCHEDULE_FAILED:"
              + (e instanceof AbstractPlatformException p
                  ? p.getGlobalisationMessageCode()
                  : e.getClass().getSimpleName());
      log.warn(
          "Native schedule unavailable for loan product {}: {}", terms.loanProductId(), detail);
      return new NativeSchedule(null, detail);
    }
  }

  /** Repayment periods only: the disbursement row has no number and down payments are excluded. */
  static List<NativePeriod> periods(Collection<LoanSchedulePeriodData> rows) {
    List<NativePeriod> periods = new ArrayList<>();
    for (var p : rows)
      if (p.getPeriod() != null && !p.isDownPaymentPeriod())
        periods.add(
            new NativePeriod(
                p.getPeriod(),
                p.getDueDate(),
                p.getPrincipalDue(),
                p.getInterestDue(),
                p.getFeeChargesDue(),
                p.getTotalDueForPeriod(),
                p.getPrincipalLoanBalanceOutstanding()));
    return List.copyOf(periods);
  }

  /** The calculateLoanSchedule request body for an individual loan of the quoted customer. */
  static String json(NativeTerms t) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("productId", t.loanProductId());
    body.put("clientId", t.clientId());
    body.put("loanType", "individual");
    body.put("principal", t.principal());
    body.put("loanTermFrequency", t.numberOfRepayments() * t.repaymentEvery());
    body.put("loanTermFrequencyType", CreditAmortizationNativeComparison.MONTHS);
    body.put("numberOfRepayments", t.numberOfRepayments());
    body.put("repaymentEvery", t.repaymentEvery());
    body.put("repaymentFrequencyType", CreditAmortizationNativeComparison.MONTHS);
    body.put("interestRatePerPeriod", t.interestRatePerPeriod());
    body.put("interestRateFrequencyType", t.interestRateFrequencyType());
    body.put("amortizationType", t.amortizationMethod());
    body.put("isEqualAmortization", false);
    body.put("interestType", 0);
    body.put("interestCalculationPeriodType", t.interestCalculationPeriodType());
    body.put("graceOnPrincipalPayment", t.graceOnPrincipalPayment());
    body.put("graceOnInterestPayment", t.graceOnInterestPayment());
    body.put("graceOnInterestCharged", t.graceOnInterestCharged());
    body.put("submittedOnDate", t.submittedOnDate());
    body.put("expectedDisbursementDate", t.expectedDisbursementDate());
    body.put("repaymentsStartingFromDate", t.firstRepaymentDate());
    body.put("dateFormat", DATE_FORMAT);
    body.put("locale", "en");
    return CreditProductJson.JSON.toJson(body);
  }
}
