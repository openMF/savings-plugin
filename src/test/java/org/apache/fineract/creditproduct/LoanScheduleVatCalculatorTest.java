/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.LoanScheduleVatData.VatStatus.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Charge;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Inputs;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Installment;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.InstallmentCharge;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Breakdown;
import org.apache.fineract.creditproduct.LoanScheduleVatData.DataAvailability;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Notice;
import org.apache.fineract.creditproduct.LoanScheduleVatData.PolicyReference;
import org.junit.jupiter.api.Test;

/**
 * Synthetic native rows; no database. The reconciliation fixture is the WEB-1699 example: principal
 * 625, interest 100 plus 25 recovered grace interest, a 58 commission carrying 8 of recorded VAT,
 * and later a 10 moratory-interest penalty carrying 1.60.
 */
class LoanScheduleVatCalculatorTest {
  static final LocalDate DISBURSED = LocalDate.of(2026, 3, 26);
  static final long COMMISSION = 21;
  static final long MORATORY = 91;
  static final long OTHER_PENALTY = 92;
  static final NativeTaxGroup IVA_16 = new NativeTaxGroup(31, "IVA", new BigDecimal("16"), 1);

  // ---- builders -------------------------------------------------------------------------------

  static BigDecimal d(String value) {
    return new BigDecimal(value);
  }

  static Installment installment(int n, String principal, String interest, String fees) {
    return installment(n, principal, interest, fees, "0");
  }

  static Installment installment(
      int n, String principal, String interest, String fees, String penalties) {
    return new Installment(
        n,
        DISBURSED.plusMonths(n - 1),
        DISBURSED.plusMonths(n),
        false,
        false,
        null,
        d(principal),
        d(interest),
        null,
        null,
        d(fees),
        d(penalties));
  }

  static Charge charge(
      long id, long chargeId, boolean penalty, int time, LocalDate due, String amount, String tax) {
    return new Charge(
        id,
        chargeId,
        "Charge " + chargeId,
        penalty,
        time,
        due,
        d(amount),
        null,
        null,
        null,
        d(tax));
  }

  static Policy policy(Map<String, ?> changes) {
    var all = new HashMap<String, Object>();
    all.put("vat.applyToFees", true);
    all.put("fees[0].vatApplicable", true);
    all.put("fees[0].vatAmountMode", "TAX_INCLUSIVE");
    all.putAll(changes);
    return new CreditProductPolicyValidation()
        .parse(CreditProductPolicyFixtures.request(0, all))
        .policy();
  }

  static Map<String, Object> nonTaxableCommission() {
    var changes = new HashMap<String, Object>();
    changes.put("fees[0].vatApplicable", false);
    changes.put("fees[0].vatAmountMode", null);
    return changes;
  }

  static Policy classified() {
    return policy(Map.of("lateInterest", Map.of("penaltyChargeIds", List.of(MORATORY))));
  }

  static Breakdown run(
      Policy policy,
      List<Installment> installments,
      List<Charge> charges,
      List<InstallmentCharge> rows) {
    return run(policy, installments, charges, rows, 2, date -> IVA_16);
  }

  static Breakdown run(
      Policy policy,
      List<Installment> installments,
      List<Charge> charges,
      List<InstallmentCharge> rows,
      int digits,
      java.util.function.Function<LocalDate, NativeTaxGroup> groups) {
    return LoanScheduleVatCalculator.calculate(
        new Inputs(
            7,
            "000000007",
            5,
            "MXN",
            digits,
            RoundingMode.HALF_EVEN,
            DISBURSED,
            LocalDate.of(2026, 12, 21),
            policy == null ? null : new PolicyReference(5, 2, DISBURSED, "hash"),
            policy,
            installments,
            charges,
            rows,
            groups));
  }

  static void amount(String expected, BigDecimal actual) {
    assertNotNull(actual, () -> "expected " + expected);
    assertEquals(0, d(expected).compareTo(actual), () -> "expected " + expected + " was " + actual);
  }

  static List<String> codes(Breakdown b) {
    return b.notices().stream().map(Notice::code).toList();
  }

  // ---- ordinary interest ------------------------------------------------------------------------

  @Test
  void projectsSixteenPercentOnOrdinaryInterestOutsideTheNativeAmountDue() {
    var b = run(classified(), List.of(installment(1, "625", "100", "0")), List.of(), List.of());
    var p = b.periods().getFirst();
    assertEquals(PROJECTED, p.ordinaryInterest().status());
    amount("100", p.ordinaryInterest().amount());
    amount("16", p.ordinaryInterest().vat());
    amount("16", p.ordinaryInterest().vatRate());
    assertNull(p.ordinaryInterest().vatPaid(), "native never collects projected VAT");
    assertEquals("CREDIT_POLICY_VERSION:2/NATIVE_TAX_GROUP:31", p.ordinaryInterest().source());
    amount("725", p.nativeTotalDue());
    amount("16", p.projectedVat());
    amount("741", p.totalDueWithProjectedVat());
    assertTrue(codes(b).contains("INTEREST_VAT_NOT_POSTED_NATIVELY"));
    assertEquals(DataAvailability.COMPLETE, b.dataAvailability());
  }

  @Test
  void taxesRecoveredGraceInterestOnceWhereNativeCollectsIt() {
    // Native defers grace interest into the first regular installment's interest.
    var b =
        run(
            classified(),
            List.of(installment(1, "0", "0", "0"), installment(2, "625", "125", "0")),
            List.of(),
            List.of());
    amount("0", b.periods().get(0).ordinaryInterest().vat());
    amount("20", b.periods().get(1).ordinaryInterest().vat());
    amount("20", b.totals().ordinaryInterest().vat());
    amount("125", b.totals().ordinaryInterest().amount());
  }

  @Test
  void zeroInterestLoanProjectsAVerifiedZero() {
    var b = run(classified(), List.of(installment(1, "625", "0", "0")), List.of(), List.of());
    var interest = b.periods().getFirst().ordinaryInterest();
    assertEquals(PROJECTED, interest.status());
    amount("0", interest.vat());
    amount("625", b.periods().getFirst().totalDueWithProjectedVat());
  }

  @Test
  void interestVatIsNotApplicableWhenThePolicyAppliesNone() {
    var policy = policy(Map.of("vat.applyToInterest", false));
    var b = run(policy, List.of(installment(1, "625", "100", "0")), List.of(), List.of());
    var interest = b.periods().getFirst().ordinaryInterest();
    assertEquals(NOT_APPLICABLE, interest.status());
    amount("100", interest.amount());
    assertNull(interest.vat());
    amount("0", b.periods().getFirst().projectedVat());
    assertEquals(NOT_APPLICABLE, b.totals().ordinaryInterest().status());
    assertNull(b.totals().ordinaryInterest().vat());
    assertFalse(codes(b).contains("INTEREST_VAT_NOT_POSTED_NATIVELY"));
  }

  @Test
  void usesTheRateEffectiveOnEachDueDateNotTheCurrentRate() {
    LocalDate change = DISBURSED.plusMonths(2);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "100", "0"), installment(2, "625", "100", "0")),
            List.of(),
            List.of(),
            2,
            date ->
                date.isBefore(change)
                    ? IVA_16
                    : new NativeTaxGroup(31, "IVA", new BigDecimal("8"), 1));
    amount("16", b.periods().get(0).ordinaryInterest().vat());
    amount("8", b.periods().get(1).ordinaryInterest().vat());
    amount("8", b.periods().get(1).ordinaryInterest().vatRate());
    amount("24", b.totals().ordinaryInterest().vat());
  }

  @Test
  void missingPolicyOrRateMakesInterestVatUnavailableNotZero() {
    var none = run(null, List.of(installment(1, "625", "100", "0")), List.of(), List.of());
    var interest = none.periods().getFirst().ordinaryInterest();
    assertEquals(UNAVAILABLE, interest.status());
    amount("100", interest.amount());
    assertNull(interest.vat());
    assertNull(none.periods().getFirst().projectedVat());
    assertNull(none.periods().getFirst().totalDueWithProjectedVat());
    amount("725", none.periods().getFirst().nativeTotalDue());
    assertNull(none.totals().ordinaryInterest().vat());
    assertNull(none.totals().totalDueWithProjectedVat());
    assertEquals(DataAvailability.PARTIAL, none.dataAvailability());
    assertTrue(codes(none).contains("CREDIT_POLICY_VERSION_UNAVAILABLE"));

    var noRate =
        run(
            classified(),
            List.of(installment(1, "625", "100", "0")),
            List.of(),
            List.of(),
            2,
            date -> new NativeTaxGroup(31, "IVA", BigDecimal.ZERO, 0));
    assertEquals(UNAVAILABLE, noRate.periods().getFirst().ordinaryInterest().status());
    assertTrue(codes(noRate).contains("INTEREST_VAT_RATE_UNAVAILABLE"));
  }

  @Test
  void policyInAnotherCurrencyIsUnavailable() {
    var b =
        run(
            policy(Map.of("currencyCode", "USD")),
            List.of(installment(1, "625", "100", "0")),
            List.of(),
            List.of());
    assertEquals(UNAVAILABLE, b.periods().getFirst().ordinaryInterest().status());
    assertTrue(codes(b).contains("CREDIT_POLICY_CURRENCY_MISMATCH"));
  }

  @Test
  void waivedAndWrittenOffInterestCarryTheirShareOfProjectedVat() {
    var i =
        new Installment(
            1,
            DISBURSED,
            DISBURSED.plusMonths(1),
            false,
            false,
            null,
            d("625"),
            d("100"),
            d("25"),
            d("50"),
            d("0"),
            d("0"));
    var interest = run(classified(), List.of(i), List.of(), List.of()).periods().getFirst();
    amount("16", interest.ordinaryInterest().vat());
    amount("4", interest.ordinaryInterest().vatWaived());
    amount("8", interest.ordinaryInterest().vatWrittenOff());
  }

  // ---- fees ---------------------------------------------------------------------------------

  @Test
  void reconcilesTheWebSixteenNinetyNineInstallmentWithoutCountingFeeVatTwice() {
    // A 58 commission due on the installment with 8 of recorded VAT inside it.
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "125", "58")),
            List.of(charge(101, COMMISSION, false, 2, due, "58", "8")),
            List.of());
    var p = b.periods().getFirst();
    assertEquals(RECORDED, p.fees().status());
    amount("50", p.fees().amount());
    amount("8", p.fees().vat());
    amount("20", p.ordinaryInterest().vat());
    amount("808", p.nativeTotalDue());
    amount("8", p.recordedVat());
    amount("20", p.projectedVat());
    amount("28", p.totalVat());
    // 625 + 100 + 25 + 20 + 50 + 8, with the fee VAT counted once.
    amount("828", p.totalDueWithProjectedVat());
    assertTrue(p.reconciled());
    assertEquals(NOT_APPLICABLE, p.lateInterest().status());
    assertNull(p.lateInterest().amount());
    assertNull(p.lateInterest().vat());
  }

  @Test
  void recordedTaxableLateInterestAddsItsVatOnce() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "125", "58", "11.60")),
            List.of(
                charge(101, COMMISSION, false, 2, due, "58", "8"),
                charge(102, MORATORY, true, 9, due, "11.60", "1.60")),
            List.of());
    var p = b.periods().getFirst();
    assertEquals(RECORDED, p.lateInterest().status());
    amount("10", p.lateInterest().amount());
    amount("1.60", p.lateInterest().vat());
    // The rate is the recorded VAT over the native charge amount, as native computes it.
    amount("13.7931", p.lateInterest().vatRate());
    assertEquals(NOT_APPLICABLE, p.otherPenalties().status());
    amount("839.60", p.totalDueWithProjectedVat());
    amount("29.60", p.totalVat());
    amount("1.60", b.totals().lateInterest().vat());
  }

  @Test
  void unclassifiedPenaltiesAreNeverReportedAsLateInterest() {
    var due = DISBURSED.plusMonths(1);
    var rows = List.of(installment(1, "625", "100", "0", "11.60"));
    var penalty = List.of(charge(102, OTHER_PENALTY, true, 2, due, "11.60", "1.60"));

    var classified = run(classified(), rows, penalty, List.of()).periods().getFirst();
    assertEquals(NOT_APPLICABLE, classified.lateInterest().status());
    assertEquals(RECORDED, classified.otherPenalties().status());
    amount("1.60", classified.otherPenalties().vat());
    amount("1.60", classified.recordedVat());

    // Without a published classification the liability stays visible as another penalty.
    var b = run(policy(Map.of()), rows, penalty, List.of());
    var p = b.periods().getFirst();
    assertEquals(UNAVAILABLE, p.lateInterest().status());
    assertEquals(RECORDED, p.otherPenalties().status());
    amount("1.60", p.otherPenalties().vat());
    amount("1.60", p.recordedVat());
    assertTrue(codes(b).contains("LATE_INTEREST_CLASSIFICATION_UNAVAILABLE"));
    assertEquals(DataAvailability.PARTIAL, b.dataAvailability());
  }

  @Test
  void nonTaxableFeeHasAVerifiedZeroVat() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            policy(nonTaxableCommission()),
            List.of(installment(1, "625", "100", "50")),
            List.of(charge(101, COMMISSION, false, 2, due, "50", "0")),
            List.of());
    var fees = b.periods().getFirst().fees();
    assertEquals(RECORDED, fees.status());
    amount("50", fees.amount());
    amount("0", fees.vat());
    amount("0", fees.vatRate());
    assertFalse(codes(b).contains("NATIVE_FEE_VAT_BASIS_DIFFERS"));
  }

  @Test
  void flagsNativeVatOnTheGrossAmountAgainstATaxInclusivePolicyFee() {
    // Native records 58 × 16% = 9.28 inside the 58; the policy expects 58 × 16 / 116 = 8.
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "100", "58")),
            List.of(charge(101, COMMISSION, false, 2, due, "58", "9.28")),
            List.of());
    var fees = b.periods().getFirst().fees();
    amount("48.72", fees.amount());
    amount("9.28", fees.vat());
    var notice =
        b.notices().stream()
            .filter(n -> n.code().equals("NATIVE_FEE_VAT_BASIS_DIFFERS"))
            .findFirst()
            .orElseThrow();
    assertEquals(101L, notice.loanChargeId());
    assertTrue(notice.detail().contains("TAX_INCLUSIVE expects VAT of 8.00"), notice.detail());
  }

  @Test
  void flagsNativeVatInsideTheAmountAgainstATaxExclusivePolicyFee() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            policy(Map.of("fees[0].vatAmountMode", "TAX_EXCLUSIVE")),
            List.of(installment(1, "625", "100", "50")),
            List.of(charge(101, COMMISSION, false, 2, due, "50", "8")),
            List.of());
    var fees = b.periods().getFirst().fees();
    amount("42", fees.amount());
    amount("8", fees.vat());
    amount("775", b.periods().getFirst().nativeTotalDue());
    var detail =
        b.notices().stream()
            .filter(n -> n.code().equals("NATIVE_FEE_VAT_BASIS_DIFFERS"))
            .findFirst()
            .orElseThrow()
            .detail();
    assertTrue(detail.contains("TAX_EXCLUSIVE expects VAT of 8.00 added on top"), detail);
  }

  @Test
  void flagsATaxablePolicyFeeThatNativeDidNotTax() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "100", "58")),
            List.of(charge(101, COMMISSION, false, 2, due, "58", "0")),
            List.of());
    amount("0", b.periods().getFirst().fees().vat());
    assertTrue(codes(b).contains("POLICY_FEE_VAT_NOT_RECORDED"));
  }

  @Test
  void reportsNativeFeeVatThePolicyDoesNotExpect() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            null,
            List.of(installment(1, "625", "100", "58")),
            List.of(charge(101, 77, false, 2, due, "58", "9.28")),
            List.of());
    amount("9.28", b.periods().getFirst().fees().vat());
    assertTrue(codes(b).contains("NATIVE_FEE_VAT_OUTSIDE_POLICY"));
  }

  @Test
  void sharesInstalmentFeeVatCumulativelySoInstallmentsSumToTheRecordedVat() {
    // 3 × 3.33 instalment fee with 1.5984 of recorded VAT at scale 6.
    var rows = new ArrayList<Installment>();
    var charges = new ArrayList<InstallmentCharge>();
    for (int n = 1; n <= 3; n++) {
      rows.add(installment(n, "100", "0", "3.33"));
      charges.add(new InstallmentCharge(101, n, d("3.33"), null, null, null));
    }
    var b =
        run(
            classified(),
            rows,
            List.of(charge(101, COMMISSION, false, 8, null, "9.99", "1.598400")),
            charges);
    var vats = b.periods().stream().map(p -> p.fees().vat()).toList();
    amount("0.53", vats.get(0));
    amount("0.54", vats.get(1));
    amount("0.53", vats.get(2));
    amount("1.60", b.totals().fees().vat());
    amount("8.39", b.totals().fees().amount());
    b.periods().forEach(p -> assertTrue(p.reconciled()));
  }

  @Test
  void chargesCollectedAtDisbursementAreNotInstallmentObligations() {
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "100", "0")),
            List.of(charge(101, COMMISSION, false, 1, DISBURSED, "58", "9.28")),
            List.of());
    var p = b.periods().getFirst();
    amount("0", p.fees().vat());
    amount("725", p.nativeTotalDue());
    assertEquals(RECORDED, b.outsideInstallments().status());
    amount("9.28", b.outsideInstallments().vat());
    amount("48.72", b.outsideInstallments().amount());
    amount("9.28", b.totals().outsideInstallments().vat());
    amount("0", b.totals().recordedVat());
  }

  @Test
  void partialPaymentWaiverAndWriteOffShareTheRecordedVat() {
    var due = DISBURSED.plusMonths(1);
    var charge =
        new Charge(
            101,
            COMMISSION,
            "Comision",
            false,
            2,
            due,
            d("58"),
            d("29"),
            d("14.50"),
            d("5.80"),
            d("8"));
    var fees =
        run(classified(), List.of(installment(1, "625", "100", "58")), List.of(charge), List.of())
            .periods()
            .getFirst()
            .fees();
    amount("8", fees.vat());
    amount("4", fees.vatPaid());
    amount("2", fees.vatWaived());
    amount("0.80", fees.vatWrittenOff());
    amount("1.20", fees.vatOutstanding());
    var line = fees.charges().getFirst();
    amount("50", line.netAmount());
    amount("58", line.amount());
  }

  @Test
  void aReversedRepaymentLeavesTheRecordedVatOutstanding() {
    // Native recomputes the derived paid amounts after a reversal; VAT follows them.
    var due = DISBURSED.plusMonths(1);
    var charge =
        new Charge(101, COMMISSION, "Comision", false, 2, due, d("58"), d("0"), null, null, d("8"));
    var fees =
        run(classified(), List.of(installment(1, "625", "100", "58")), List.of(charge), List.of())
            .periods()
            .getFirst()
            .fees();
    amount("0", fees.vatPaid());
    amount("8", fees.vatOutstanding());
  }

  @Test
  void earlyPaymentKeepsTheInstallmentVat() {
    var early =
        new Installment(
            1,
            DISBURSED,
            DISBURSED.plusMonths(1),
            false,
            true,
            DISBURSED.plusDays(3),
            d("625"),
            d("100"),
            null,
            null,
            d("0"),
            d("0"));
    var p = run(classified(), List.of(early), List.of(), List.of()).periods().getFirst();
    assertTrue(p.completed());
    assertEquals(DISBURSED.plusDays(3), p.obligationsMetOnDate());
    amount("16", p.ordinaryInterest().vat());
  }

  @Test
  void unreconciledInstallmentsAreUnavailableNotGuessed() {
    var due = DISBURSED.plusMonths(1);
    var b =
        run(
            classified(),
            List.of(installment(1, "625", "100", "60", "5")),
            List.of(charge(101, COMMISSION, false, 2, due, "58", "8")),
            List.of());
    var p = b.periods().getFirst();
    assertFalse(p.reconciled());
    assertEquals(UNAVAILABLE, p.fees().status());
    assertNull(p.fees().vat());
    assertEquals(UNAVAILABLE, p.lateInterest().status());
    assertEquals(UNAVAILABLE, p.otherPenalties().status());
    assertNull(p.recordedVat());
    assertNull(p.totalVat());
    amount("790", p.nativeTotalDue());
    assertNull(b.totals().fees().vat());
    assertNull(b.totals().recordedVat());
    assertEquals(DataAvailability.PARTIAL, b.dataAvailability());
    assertTrue(codes(b).contains("FEE_SCHEDULE_RECONCILIATION_FAILED"));
    assertTrue(codes(b).contains("PENALTY_SCHEDULE_RECONCILIATION_FAILED"));
  }

  @Test
  void placesSpecifiedDueDateChargesAsNativeDoes() {
    // The first period includes its start date; later periods exclude it.
    var rows = List.of(installment(1, "100", "0", "58"), installment(2, "100", "0", "58"));
    var b =
        run(
            classified(),
            rows,
            List.of(
                charge(101, COMMISSION, false, 2, DISBURSED, "58", "8"),
                charge(102, COMMISSION, false, 2, DISBURSED.plusMonths(1).plusDays(1), "58", "8")),
            List.of());
    assertEquals(101L, b.periods().get(0).fees().charges().getFirst().loanChargeId());
    assertEquals(102L, b.periods().get(1).fees().charges().getFirst().loanChargeId());

    var outside =
        run(
            classified(),
            List.of(installment(1, "100", "0", "0")),
            List.of(charge(103, COMMISSION, false, 2, DISBURSED.plusYears(2), "58", "8")),
            List.of());
    assertTrue(codes(outside).contains("CHARGE_NOT_ON_SCHEDULE"));
    amount("8", outside.outsideInstallments().vat());
  }

  @Test
  void roundsToTheLoanCurrencyPrecision() {
    var zeroDigits =
        run(
            classified(),
            List.of(installment(1, "625", "103", "0")),
            List.of(),
            List.of(),
            0,
            date -> IVA_16);
    // 103 × 16% = 16.48, rounded half-even to 16 with no decimals.
    assertEquals(new BigDecimal("16"), zeroDigits.periods().getFirst().ordinaryInterest().vat());
    var threeDigits =
        run(
            classified(),
            List.of(installment(1, "625", "103.333", "0")),
            List.of(),
            List.of(),
            3,
            date -> IVA_16);
    assertEquals(
        new BigDecimal("16.533"), threeDigits.periods().getFirst().ordinaryInterest().vat());
  }

  @Test
  void totalsAggregateEveryInstallment() {
    var due1 = DISBURSED.plusMonths(1);
    var due2 = DISBURSED.plusMonths(2);
    var b =
        run(
            classified(),
            List.of(
                installment(1, "625", "125", "58"), installment(2, "625", "100", "58", "11.60")),
            List.of(
                charge(101, COMMISSION, false, 2, due1, "58", "8"),
                charge(102, COMMISSION, false, 2, due2, "58", "8"),
                charge(103, MORATORY, true, 9, due2, "11.60", "1.60")),
            List.of());
    var t = b.totals();
    amount("1250", t.principal());
    amount("225", t.ordinaryInterest().amount());
    amount("36", t.ordinaryInterest().vat());
    assertEquals(PROJECTED, t.ordinaryInterest().status());
    amount("100", t.fees().amount());
    amount("16", t.fees().vat());
    assertEquals(RECORDED, t.lateInterest().status());
    amount("10", t.lateInterest().amount());
    amount("1.60", t.lateInterest().vat());
    assertEquals(NOT_APPLICABLE, t.otherPenalties().status());
    assertNull(t.otherPenalties().vat());
    amount("17.60", t.recordedVat());
    amount("36", t.projectedVat());
    amount("53.60", t.totalVat());
    amount("1602.60", t.nativeTotalDue());
    amount("1638.60", t.totalDueWithProjectedVat());
    assertEquals(NOT_APPLICABLE, b.outsideInstallments().status());
  }
}
