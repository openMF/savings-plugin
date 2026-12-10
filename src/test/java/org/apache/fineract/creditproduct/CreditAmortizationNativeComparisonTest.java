/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewFixtures.with;
import static org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculatorTest.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativePeriod;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.junit.jupiter.api.Test;

class CreditAmortizationNativeComparisonTest {
  static final LocalDate SUBMITTED = LocalDate.of(2026, 10, 29);

  static Schedule interestOnly() {
    return schedule(
        terms(
            GraceMode.INTEREST_ONLY,
            12,
            DeferredInterestTreatment.NOT_APPLICABLE,
            60,
            "20",
            DayCountConvention.THIRTY_360,
            DISBURSEMENT,
            FIRST),
        "951750.00",
        NO_VAT);
  }

  /** What native would return if it calculated exactly the quoted principal and interest. */
  static List<NativePeriod> same(Schedule s, int scale) {
    return s.periods().stream()
        .map(
            p ->
                new NativePeriod(
                    p.period(),
                    p.dueDate(),
                    p.principal().setScale(scale),
                    p.interest().add(p.deferredInterest()).setScale(scale)))
        .toList();
  }

  @Test
  void vatInclusiveLevelsDistributionAndCapitalizationHaveNoNativeEquivalent() {
    assertEquals(
        List.of("PF_LEVEL_INSTALLMENT_INCLUDES_VAT", "DEFERRED_INTEREST_DISTRIBUTION_NOT_NATIVE"),
        CreditAmortizationNativeComparison.nonEquivalence(
            schedule(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951750.00", VAT_16)));
    assertEquals(
        List.of("GRACE_INTEREST_CAPITALIZATION_NOT_NATIVE"),
        CreditAmortizationNativeComparison.nonEquivalence(
            schedule(reference(DeferredInterestTreatment.CAPITALIZE), "951750.00", NO_VAT)));
    assertEquals(List.of(), CreditAmortizationNativeComparison.nonEquivalence(interestOnly()));
    assertEquals(
        List.of(),
        CreditAmortizationNativeComparison.nonEquivalence(
            schedule(reference(DeferredInterestTreatment.WAIVE), "951750.00", NO_VAT)));
    // Observed on the pinned native image: interest-payment grace folds the deferred interest into
    // the first EMI and fails with error.msg.loanschedule.emi.amount.must.be.greter.than.interest.
    assertEquals(
        List.of("PF_DEFERRED_INTEREST_OUTSIDE_NATIVE_EMI"),
        CreditAmortizationNativeComparison.nonEquivalence(
            schedule(
                reference(DeferredInterestTreatment.COLLECT_AT_FIRST_INSTALLMENT),
                "951750.00",
                NO_VAT)));
  }

  @Test
  void nativeTermsFollowTheProductRatePeriodAndTheGraceTreatment() {
    var monthly = CreditProductPolicyFixtures.nativeProduct();
    var s = interestOnly();
    var t = CreditAmortizationNativeComparison.terms(s, monthly, 5, SUBMITTED);
    assertEquals(7, t.loanProductId());
    assertEquals(5, t.clientId());
    assertEquals(new BigDecimal("951750.00"), t.principal());
    assertEquals(new BigDecimal("1.666667"), t.interestRatePerPeriod());
    assertEquals(CreditAmortizationNativeComparison.MONTHS, t.interestRateFrequencyType());
    assertEquals(1, t.amortizationMethod());
    assertEquals(
        CreditAmortizationNativeComparison.SAME_AS_REPAYMENT_PERIOD,
        t.interestCalculationPeriodType());
    assertEquals(12, t.graceOnPrincipalPayment());
    assertEquals(0, t.graceOnInterestPayment());
    assertEquals(0, t.graceOnInterestCharged());
    assertEquals(DISBURSEMENT, t.expectedDisbursementDate());
    assertEquals(FIRST, t.firstRepaymentDate());
    assertEquals(
        List.of("NATIVE_RATE_PER_PERIOD_ROUNDED:1.666667"),
        CreditAmortizationNativeComparison.notes(s, t));

    var yearly = with(monthly, "interestPeriodFrequency", CreditAmortizationNativeComparison.YEARS);
    var y = CreditAmortizationNativeComparison.terms(s, yearly, 5, SUBMITTED);
    assertEquals(new BigDecimal("20"), y.interestRatePerPeriod());
    assertEquals(CreditAmortizationNativeComparison.YEARS, y.interestRateFrequencyType());
    assertEquals(List.of(), CreditAmortizationNativeComparison.notes(s, y));

    var deferred =
        CreditAmortizationNativeComparison.terms(
            schedule(
                reference(DeferredInterestTreatment.COLLECT_AT_FIRST_INSTALLMENT),
                "951750.00",
                NO_VAT),
            yearly,
            5,
            SUBMITTED);
    assertEquals(12, deferred.graceOnPrincipalPayment());
    assertEquals(12, deferred.graceOnInterestPayment());
    assertEquals(0, deferred.graceOnInterestCharged());
    var waived =
        CreditAmortizationNativeComparison.terms(
            schedule(reference(DeferredInterestTreatment.WAIVE), "951750.00", NO_VAT),
            yearly,
            5,
            SUBMITTED);
    assertEquals(12, waived.graceOnInterestPayment());
    assertEquals(12, waived.graceOnInterestCharged());

    var daily =
        CreditAmortizationNativeComparison.terms(
            schedule(
                terms(
                    GraceMode.NONE,
                    0,
                    DeferredInterestTreatment.NOT_APPLICABLE,
                    24,
                    "24",
                    DayCountConvention.ACTUAL_365,
                    DISBURSEMENT,
                    FIRST),
                "100000.00",
                NO_VAT),
            monthly,
            5,
            SUBMITTED);
    assertEquals(CreditAmortizationNativeComparison.DAILY, daily.interestCalculationPeriodType());
    assertEquals(new BigDecimal("2.000000"), daily.interestRatePerPeriod());
  }

  @Test
  void identicalNativeAmountsMatchWhateverTheirScale() {
    var s = interestOnly();
    var t =
        CreditAmortizationNativeComparison.terms(
            s,
            with(
                CreditProductPolicyFixtures.nativeProduct(),
                "interestPeriodFrequency",
                CreditAmortizationNativeComparison.YEARS),
            5,
            SUBMITTED);
    for (int scale : List.of(2, 6)) {
      var c =
          CreditAmortizationNativeComparison.compare(
              s, t, new NativeSchedule(same(s, scale), null));
      assertEquals(NativeComparisonStatus.MATCHED, c.status());
      assertEquals(60, c.comparedPeriods());
      assertEquals(0, c.differenceCount());
      assertEquals(List.of(), c.reasons());
    }
  }

  @Test
  void everyDifferenceIsCountedAndTheFirstOnesAreListed() {
    var s = interestOnly();
    var t =
        CreditAmortizationNativeComparison.terms(
            s, CreditProductPolicyFixtures.nativeProduct(), 5, SUBMITTED);
    var periods = new ArrayList<>(same(s, 2));
    var p13 = periods.get(12);
    periods.set(
        12,
        new NativePeriod(
            13, p13.dueDate().plusDays(1), p13.principal().add(BigDecimal.ONE), p13.interest()));
    var c = CreditAmortizationNativeComparison.compare(s, t, new NativeSchedule(periods, null));
    assertEquals(NativeComparisonStatus.MISMATCHED, c.status());
    assertEquals(2, c.differenceCount());
    assertEquals("dueDate", c.differences().get(0).field());
    assertEquals(13, c.differences().get(1).period());
    assertEquals("principal", c.differences().get(1).field());
    assertEquals(s.periods().get(12).principal().toPlainString(), c.differences().get(1).quoted());
    assertEquals(List.of("NATIVE_RATE_PER_PERIOD_ROUNDED:1.666667"), c.reasons());

    var shifted =
        same(s, 2).stream()
            .map(
                p ->
                    new NativePeriod(
                        p.period(), p.dueDate(), p.principal(), p.interest().add(BigDecimal.ONE)))
            .toList()
            .subList(0, 59);
    var many = CreditAmortizationNativeComparison.compare(s, t, new NativeSchedule(shifted, null));
    assertEquals(60, many.differenceCount());
    assertEquals(
        CreditAmortizationPreviewData.NativeComparison.MAXIMUM_DIFFERENCES,
        many.differences().size());
    assertEquals("periods", many.differences().getFirst().field());
    assertEquals(59, many.comparedPeriods());
  }

  @Test
  void aMissingNativeScheduleIsUnavailableEvidenceNotAMatch() {
    var s = interestOnly();
    var t =
        CreditAmortizationNativeComparison.terms(
            s, CreditProductPolicyFixtures.nativeProduct(), 5, SUBMITTED);
    var c =
        CreditAmortizationNativeComparison.compare(
            s, t, new NativeSchedule(null, "NATIVE_SCHEDULE_FAILED:error.msg.x"));
    assertEquals(NativeComparisonStatus.UNAVAILABLE, c.status());
    assertEquals("NATIVE_SCHEDULE_FAILED:error.msg.x", c.reasons().getFirst());
    assertEquals(0, c.comparedPeriods());
  }

  @Test
  void nativeRequestCarriesTheQuotedTermsOnly() {
    var s = interestOnly();
    var t =
        CreditAmortizationNativeComparison.terms(
            s, CreditProductPolicyFixtures.nativeProduct(), 5, SUBMITTED);
    var json = JsonParser.parseString(NativeCreditAmortizationSchedule.json(t)).getAsJsonObject();
    assertEquals(7, json.get("productId").getAsLong());
    assertEquals(5, json.get("clientId").getAsLong());
    assertEquals("individual", json.get("loanType").getAsString());
    assertEquals("951750.00", json.get("principal").getAsString());
    assertEquals(60, json.get("loanTermFrequency").getAsInt());
    assertEquals(2, json.get("loanTermFrequencyType").getAsInt());
    assertEquals(60, json.get("numberOfRepayments").getAsInt());
    assertEquals("1.666667", json.get("interestRatePerPeriod").getAsString());
    assertEquals(1, json.get("amortizationType").getAsInt());
    assertEquals(0, json.get("interestType").getAsInt());
    assertEquals(12, json.get("graceOnPrincipalPayment").getAsInt());
    assertEquals(0, json.get("graceOnInterestPayment").getAsInt());
    assertEquals(SUBMITTED.toString(), json.get("submittedOnDate").getAsString());
    assertEquals(DISBURSEMENT.toString(), json.get("expectedDisbursementDate").getAsString());
    assertEquals(FIRST.toString(), json.get("repaymentsStartingFromDate").getAsString());
    assertEquals("yyyy-MM-dd", json.get("dateFormat").getAsString());
    assertFalse(json.has("charges"));
  }
}
