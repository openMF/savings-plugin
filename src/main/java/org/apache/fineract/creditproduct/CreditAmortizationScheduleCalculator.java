/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewValidation.invalid;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Component;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.InstallmentBasis;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Period;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Totals;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AnnualFeeFinancing;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;

/**
 * Deterministic quotation schedule arithmetic. Every amount is a BigDecimal rounded once, to the
 * currency precision with the tenant rounding mode; only the annuity factor uses a 40-digit
 * intermediate precision. Nothing is balanced with a hidden plug: the last installment repays the
 * exact remaining principal and its rounding difference is reported.
 *
 * <p>Interest for a period is {@code balance × annual rate × year fraction}. THIRTY_360 counts a
 * whole monthly period as 30 days per month and a broken first period with 30E/360; the ACTUAL
 * conventions count calendar days over 360, 365 or, for ACTUAL_ACTUAL, the length of each calendar
 * year the period spans.
 *
 * <p>PF (fixed payments) levels the installment with the annuity of the post-grace principal at the
 * nominal periodic rate {@code annual × every / 1200}. When VAT applies to interest, the rate is
 * grossed up by the VAT rate so the level amount covers principal, interest and VAT, as the
 * simulator does. Deferred grace interest and its VAT are added on top of that amount.
 *
 * <p>PD (decreasing payments) repays an equal principal portion of the post-grace principal each
 * period, as native EQUAL_PRINCIPAL does; interest on the declining balance and its VAT come on
 * top, so installments decrease. Grace periods pay interest and VAT only.
 */
public final class CreditAmortizationScheduleCalculator {
  static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  static final MathContext ANNUITY = new MathContext(40, RoundingMode.HALF_EVEN);

  private CreditAmortizationScheduleCalculator() {}

  /**
   * @param principal the total financed principal of the financing preview
   * @param interestVat VAT on interest, from {@link #interestVat}
   * @param otherCharges per-installment charges, from {@link #otherCharges}
   */
  public record Inputs(
      Terms terms,
      BigDecimal principal,
      int digits,
      RoundingMode mode,
      Component interestVat,
      Component otherCharges) {}

  public static Schedule calculate(Inputs in) {
    var calculation = new Calculation(in);
    return switch (in.terms().amortizationType()) {
      case PF -> calculation.fixedPayments();
      case PD -> calculation.decreasingPayments();
    };
  }

  /** VAT on interest comes from the native tax group the policy version references. */
  public static Component interestVat(Policy policy, NativeTaxGroup group) {
    var vat = policy.vat();
    if (vat == null || !Boolean.TRUE.equals(vat.applyToInterest()))
      return new Component(
          ComponentStatus.NOT_APPLICABLE,
          null,
          null,
          "The policy version applies no VAT to interest.");
    String source = "NATIVE_TAX_GROUP:" + vat.taxGroupId();
    if (group == null || group.activeComponents() == 0 || group.activePercentage() == null)
      return new Component(
          ComponentStatus.UNAVAILABLE,
          null,
          source,
          "The native tax group has no active component on the calculation date.");
    return new Component(
        ComponentStatus.APPLIED,
        group.activePercentage(),
        source,
        "Active native tax components of " + group.name() + " on the calculation date.");
  }

  /**
   * One-time fees belong to the financing breakdown. Annual fees financed in later years would add
   * to installments; until fees are integrated (PR 05) they make the totals unavailable.
   */
  public static Component otherCharges(Policy policy) {
    var scheduled =
        policy.fees().stream()
            .filter(
                f ->
                    f.recurrence() == FeeRecurrence.ANNUAL
                        && (f.annualFinancing() == AnnualFeeFinancing.FINANCE_FULL_TERM
                            || f.annualFinancing()
                                == AnnualFeeFinancing.CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT))
            .map(f -> f.code())
            .toList();
    if (scheduled.isEmpty())
      return new Component(
          ComponentStatus.NOT_APPLICABLE,
          null,
          null,
          "No verified per-installment charge applies; one-time fees are in the financing"
              + " breakdown.");
    return new Component(
        ComponentStatus.UNAVAILABLE,
        null,
        "POLICY_FEES:" + String.join(",", scheduled),
        "Annual fees financed in later years are not scheduled yet.");
  }

  /** A repayment period's dates and the share of a year its interest covers. */
  record Slot(
      int period, LocalDate from, LocalDate due, int days, long numerator, long denominator) {}

  static List<Slot> slots(Terms t) {
    List<Slot> result = new ArrayList<>();
    LocalDate from = t.expectedDisbursementDate();
    int every = t.repaymentEvery();
    for (int k = 1; k <= t.numberOfRepayments(); k++) {
      LocalDate due = CreditAmortizationTerms.dueDate(t.firstRepaymentDate(), every, k);
      // Every period after the first is a whole period by construction; the first is whole when it
      // ends one interval after the disbursement.
      boolean whole = k > 1 || due.equals(from.plusMonths(every));
      result.add(slot(t.dayCountConvention(), k, from, due, whole, every));
      from = due;
    }
    return List.copyOf(result);
  }

  static Slot slot(
      DayCountConvention convention,
      int period,
      LocalDate from,
      LocalDate due,
      boolean whole,
      int every) {
    int actual = (int) ChronoUnit.DAYS.between(from, due);
    return switch (convention) {
      case THIRTY_360 -> {
        int days = whole ? 30 * every : days360(from, due);
        yield new Slot(period, from, due, days, days, 360);
      }
      case ACTUAL_360 -> new Slot(period, from, due, actual, actual, 360);
      case ACTUAL_365 -> new Slot(period, from, due, actual, actual, 365);
      case ACTUAL_ACTUAL -> {
        // Each calendar year's days over that year's length, summed exactly over 365 × 366.
        long denominator = 365L * 366L, numerator = 0;
        LocalDate start = from;
        while (start.isBefore(due)) {
          LocalDate yearEnd = LocalDate.of(start.getYear() + 1, 1, 1);
          LocalDate end = due.isBefore(yearEnd) ? due : yearEnd;
          numerator += ChronoUnit.DAYS.between(start, end) * (denominator / start.lengthOfYear());
          start = end;
        }
        yield new Slot(period, from, due, actual, numerator, denominator);
      }
    };
  }

  /** 30E/360: day 31 counts as day 30 at either end. */
  static int days360(LocalDate from, LocalDate to) {
    int d1 = Math.min(from.getDayOfMonth(), 30), d2 = Math.min(to.getDayOfMonth(), 30);
    return 360 * (to.getYear() - from.getYear())
        + 30 * (to.getMonthValue() - from.getMonthValue())
        + d2
        - d1;
  }

  /** The level installment and periods of a PF amortization phase. */
  record LevelPhase(
      List<Period> periods,
      BigDecimal levelInstallment,
      BigDecimal fixedInstallment,
      BigDecimal finalInstallmentCorrection) {}

  static final class Calculation {
    final Terms terms;
    final BigDecimal principal;
    final int digits;
    final RoundingMode mode;
    final Component vat;
    final Component charges;
    final List<Slot> slots;

    Calculation(Inputs in) {
      this.terms = in.terms();
      this.principal = in.principal().setScale(in.digits(), RoundingMode.UNNECESSARY);
      this.digits = in.digits();
      this.mode = in.mode();
      this.vat = in.interestVat();
      this.charges = in.otherCharges();
      this.slots = slots(in.terms());
    }

    Schedule fixedPayments() {
      List<Period> rows = new ArrayList<>();
      BigDecimal balance = principal, deferred = zero();
      int grace = terms.principalGracePeriods();
      for (int k = 1; k <= grace; k++) {
        var s = slots.get(k - 1);
        BigDecimal accrued = interest(balance, s);
        BigDecimal payable = zero(), capitalized = zero(), waived = zero();
        if (terms.graceMode() == GraceMode.INTEREST_ONLY) payable = accrued;
        else deferred = deferred.add(accrued);
        // Deferred interest becomes principal or is forgiven only when the policy says so.
        if (k == grace && terms.graceMode() == GraceMode.ZERO_PAYMENT)
          switch (terms.deferredInterestTreatment()) {
            case CAPITALIZE -> {
              capitalized = deferred;
              deferred = zero();
            }
            case WAIVE -> {
              waived = deferred;
              deferred = zero();
            }
            default -> {}
          }
        BigDecimal tax = vat(payable);
        rows.add(
            new Period(
                k,
                s.from(),
                s.due(),
                s.days(),
                true,
                balance,
                zero(),
                accrued,
                payable,
                zero(),
                tax,
                charge(),
                total(zero(), payable, zero(), tax),
                capitalized,
                waived,
                balance.add(capitalized),
                deferred));
        balance = balance.add(capitalized);
      }
      var phase = levelPhase(grace + 1, balance, deferred);
      rows.addAll(phase.periods());
      return schedule(
          rows,
          balance,
          vatApplied()
              ? InstallmentBasis.PRINCIPAL_INTEREST_AND_VAT
              : InstallmentBasis.PRINCIPAL_AND_INTEREST,
          phase.levelInstallment(),
          phase.fixedInstallment(),
          null,
          phase.finalInstallmentCorrection());
    }

    /**
     * PD: interest-only grace, then an equal principal portion in currency precision with the last
     * installment repaying the remainder. No interest is deferred, capitalized or waived.
     */
    Schedule decreasingPayments() {
      if (terms.graceMode() == GraceMode.ZERO_PAYMENT)
        throw invalid("graceMode", "Decreasing payment (PD) quotations do not defer interest.");
      List<Period> rows = new ArrayList<>();
      BigDecimal balance = principal;
      int grace = terms.principalGracePeriods(), last = terms.numberOfRepayments();
      BigDecimal portion = evenShare(balance, last - grace);
      for (int k = 1; k <= last; k++) {
        var s = slots.get(k - 1);
        BigDecimal interest = interest(balance, s);
        boolean inGrace = k <= grace;
        BigDecimal paid = inGrace ? zero() : k == last ? balance : portion;
        BigDecimal tax = vat(interest);
        rows.add(
            new Period(
                k,
                s.from(),
                s.due(),
                s.days(),
                inGrace,
                balance,
                paid,
                interest,
                interest,
                zero(),
                tax,
                charge(),
                total(paid, interest, zero(), tax),
                zero(),
                zero(),
                balance.subtract(paid),
                zero()));
        balance = balance.subtract(paid);
      }
      return schedule(
          rows,
          principal,
          vatApplied()
              ? InstallmentBasis.PRINCIPAL_INTEREST_AND_VAT
              : InstallmentBasis.PRINCIPAL_AND_INTEREST,
          null,
          null,
          portion,
          rows.getLast().principal().subtract(portion));
    }

    /**
     * The post-grace PF installments from period {@code first} to maturity, amortizing {@code
     * balance} and collecting {@code deferred} grace interest as the treatment says.
     */
    LevelPhase levelPhase(int first, BigDecimal balance, BigDecimal deferred) {
      int last = terms.numberOfRepayments(), n = last - first + 1;
      BigDecimal level = annuity(balance, n);
      var treatment = terms.deferredInterestTreatment();
      BigDecimal share =
          treatment == DeferredInterestTreatment.DISTRIBUTE_EVENLY
              ? evenShare(deferred, n)
              : zero();
      BigDecimal fixed = null;
      if (vat.status() != ComponentStatus.UNAVAILABLE && charge() != null)
        fixed = level.add(share).add(vatApplied() ? vat(share) : zero()).add(charge());
      List<Period> rows = new ArrayList<>();
      BigDecimal correction = zero();
      for (int k = first; k <= last; k++) {
        var s = slots.get(k - 1);
        BigDecimal interest = interest(balance, s);
        BigDecimal collected =
            switch (treatment) {
              case COLLECT_AT_FIRST_INSTALLMENT -> k == first ? deferred : zero();
              case DISTRIBUTE_EVENLY -> k == last ? deferred : share;
              default -> zero();
            };
        BigDecimal tax = vat(interest.add(collected));
        // The level amount already carries VAT on interest when it applies; collected deferred
        // interest and its VAT come on top. Principal is what remains of the scheduled amount.
        BigDecimal scheduled =
            level
                .add(collected)
                .add(vatApplied() ? vat(collected) : zero())
                .subtract(interest)
                .subtract(collected)
                .subtract(vatApplied() ? tax : zero());
        BigDecimal paid = scheduled;
        if (k == last) {
          paid = balance;
          correction = balance.subtract(scheduled);
        } else if (scheduled.signum() < 0 || scheduled.compareTo(balance) > 0)
          throw nonConvergent(k, s);
        rows.add(
            new Period(
                k,
                s.from(),
                s.due(),
                s.days(),
                false,
                balance,
                paid,
                interest,
                interest,
                collected,
                tax,
                charge(),
                total(paid, interest, collected, tax),
                zero(),
                zero(),
                balance.subtract(paid),
                deferred.subtract(collected)));
        balance = balance.subtract(paid);
        deferred = deferred.subtract(collected);
      }
      return new LevelPhase(List.copyOf(rows), level, fixed, correction);
    }

    /**
     * Equal parts in the currency precision; the last part takes the remainder, so the parts never
     * exceed the amount.
     */
    BigDecimal evenShare(BigDecimal deferred, int n) {
      BigDecimal count = BigDecimal.valueOf(n);
      BigDecimal share = deferred.divide(count, digits, mode);
      if (share.multiply(BigDecimal.valueOf(n - 1L)).compareTo(deferred) > 0)
        share = deferred.divide(count, digits, RoundingMode.DOWN);
      return share;
    }

    /**
     * The level amount that repays {@code balance} over {@code n} periods at the nominal periodic
     * rate, grossed up by VAT on interest when it applies.
     */
    BigDecimal annuity(BigDecimal balance, int n) {
      BigDecimal rate =
          terms
              .annualInterestRate()
              .multiply(BigDecimal.valueOf(terms.repaymentEvery()))
              .divide(BigDecimal.valueOf(1200), ANNUITY);
      if (vatApplied())
        rate = rate.multiply(BigDecimal.ONE.add(vat.rate().movePointLeft(2)), ANNUITY);
      if (rate.signum() == 0) return balance.divide(BigDecimal.valueOf(n), digits, mode);
      BigDecimal factor = BigDecimal.ONE.add(rate).pow(n, ANNUITY);
      return balance
          .multiply(rate)
          .multiply(factor)
          .divide(factor.subtract(BigDecimal.ONE), digits, mode);
    }

    BigDecimal interest(BigDecimal balance, Slot s) {
      return balance
          .multiply(terms.annualInterestRate())
          .multiply(BigDecimal.valueOf(s.numerator()))
          .divide(BigDecimal.valueOf(s.denominator()).multiply(HUNDRED), digits, mode);
    }

    boolean vatApplied() {
      return vat.status() == ComponentStatus.APPLIED;
    }

    /** VAT on a base, zero when VAT does not apply and null when it cannot be verified. */
    BigDecimal vat(BigDecimal base) {
      return switch (vat.status()) {
        case APPLIED -> base.multiply(vat.rate()).movePointLeft(2).setScale(digits, mode);
        case NOT_APPLICABLE -> zero();
        case UNAVAILABLE -> null;
      };
    }

    BigDecimal charge() {
      return charges.status() == ComponentStatus.NOT_APPLICABLE ? zero() : null;
    }

    BigDecimal total(
        BigDecimal principal, BigDecimal interest, BigDecimal deferred, BigDecimal tax) {
      BigDecimal charge = charge();
      return tax == null || charge == null
          ? null
          : principal.add(interest).add(deferred).add(tax).add(charge);
    }

    Schedule schedule(
        List<Period> rows,
        BigDecimal amortized,
        InstallmentBasis basis,
        BigDecimal level,
        BigDecimal fixed,
        BigDecimal principalInstallment,
        BigDecimal correction) {
      BigDecimal paid = zero(), accrued = zero(), interest = zero(), deferred = zero();
      BigDecimal capitalized = zero(), waived = zero(), tax = zero(), charge = zero();
      BigDecimal payments = zero();
      for (var p : rows) {
        paid = paid.add(p.principal());
        accrued = accrued.add(p.interestAccrued());
        interest = interest.add(p.interest());
        deferred = deferred.add(p.deferredInterest());
        capitalized = capitalized.add(p.capitalizedInterest());
        waived = waived.add(p.waivedInterest());
        tax = add(tax, p.interestVat());
        charge = add(charge, p.otherCharges());
        payments = add(payments, p.totalPayment());
      }
      var lastRow = rows.getLast();
      // Internal reconciliation: these identities hold by construction for every schedule.
      if (lastRow.closingPrincipal().signum() != 0
          || lastRow.deferredInterestBalance().signum() != 0
          || paid.compareTo(principal.add(capitalized)) != 0
          || accrued.compareTo(interest.add(deferred).add(capitalized).add(waived)) != 0)
        throw new IllegalStateException("Quotation schedule does not reconcile.");
      return new Schedule(
          terms,
          principal,
          amortized,
          basis,
          level,
          fixed,
          principalInstallment,
          correction,
          vat,
          charges,
          List.copyOf(rows),
          new Totals(
              paid,
              accrued,
              interest,
              deferred,
              capitalized,
              waived,
              tax,
              charge,
              payments,
              lastRow.closingPrincipal(),
              lastRow.deferredInterestBalance()));
    }

    RuntimeException nonConvergent(int period, Slot s) {
      boolean broken =
          !terms
              .firstRepaymentDate()
              .equals(terms.expectedDisbursementDate().plusMonths(terms.repaymentEvery()));
      return invalid(
          s.period() == 1 && broken ? "firstRepaymentDate" : "annualInterestRate",
          "The level installment does not amortize the principal in period "
              + period
              + "; these terms do not converge.");
    }

    BigDecimal zero() {
      return BigDecimal.ZERO.setScale(digits);
    }

    static BigDecimal add(BigDecimal a, BigDecimal b) {
      return a == null || b == null ? null : a.add(b);
    }
  }
}
