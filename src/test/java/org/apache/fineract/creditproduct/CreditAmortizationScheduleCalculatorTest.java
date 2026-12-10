/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Function;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Component;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.InstallmentBasis;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Period;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculator.Calculation;
import org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculator.Inputs;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AnnualFeeFinancing;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeCategory;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;
import org.apache.fineract.creditproduct.CreditProductPolicyData.VatPolicy;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Expected amounts come from the simulator mockup where it is self-consistent, or from an
 * independent decimal recomputation of the documented formulas; none is read back from the code.
 */
class CreditAmortizationScheduleCalculatorTest {
  static final LocalDate DISBURSEMENT = LocalDate.of(2026, 10, 29);
  static final LocalDate FIRST = LocalDate.of(2026, 11, 29);
  static final Component VAT_16 = vat("16");
  static final Component NO_VAT =
      new Component(ComponentStatus.NOT_APPLICABLE, null, null, "No VAT.");
  static final Component NO_CHARGES =
      new Component(ComponentStatus.NOT_APPLICABLE, null, null, "No charges.");

  static Component vat(String rate) {
    return new Component(
        ComponentStatus.APPLIED, new BigDecimal(rate), "NATIVE_TAX_GROUP:31", "Test tax group.");
  }

  static Terms terms(
      GraceMode mode,
      int grace,
      DeferredInterestTreatment treatment,
      int repayments,
      String rate,
      DayCountConvention convention,
      LocalDate disbursement,
      LocalDate first) {
    return new Terms(
        AmortizationType.PF,
        convention,
        new BigDecimal(rate),
        repayments,
        1,
        RepaymentFrequency.MONTHS,
        mode,
        grace,
        treatment,
        disbursement,
        first,
        CreditAmortizationTerms.dueDate(first, 1, repayments));
  }

  /** The reference shape: 60 monthly payments at 20% with 12 ZERO_PAYMENT grace periods. */
  static Terms reference(DeferredInterestTreatment treatment) {
    return terms(
        GraceMode.ZERO_PAYMENT,
        12,
        treatment,
        60,
        "20",
        DayCountConvention.THIRTY_360,
        DISBURSEMENT,
        FIRST);
  }

  static Inputs inputs(Terms terms, String principal, Component vat) {
    return new Inputs(terms, new BigDecimal(principal), 2, RoundingMode.HALF_EVEN, vat, NO_CHARGES);
  }

  static Schedule schedule(Terms terms, String principal, Component vat) {
    return CreditAmortizationScheduleCalculator.calculate(inputs(terms, principal, vat));
  }

  static BigDecimal money(String value) {
    return new BigDecimal(value);
  }

  static BigDecimal sum(List<Period> rows, Function<Period, BigDecimal> field) {
    return rows.stream().map(field).reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  /** Identities every complete schedule satisfies, whatever its terms. */
  static void reconciles(Schedule s) {
    var t = s.totals();
    var rows = s.periods();
    assertEquals(s.terms().numberOfRepayments(), rows.size());
    assertEquals(0, t.finalOutstandingPrincipal().signum());
    assertEquals(0, t.finalDeferredInterestBalance().signum());
    assertEquals(s.financedPrincipal().add(t.capitalizedInterest()), t.principal());
    assertEquals(
        t.interestAccrued(),
        t.interest()
            .add(t.deferredInterest())
            .add(t.capitalizedInterest())
            .add(t.waivedInterest()));
    assertEquals(sum(rows, Period::principal), t.principal());
    assertEquals(sum(rows, Period::interestVat), t.interestVat());
    assertEquals(sum(rows, Period::totalPayment), t.payments());
    assertEquals(
        t.payments(),
        t.principal()
            .add(t.interest())
            .add(t.deferredInterest())
            .add(t.interestVat())
            .add(t.otherCharges()));
    for (int k = 0; k < rows.size(); k++) {
      var p = rows.get(k);
      assertEquals(k + 1, p.period());
      assertEquals(
          p.openingPrincipal().add(p.capitalizedInterest()).subtract(p.principal()),
          p.closingPrincipal(),
          "period " + p.period());
      if (k > 0) {
        assertEquals(rows.get(k - 1).closingPrincipal(), p.openingPrincipal());
        assertEquals(rows.get(k - 1).dueDate(), p.fromDate());
      }
      assertEquals(k < s.terms().principalGracePeriods(), p.grace());
    }
    assertEquals(s.terms().maturityDate(), rows.getLast().dueDate());
  }

  @Test
  void simulatorMockupRowsAreReproducedFromItsOwnInputs() {
    // The mockup amortizes 951,170.00 and spreads 171,000.00 of grace interest over 48 payments.
    // Those inputs disagree with each other and with the financing preview, so only the level
    // phase is checked here, with the mockup's own inputs.
    var calculation =
        new Calculation(
            inputs(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951170.00", VAT_16));
    var phase = calculation.levelPhase(13, money("951170.00"), money("171000.00"));
    assertEquals(money("30590.72"), phase.levelInstallment());
    assertEquals(money("34723.22"), phase.fixedInstallment());
    String[][] mockup = {
      {"951170.00", "12201.44", "15852.83", "3562.50", "3106.45"},
      {"938968.56", "12437.32", "15649.48", "3562.50", "3073.92"},
      {"926531.24", "12677.78", "15442.19", "3562.50", "3040.75"},
      {"913853.46", "12922.89", "15230.89", "3562.50", "3006.94"},
      {"900930.57", "13172.73", "15015.51", "3562.50", "2972.48"},
      {"887757.84", "13427.41", "14795.96", "3562.50", "2937.35"},
      {"874330.43", "13687.00", "14572.17", "3562.50", "2901.55"},
      {"860643.43", "13951.61", "14344.06", "3562.50", "2865.05"},
      {"846691.82", "14221.35", "14111.53", "3562.50", "2827.84"},
      {"832470.47", "14496.29", "13874.51", "3562.50", "2789.92"},
      {"817974.18", "14776.56", "13632.90", "3562.50", "2751.26"}
    };
    for (int i = 0; i < mockup.length; i++) {
      var row = phase.periods().get(i);
      assertEquals(13 + i, row.period());
      assertEquals(FIRST.plusMonths(12L + i), row.dueDate());
      assertEquals(money(mockup[i][0]), row.openingPrincipal(), "balance " + row.period());
      assertEquals(money(mockup[i][1]), row.principal(), "principal " + row.period());
      assertEquals(money(mockup[i][2]), row.interest(), "interest " + row.period());
      assertEquals(money(mockup[i][3]), row.deferredInterest(), "deferred " + row.period());
      assertEquals(money(mockup[i][4]), row.interestVat(), "VAT " + row.period());
      assertEquals(money("34723.22"), row.totalPayment(), "total " + row.period());
    }
    assertEquals(LocalDate.of(2028, 2, 29), phase.periods().get(3).dueDate());
    // Mockup totals: 48 × 34,723.22 = 1,666,714.56, and the last installment is 0.09 lower.
    var rows = phase.periods();
    assertEquals(money("951170.00"), sum(rows, Period::principal));
    assertEquals(
        money("616848.68"), sum(rows, Period::interest).add(sum(rows, Period::deferredInterest)));
    assertEquals(money("98695.79"), sum(rows, Period::interestVat));
    assertEquals(money("1666714.47"), sum(rows, Period::totalPayment));
    assertEquals(money("-0.09"), phase.finalInstallmentCorrection());
    assertEquals(money("34723.13"), rows.getLast().totalPayment());
    assertEquals(0, rows.getLast().closingPrincipal().signum());
    assertEquals(0, rows.getLast().deferredInterestBalance().signum());
  }

  @Test
  void referencePolicyDefersTheGraceInterestOfTheActualFinancedPrincipal() {
    // 951,750.00 is the financing preview's principal for the reference quotation.
    var s = schedule(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951750.00", VAT_16);
    reconciles(s);
    var rows = s.periods();
    for (int k = 0; k < 12; k++) {
      var p = rows.get(k);
      assertEquals(money("0.00"), p.totalPayment());
      assertEquals(money("15862.50"), p.interestAccrued());
      assertEquals(money("0.00"), p.interest());
      assertEquals(money("0.00"), p.interestVat());
      assertEquals(money("951750.00"), p.closingPrincipal());
      assertEquals(
          money("15862.50").multiply(BigDecimal.valueOf(k + 1)), p.deferredInterestBalance());
    }
    assertEquals(InstallmentBasis.PRINCIPAL_INTEREST_AND_VAT, s.installmentBasis());
    assertEquals(money("951750.00"), s.amortizedPrincipal());
    assertEquals(money("30609.37"), s.levelInstallment());
    assertEquals(money("35209.49"), s.fixedInstallment());
    // Every amortizing installment, period 13 included, is the fixed amount except the last.
    for (int k = 12; k < 59; k++) {
      assertEquals(s.fixedInstallment(), rows.get(k).totalPayment(), "period " + (k + 1));
      assertEquals(money("3965.62"), rows.get(k).deferredInterest());
    }
    assertEquals(money("3965.86"), rows.getLast().deferredInterest());
    assertEquals(money("190350.00"), s.totals().deferredInterest());
    assertEquals(money("951750.00"), s.totals().principal());
    assertEquals(0, s.totals().capitalizedInterest().signum());
    assertEquals(0, s.totals().waivedInterest().signum());
    assertNull(s.principalInstallment());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 6, 12, 23})
  void zeroPaymentGraceAccumulatesInterestForItsWholeDuration(int grace) {
    var s =
        schedule(
            terms(
                GraceMode.ZERO_PAYMENT,
                grace,
                DeferredInterestTreatment.DISTRIBUTE_EVENLY,
                60,
                "20",
                DayCountConvention.THIRTY_360,
                DISBURSEMENT,
                FIRST),
            "951750.00",
            VAT_16);
    reconciles(s);
    var deferred = money("15862.50").multiply(BigDecimal.valueOf(grace));
    assertEquals(deferred, s.periods().get(grace - 1).deferredInterestBalance());
    assertEquals(deferred, s.totals().deferredInterest());
    assertEquals(grace, s.periods().stream().filter(Period::grace).count());
    assertTrue(
        s.periods().stream()
            .filter(Period::grace)
            .allMatch(p -> p.totalPayment().signum() == 0 && p.principal().signum() == 0));
    var amortizing = s.periods().subList(grace, 59);
    assertTrue(amortizing.stream().allMatch(p -> p.totalPayment().equals(s.fixedInstallment())));
  }

  @Test
  void collectingAtTheFirstInstallmentGivesTheSpecificationsPeriod13Shape() {
    // The specification's period 13 (about 251,262) collects all grace interest of 951,170.00 at
    // once; later installments equal the level amount (about 30,590.72).
    var s =
        schedule(
            reference(DeferredInterestTreatment.COLLECT_AT_FIRST_INSTALLMENT), "951170.00", VAT_16);
    reconciles(s);
    var p13 = s.periods().get(12);
    assertEquals(money("190233.96"), p13.deferredInterest());
    assertEquals(
        s.levelInstallment().add(money("190233.96")).add(money("30437.43")), p13.totalPayment());
    assertTrue(p13.totalPayment().subtract(money("251262")).abs().compareTo(BigDecimal.ONE) < 0);
    assertEquals(money("30590.72"), s.levelInstallment());
    assertEquals(s.levelInstallment(), s.fixedInstallment());
    for (int k = 13; k < 59; k++) {
      assertEquals(money("30590.72"), s.periods().get(k).totalPayment(), "period " + (k + 1));
      assertEquals(0, s.periods().get(k).deferredInterest().signum());
    }
  }

  @Test
  void capitalizationTurnsGraceInterestIntoPrincipalOnlyAtTheEndOfGrace() {
    var s = schedule(reference(DeferredInterestTreatment.CAPITALIZE), "951750.00", VAT_16);
    reconciles(s);
    for (int k = 0; k < 11; k++) assertEquals(0, s.periods().get(k).capitalizedInterest().signum());
    var p12 = s.periods().get(11);
    assertEquals(money("190350.00"), p12.capitalizedInterest());
    assertEquals(money("1142100.00"), p12.closingPrincipal());
    assertEquals(0, p12.deferredInterestBalance().signum());
    assertEquals(money("1142100.00"), s.amortizedPrincipal());
    assertEquals(money("951750.00"), s.financedPrincipal());
    assertEquals(money("36731.25"), s.levelInstallment());
    assertEquals(money("1142100.00"), s.totals().principal());
    assertEquals(0, s.totals().deferredInterest().signum());
  }

  @Test
  void waivedGraceInterestIsNeitherCollectedNorCapitalized() {
    var s = schedule(reference(DeferredInterestTreatment.WAIVE), "951750.00", VAT_16);
    reconciles(s);
    assertEquals(money("190350.00"), s.periods().get(11).waivedInterest());
    assertEquals(money("190350.00"), s.totals().waivedInterest());
    assertEquals(money("951750.00"), s.amortizedPrincipal());
    assertEquals(money("30609.37"), s.levelInstallment());
    assertEquals(0, s.totals().deferredInterest().signum());
    assertEquals(0, s.totals().capitalizedInterest().signum());
  }

  @Test
  void interestOnlyGracePaysInterestAndItsVatWithoutDeferral() {
    var s =
        schedule(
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
            VAT_16);
    reconciles(s);
    for (int k = 0; k < 12; k++) {
      var p = s.periods().get(k);
      assertEquals(0, p.principal().signum());
      assertEquals(money("15862.50"), p.interest());
      assertEquals(money("2538.00"), p.interestVat());
      assertEquals(money("18400.50"), p.totalPayment());
      assertEquals(0, p.deferredInterestBalance().signum());
    }
    assertEquals(0, s.totals().deferredInterest().signum());
    assertEquals(money("30609.37"), s.fixedInstallment());
  }

  @Test
  void withoutVatTheLevelInstallmentIsThePlainAnnuity() {
    var s =
        schedule(
            terms(
                GraceMode.NONE,
                0,
                DeferredInterestTreatment.NOT_APPLICABLE,
                12,
                "12",
                DayCountConvention.THIRTY_360,
                DISBURSEMENT,
                FIRST),
            "100000.00",
            NO_VAT);
    reconciles(s);
    assertEquals(InstallmentBasis.PRINCIPAL_AND_INTEREST, s.installmentBasis());
    assertEquals(money("8884.88"), s.levelInstallment());
    assertEquals(money("8884.88"), s.fixedInstallment());
    assertEquals(money("1000.00"), s.periods().getFirst().interest());
    assertEquals(0, s.totals().interestVat().signum());
    for (int k = 0; k < 11; k++) assertEquals(money("8884.88"), s.periods().get(k).totalPayment());
    var last = s.periods().getLast();
    assertEquals(
        last.totalPayment().subtract(s.fixedInstallment()), s.finalInstallmentCorrection());
  }

  @Test
  void zeroRateRepaysEqualPrincipalPartsAndTheLastTakesTheRemainder() {
    var s =
        schedule(
            terms(
                GraceMode.NONE,
                0,
                DeferredInterestTreatment.NOT_APPLICABLE,
                3,
                "0",
                DayCountConvention.THIRTY_360,
                DISBURSEMENT,
                FIRST),
            "1000.00",
            VAT_16);
    reconciles(s);
    assertEquals(
        List.of(money("333.33"), money("333.33"), money("333.34")),
        s.periods().stream().map(Period::principal).toList());
    assertEquals(0, s.totals().interest().signum());
    assertEquals(0, s.totals().interestVat().signum());
    assertEquals(money("0.01"), s.finalInstallmentCorrection());
  }

  @Test
  void anotherVatRateIsUsedAsProvidedAndNeverAssumedToBe16() {
    var calculation =
        new Calculation(
            inputs(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951170.00", vat("8")));
    var phase = calculation.levelPhase(13, money("951170.00"), money("171000.00"));
    assertEquals(money("29761.46"), phase.levelInstallment());
    var p13 = phase.periods().getFirst();
    assertEquals(money("15852.83"), p13.interest());
    assertEquals(money("1553.23"), p13.interestVat());
  }

  @Test
  void unavailableVatOmitsVatAndEveryPaymentTotalInsteadOfInventingThem() {
    var unavailable =
        new Component(ComponentStatus.UNAVAILABLE, null, "NATIVE_TAX_GROUP:31", "No component.");
    var s =
        schedule(reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY), "951750.00", unavailable);
    assertEquals(InstallmentBasis.PRINCIPAL_AND_INTEREST, s.installmentBasis());
    assertNull(s.fixedInstallment());
    assertNull(s.totals().interestVat());
    assertNull(s.totals().payments());
    assertTrue(s.periods().stream().allMatch(p -> p.interestVat() == null));
    assertTrue(s.periods().stream().allMatch(p -> p.totalPayment() == null));
    assertEquals(money("951750.00"), s.totals().principal());
    assertEquals(0, s.totals().finalOutstandingPrincipal().signum());
  }

  @Test
  void unscheduledChargesOmitPaymentTotals() {
    var charges = new Component(ComponentStatus.UNAVAILABLE, null, "POLICY_FEES:X", "Annual.");
    var s =
        CreditAmortizationScheduleCalculator.calculate(
            new Inputs(
                reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY),
                money("951750.00"),
                2,
                RoundingMode.HALF_EVEN,
                VAT_16,
                charges));
    assertNull(s.fixedInstallment());
    assertNull(s.totals().payments());
    assertNull(s.totals().otherCharges());
    assertNotNull(s.totals().interestVat());
  }

  @Test
  void dueDatesAreAnchoredOnTheFirstRepaymentAcrossMonthEnds() {
    var first = LocalDate.of(2027, 1, 31);
    var s =
        schedule(
            terms(
                GraceMode.NONE,
                0,
                DeferredInterestTreatment.NOT_APPLICABLE,
                14,
                "20",
                DayCountConvention.THIRTY_360,
                LocalDate.of(2026, 12, 31),
                first),
            "100000.00",
            VAT_16);
    reconciles(s);
    var due = s.periods().stream().map(Period::dueDate).toList();
    assertEquals(LocalDate.of(2027, 2, 28), due.get(1));
    assertEquals(LocalDate.of(2027, 3, 31), due.get(2));
    assertEquals(LocalDate.of(2028, 2, 29), due.get(13));
    // 30/360 counts whole periods as 30 days whatever the calendar month length.
    assertTrue(s.periods().stream().allMatch(p -> p.days() == 30));
    assertTrue(
        s.periods().stream()
            .allMatch(
                p ->
                    p.interest()
                        .equals(
                            p.openingPrincipal()
                                .multiply(money("20"))
                                .divide(money("1200"), 2, RoundingMode.HALF_EVEN))));
  }

  @Test
  void brokenFirstPeriodsAccrueForTheirActualLength() {
    var disbursement = LocalDate.of(2026, 12, 9);
    var first = LocalDate.of(2027, 1, 20);
    String[][] expected = {
      {"THIRTY_360", "41", "2277.78"},
      {"ACTUAL_360", "42", "2333.33"},
      {"ACTUAL_365", "42", "2301.37"}
    };
    for (var e : expected) {
      var s =
          schedule(
              terms(
                  GraceMode.NONE,
                  0,
                  DeferredInterestTreatment.NOT_APPLICABLE,
                  24,
                  "20",
                  DayCountConvention.valueOf(e[0]),
                  disbursement,
                  first),
              "100000.00",
              VAT_16);
      reconciles(s);
      var p1 = s.periods().getFirst();
      assertEquals(Integer.parseInt(e[1]), p1.days(), e[0]);
      assertEquals(money(e[2]), p1.interest(), e[0]);
    }
  }

  @Test
  void actualActualSplitsAPeriodAcrossCalendarYears() {
    var slot =
        CreditAmortizationScheduleCalculator.slot(
            DayCountConvention.ACTUAL_ACTUAL,
            1,
            LocalDate.of(2027, 12, 15),
            LocalDate.of(2028, 1, 15),
            true,
            1);
    assertEquals(31, slot.days());
    var calculation =
        new Calculation(
            inputs(
                terms(
                    GraceMode.NONE,
                    0,
                    DeferredInterestTreatment.NOT_APPLICABLE,
                    12,
                    "20",
                    DayCountConvention.ACTUAL_ACTUAL,
                    LocalDate.of(2027, 12, 15),
                    LocalDate.of(2028, 1, 15)),
                "100000.00",
                VAT_16));
    // 17 days of 2027 over 365 plus 14 days of 2028 over 366.
    assertEquals(money("1696.53"), calculation.interest(money("100000.00"), slot));
    var leap =
        CreditAmortizationScheduleCalculator.slot(
            DayCountConvention.ACTUAL_365,
            1,
            LocalDate.of(2028, 2, 15),
            LocalDate.of(2028, 3, 15),
            true,
            1);
    assertEquals(29, leap.days());
    assertEquals(money("1589.04"), calculation.interest(money("100000.00"), leap));
  }

  @Test
  void thirtyEDaysCountTheThirtyFirstAsTheThirtieth() {
    assertEquals(
        28,
        CreditAmortizationScheduleCalculator.days360(
            LocalDate.of(2027, 1, 31), LocalDate.of(2027, 2, 28)));
    assertEquals(
        30,
        CreditAmortizationScheduleCalculator.days360(
            LocalDate.of(2027, 3, 31), LocalDate.of(2027, 4, 30)));
    assertEquals(
        41,
        CreditAmortizationScheduleCalculator.days360(
            LocalDate.of(2026, 12, 9), LocalDate.of(2027, 1, 20)));
  }

  @Test
  void aFirstPeriodTooLongForTheLevelInstallmentDoesNotConverge() {
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () ->
                schedule(
                    terms(
                        GraceMode.NONE,
                        0,
                        DeferredInterestTreatment.NOT_APPLICABLE,
                        84,
                        "36",
                        DayCountConvention.THIRTY_360,
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2027, 2, 1)),
                    "100000.00",
                    NO_VAT));
    assertEquals("firstRepaymentDate", failure.getErrors().getFirst().getParameterName());
  }

  @Test
  void roundingModeOnlyMovesCentsAndEveryModeReconciles() {
    var terms = reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY);
    for (var mode : List.of(RoundingMode.HALF_EVEN, RoundingMode.HALF_UP, RoundingMode.DOWN)) {
      var s =
          CreditAmortizationScheduleCalculator.calculate(
              new Inputs(terms, money("951751.01"), 2, mode, VAT_16, NO_CHARGES));
      reconciles(s);
      assertEquals(money("951751.01"), s.totals().principal());
      assertTrue(s.finalInstallmentCorrection().abs().compareTo(BigDecimal.ONE) < 0, mode.name());
    }
  }

  @Test
  void zeroDigitCurrenciesKeepWholeAmounts() {
    var s =
        CreditAmortizationScheduleCalculator.calculate(
            new Inputs(
                reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY),
                money("951750"),
                0,
                RoundingMode.HALF_EVEN,
                VAT_16,
                NO_CHARGES));
    reconciles(s);
    assertTrue(s.periods().stream().allMatch(p -> p.totalPayment().scale() == 0));
  }

  @Test
  void equalInputsGiveEqualSchedules() {
    var terms = reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY);
    assertEquals(schedule(terms, "951750.00", VAT_16), schedule(terms, "951750.00", VAT_16));
  }

  @Test
  void decreasingPaymentsAreNotCalculatedByThisEngine() {
    var t = reference(DeferredInterestTreatment.DISTRIBUTE_EVENLY);
    var pd =
        new Terms(
            AmortizationType.PD,
            t.dayCountConvention(),
            t.annualInterestRate(),
            t.numberOfRepayments(),
            1,
            RepaymentFrequency.MONTHS,
            GraceMode.INTEREST_ONLY,
            12,
            DeferredInterestTreatment.NOT_APPLICABLE,
            t.expectedDisbursementDate(),
            t.firstRepaymentDate(),
            t.maturityDate());
    assertThrows(PlatformApiDataValidationException.class, () -> schedule(pd, "951750.00", VAT_16));
  }

  @Test
  void interestVatComesFromTheReferencedNativeTaxGroup() {
    var policy = CreditProductPolicyFixtures.policy();
    var applied =
        CreditAmortizationScheduleCalculator.interestVat(
            policy, new NativeTaxGroup(31, "IVA", money("8"), 1));
    assertEquals(ComponentStatus.APPLIED, applied.status());
    assertEquals(money("8"), applied.rate());
    assertEquals("NATIVE_TAX_GROUP:31", applied.source());
    assertEquals(
        ComponentStatus.UNAVAILABLE,
        CreditAmortizationScheduleCalculator.interestVat(
                policy, new NativeTaxGroup(31, "IVA", null, 0))
            .status());
    assertEquals(
        ComponentStatus.UNAVAILABLE,
        CreditAmortizationScheduleCalculator.interestVat(policy, null).status());
    var untaxed = withVatAndFees(policy, new VatPolicy(31L, false, false), policy.fees());
    assertEquals(
        ComponentStatus.NOT_APPLICABLE,
        CreditAmortizationScheduleCalculator.interestVat(
                untaxed, new NativeTaxGroup(31, "IVA", money("16"), 1))
            .status());
    assertEquals(
        ComponentStatus.NOT_APPLICABLE,
        CreditAmortizationScheduleCalculator.interestVat(
                withVatAndFees(policy, null, policy.fees()), null)
            .status());
  }

  @Test
  void annualFeesFinancedInLaterYearsAreReportedAsUnscheduled() {
    var policy = CreditProductPolicyFixtures.policy();
    assertEquals(
        ComponentStatus.NOT_APPLICABLE,
        CreditAmortizationScheduleCalculator.otherCharges(policy).status());
    var annual =
        new FeePolicy(
            "ANNUAL_INSURANCE",
            FeeCategory.LIFE_INSURANCE,
            22L,
            FeeRecurrence.ANNUAL,
            FeeTreatment.FINANCED,
            List.of(FeeTreatment.FINANCED),
            AnnualFeeFinancing.FINANCE_FULL_TERM,
            false);
    var charges =
        CreditAmortizationScheduleCalculator.otherCharges(
            withVatAndFees(policy, policy.vat(), List.of(annual)));
    assertEquals(ComponentStatus.UNAVAILABLE, charges.status());
    assertEquals("POLICY_FEES:ANNUAL_INSURANCE", charges.source());
  }

  static Policy withVatAndFees(Policy p, VatPolicy vat, List<FeePolicy> fees) {
    return new Policy(
        p.productCode(),
        p.displayName(),
        p.applicability(),
        p.targetCustomerTypes(),
        p.currencyCode(),
        p.supportedAmortizationTypes(),
        p.defaultAmortizationType(),
        p.interestRate(),
        p.term(),
        p.gracePolicies(),
        p.downPayment(),
        p.renewal(),
        fees,
        vat,
        p.collateral(),
        p.bonuses(),
        p.accountOverrides());
  }
}
