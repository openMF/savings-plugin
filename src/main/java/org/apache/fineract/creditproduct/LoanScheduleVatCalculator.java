/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationScheduleCalculator.HUNDRED;
import static org.apache.fineract.creditproduct.LoanScheduleVatData.VatStatus.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.VatAmountMode;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Breakdown;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Category;
import org.apache.fineract.creditproduct.LoanScheduleVatData.CategoryTotal;
import org.apache.fineract.creditproduct.LoanScheduleVatData.ChargeLine;
import org.apache.fineract.creditproduct.LoanScheduleVatData.DataAvailability;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Notice;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Period;
import org.apache.fineract.creditproduct.LoanScheduleVatData.PolicyReference;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Totals;
import org.apache.fineract.creditproduct.LoanScheduleVatData.VatStatus;

/**
 * Deterministic VAT breakdown of native installments. Every amount is a BigDecimal rounded to the
 * loan currency precision with the tenant rounding mode.
 *
 * <p>Charges are placed on installments as native Fineract places them: instalment fees by their
 * per-installment rows, charges due at disbursement or down payment outside the installments, and
 * every other charge on the installment whose period contains its due date (the first regular
 * period includes its start date). The placed charges must sum to the native installment fee and
 * penalty amounts; otherwise those categories are unavailable rather than guessed.
 *
 * <p>Native Fineract records a charge's VAT once, as tax details on the loan charge, and posts it
 * in proportion to what is paid. A charge's VAT is shared over its installments the same way: each
 * share is the rounded VAT on the cumulative amount less the rounded VAT on the amount before it,
 * so the shares sum exactly to the recorded VAT rounded once.
 */
final class LoanScheduleVatCalculator {
  static final int DISBURSEMENT = 1;
  static final int INSTALMENT_FEE = 8;
  static final int TRANCHE_DISBURSEMENT = 12;
  static final int DOWN_PAYMENT = 17;
  static final String RECORDED_SOURCE = "NATIVE_LOAN_CHARGE_TAX";

  private LoanScheduleVatCalculator() {}

  /** A native m_loan_repayment_schedule row; null native amounts are zero, as natively. */
  record Installment(
      int number,
      LocalDate fromDate,
      LocalDate dueDate,
      boolean downPayment,
      boolean completed,
      LocalDate obligationsMetOnDate,
      BigDecimal principal,
      BigDecimal interest,
      BigDecimal interestWaived,
      BigDecimal interestWrittenOff,
      BigDecimal fees,
      BigDecimal penalties) {}

  /**
   * An active native loan charge.
   *
   * @param tax the sum of its native tax details: the VAT native posts; zero when none
   */
  record Charge(
      long loanChargeId,
      long chargeId,
      String name,
      boolean penalty,
      int chargeTimeType,
      LocalDate dueDate,
      BigDecimal amount,
      BigDecimal paid,
      BigDecimal waived,
      BigDecimal writtenOff,
      BigDecimal tax) {}

  /** A native m_loan_installment_charge row of an instalment fee. */
  record InstallmentCharge(
      long loanChargeId,
      int installment,
      BigDecimal amount,
      BigDecimal paid,
      BigDecimal waived,
      BigDecimal writtenOff) {}

  /**
   * @param policy the version effective on the submission date, or null
   * @param interestTaxGroups the policy VAT tax group on each due date; null when not resolved
   */
  record Inputs(
      long loanId,
      String accountNo,
      long loanProductId,
      String currencyCode,
      int digits,
      RoundingMode mode,
      LocalDate submittedOnDate,
      LocalDate businessDate,
      PolicyReference policyReference,
      Policy policy,
      List<Installment> installments,
      List<Charge> charges,
      List<InstallmentCharge> installmentCharges,
      Function<LocalDate, NativeTaxGroup> interestTaxGroups) {}

  /** One charge's share of one installment, or the charge outside the installments. */
  private record Slice(
      Charge charge,
      Integer installment,
      BigDecimal amount,
      BigDecimal paid,
      BigDecimal waived,
      BigDecimal writtenOff) {}

  static Breakdown calculate(Inputs in) {
    return new Calculation(in).breakdown();
  }

  private static final class Calculation {
    final Inputs in;
    final List<Notice> notices = new ArrayList<>();
    final Map<Integer, List<ChargeLine>> lines = new HashMap<>();
    final List<ChargeLine> outside = new ArrayList<>();
    final Set<Long> lateInterestCharges;

    Calculation(Inputs in) {
      this.in = in;
      var p = in.policy();
      this.lateInterestCharges =
          p == null || p.lateInterest() == null
              ? null
              : Set.copyOf(p.lateInterest().penaltyChargeIds());
    }

    Breakdown breakdown() {
      if (in.policy() == null)
        notice(
            "CREDIT_POLICY_VERSION_UNAVAILABLE",
            null,
            null,
            "No published credit product policy version was effective on the submission date "
                + in.submittedOnDate()
                + "; interest VAT cannot be projected and no penalty is classified as late"
                + " interest.");
      else if (!in.policy().currencyCode().equals(in.currencyCode()))
        notice(
            "CREDIT_POLICY_CURRENCY_MISMATCH",
            null,
            null,
            "The policy currency differs from the loan currency; interest VAT is unavailable.");
      placeCharges();
      List<Period> periods = new ArrayList<>();
      boolean unclassified = false;
      for (var installment : in.installments()) {
        var period = period(installment);
        unclassified |= period.lateInterest().status() == UNAVAILABLE && period.reconciled();
        periods.add(period);
      }
      if (unclassified)
        notice(
            "LATE_INTEREST_CLASSIFICATION_UNAVAILABLE",
            null,
            null,
            "Native penalties are reported as other penalties: the loan's policy version lists no"
                + " penalty charge approved as late interest.");
      if (periods.stream().anyMatch(p -> p.ordinaryInterest().status() == PROJECTED))
        notice(
            "INTEREST_VAT_NOT_POSTED_NATIVELY",
            null,
            null,
            "Native Fineract has no VAT on interest. Ordinary interest VAT is projected from the"
                + " policy version: it is not in the native amount due, not collected by native"
                + " repayments and not posted to the ledger.");
      var outsideCategory =
          recorded(
              outside,
              "No charge is collected outside the installments.",
              "Charges collected at disbursement, at down payment or outside every installment"
                  + " period; they are not installment obligations.",
              true);
      boolean partial =
          outsideCategory.status() == UNAVAILABLE
              || periods.stream()
                  .anyMatch(
                      p ->
                          p.ordinaryInterest().status() == UNAVAILABLE
                              || p.fees().status() == UNAVAILABLE
                              || p.lateInterest().status() == UNAVAILABLE
                              || p.otherPenalties().status() == UNAVAILABLE);
      return new Breakdown(
          in.loanId(),
          in.accountNo(),
          in.loanProductId(),
          in.currencyCode(),
          in.digits(),
          in.submittedOnDate(),
          in.businessDate(),
          partial ? DataAvailability.PARTIAL : DataAvailability.COMPLETE,
          in.policyReference(),
          List.copyOf(periods),
          outsideCategory,
          totals(periods, outsideCategory),
          List.copyOf(notices));
    }

    // ---- charges ------------------------------------------------------------------------------

    void placeCharges() {
      Map<Long, List<InstallmentCharge>> byCharge = new LinkedHashMap<>();
      for (var row : in.installmentCharges())
        byCharge.computeIfAbsent(row.loanChargeId(), k -> new ArrayList<>()).add(row);
      Integer first =
          in.installments().stream()
              .filter(i -> !i.downPayment())
              .map(Installment::number)
              .min(Integer::compare)
              .orElse(null);
      for (var charge : in.charges()) {
        List<Slice> slices = new ArrayList<>();
        int time = charge.chargeTimeType();
        if (time == DISBURSEMENT || time == TRANCHE_DISBURSEMENT || time == DOWN_PAYMENT)
          slices.add(whole(charge, null));
        else if (time == INSTALMENT_FEE) {
          var rows = byCharge.getOrDefault(charge.loanChargeId(), List.of());
          rows.stream()
              .sorted(Comparator.comparingInt(InstallmentCharge::installment))
              .forEach(
                  r ->
                      slices.add(
                          new Slice(
                              charge,
                              r.installment(),
                              zeroIfNull(r.amount()),
                              zeroIfNull(r.paid()),
                              zeroIfNull(r.waived()),
                              zeroIfNull(r.writtenOff()))));
          if (rows.isEmpty()) {
            notice(
                "CHARGE_NOT_ON_SCHEDULE",
                null,
                charge.loanChargeId(),
                "The instalment fee has no native installment rows.");
            slices.add(whole(charge, null));
          }
        } else {
          Integer installment = null;
          if (charge.dueDate() != null)
            for (var i : in.installments())
              if (inPeriod(charge.dueDate(), i, Objects.equals(first, i.number()))) {
                installment = i.number();
                break;
              }
          if (installment == null)
            notice(
                "CHARGE_NOT_ON_SCHEDULE",
                null,
                charge.loanChargeId(),
                "The charge's due date is outside every installment period.");
          slices.add(whole(charge, installment));
        }
        share(charge, slices);
        policyNotices(charge);
      }
    }

    static boolean inPeriod(LocalDate date, Installment i, boolean first) {
      if (i.fromDate() == null || i.dueDate() == null) return false;
      boolean afterStart = first ? !date.isBefore(i.fromDate()) : date.isAfter(i.fromDate());
      return afterStart && !date.isAfter(i.dueDate());
    }

    static Slice whole(Charge c, Integer installment) {
      return new Slice(
          c,
          installment,
          zeroIfNull(c.amount()),
          zeroIfNull(c.paid()),
          zeroIfNull(c.waived()),
          zeroIfNull(c.writtenOff()));
    }

    /** Shares the charge's recorded VAT over its slices with cumulative rounding. */
    void share(Charge charge, List<Slice> slices) {
      BigDecimal total = zeroIfNull(charge.amount());
      BigDecimal tax = zeroIfNull(charge.tax());
      BigDecimal rate =
          tax.signum() == 0
              ? BigDecimal.ZERO
              : total.signum() == 0
                  ? null
                  : tax.multiply(HUNDRED)
                      .divide(total, 4, RoundingMode.HALF_UP)
                      .stripTrailingZeros();
      BigDecimal cumulative = BigDecimal.ZERO;
      BigDecimal before = zero();
      for (var s : slices) {
        cumulative = cumulative.add(s.amount());
        BigDecimal after = proportion(tax, cumulative, total);
        BigDecimal vat = after.subtract(before);
        before = after;
        var gross = round(s.amount());
        // VAT on each part of the slice, rounded cumulatively so the parts sum to the slice VAT.
        BigDecimal paid = proportion(vat, s.paid(), s.amount());
        BigDecimal paidOrWaived = proportion(vat, s.paid().add(s.waived()), s.amount());
        BigDecimal settled =
            proportion(vat, s.paid().add(s.waived()).add(s.writtenOff()), s.amount());
        var line =
            new ChargeLine(
                charge.loanChargeId(),
                charge.chargeId(),
                charge.name(),
                charge.penalty(),
                charge.chargeTimeType(),
                charge.dueDate(),
                gross,
                gross.subtract(vat),
                vat,
                rate,
                paid,
                paidOrWaived.subtract(paid),
                settled.subtract(paidOrWaived),
                vat.subtract(settled));
        if (s.installment() == null) outside.add(line);
        else lines.computeIfAbsent(s.installment(), k -> new ArrayList<>()).add(line);
      }
    }

    /** Differences between native recorded fee VAT and the fee policy of the loan's version. */
    void policyNotices(Charge charge) {
      if (charge.penalty()) return;
      BigDecimal tax = zeroIfNull(charge.tax());
      BigDecimal amount = zeroIfNull(charge.amount());
      FeePolicy fee =
          in.policy() == null
              ? null
              : in.policy().fees().stream()
                  .filter(f -> Objects.equals(f.chargeId(), charge.chargeId()))
                  .findFirst()
                  .orElse(null);
      boolean taxable = fee != null && Boolean.TRUE.equals(fee.vatApplicable());
      if (!taxable) {
        if (tax.signum() > 0)
          notice(
              "NATIVE_FEE_VAT_OUTSIDE_POLICY",
              null,
              charge.loanChargeId(),
              "Native recorded VAT of "
                  + round(tax).toPlainString()
                  + " on a fee the policy version does not mark as taxable; it is reported as"
                  + " recorded.");
        return;
      }
      if (tax.signum() == 0) {
        if (amount.signum() > 0)
          notice(
              "POLICY_FEE_VAT_NOT_RECORDED",
              null,
              charge.loanChargeId(),
              "The policy version marks the fee taxable but native recorded no VAT for it (the"
                  + " native charge has no tax group); the recorded VAT is zero.");
        return;
      }
      var mode = fee.vatAmountMode();
      BigDecimal rate = tax.multiply(HUNDRED).divide(amount, 20, RoundingMode.HALF_EVEN);
      String expected =
          mode == VatAmountMode.TAX_INCLUSIVE
              ? "VAT of "
                  + round(
                          amount
                              .multiply(rate)
                              .divide(HUNDRED.add(rate), 20, RoundingMode.HALF_EVEN))
                      .toPlainString()
                  + " included in the amount"
              : mode == VatAmountMode.TAX_EXCLUSIVE
                  ? "VAT of " + round(tax).toPlainString() + " added on top of the amount"
                  : "an approved VAT amount mode";
      notice(
          "NATIVE_FEE_VAT_BASIS_DIFFERS",
          null,
          charge.loanChargeId(),
          "Native recorded VAT of "
              + round(tax).toPlainString()
              + " as rate × charge amount, inside the charge amount of "
              + round(amount).toPlainString()
              + "; the policy fee mode "
              + mode
              + " expects "
              + expected
              + ". The recorded native VAT is reported.");
    }

    // ---- periods ------------------------------------------------------------------------------

    Period period(Installment i) {
      var all = lines.getOrDefault(i.number(), List.of());
      var fees = all.stream().filter(l -> !l.penalty()).toList();
      var penalties = all.stream().filter(ChargeLine::penalty).toList();
      boolean feesOk = sum(fees, ChargeLine::amount).compareTo(zeroIfNull(i.fees())) == 0;
      boolean penaltiesOk =
          sum(penalties, ChargeLine::amount).compareTo(zeroIfNull(i.penalties())) == 0;
      if (!feesOk)
        notice(
            "FEE_SCHEDULE_RECONCILIATION_FAILED",
            i.number(),
            null,
            "The native fee charges placed on the installment do not sum to its native fee"
                + " amount; fee VAT is unavailable.");
      if (!penaltiesOk)
        notice(
            "PENALTY_SCHEDULE_RECONCILIATION_FAILED",
            i.number(),
            null,
            "The native penalty charges placed on the installment do not sum to its native"
                + " penalty amount; penalty VAT is unavailable.");

      var interest = interest(i);
      var feeCategory =
          feesOk
              ? recorded(fees, "No fee is scheduled on this installment.", "Native fees.", false)
              : unavailable("The installment's native fees could not be reconciled.", fees);
      Category late;
      Category other;
      if (!penaltiesOk) {
        late =
            unavailable("The installment's native penalties could not be reconciled.", penalties);
        other = late;
      } else if (lateInterestCharges == null) {
        late =
            penalties.isEmpty()
                ? notApplicable("No late interest is assessed on this installment.")
                : unavailable(
                    "No penalty charge is approved as late interest in the loan's policy version.",
                    List.of());
        other =
            recorded(
                penalties,
                "No penalty is assessed on this installment.",
                "Native penalties not classified as late interest.",
                true);
      } else {
        late =
            recorded(
                penalties.stream().filter(l -> lateInterestCharges.contains(l.chargeId())).toList(),
                "No late interest is assessed on this installment.",
                "Native penalties approved as late interest by the policy version.",
                true);
        other =
            recorded(
                penalties.stream()
                    .filter(l -> !lateInterestCharges.contains(l.chargeId()))
                    .toList(),
                "No other penalty is assessed on this installment.",
                "Native penalties not approved as late interest.",
                true);
      }

      BigDecimal principal = round(zeroIfNull(i.principal()));
      BigDecimal nativeDue =
          principal
              .add(round(zeroIfNull(i.interest())))
              .add(round(zeroIfNull(i.fees())))
              .add(round(zeroIfNull(i.penalties())));
      BigDecimal recordedVat =
          feesOk && penaltiesOk
              ? sum(fees, ChargeLine::vat).add(sum(penalties, ChargeLine::vat))
              : null;
      BigDecimal projectedVat =
          switch (interest.status()) {
            case PROJECTED -> interest.vat();
            case NOT_APPLICABLE -> zero();
            default -> null;
          };
      return new Period(
          i.number(),
          i.fromDate(),
          i.dueDate(),
          i.completed(),
          i.obligationsMetOnDate(),
          principal,
          interest,
          feeCategory,
          late,
          other,
          nativeDue,
          recordedVat,
          projectedVat,
          add(recordedVat, projectedVat),
          add(nativeDue, projectedVat),
          feesOk && penaltiesOk);
    }

    /** VAT on the native interest, which already includes any recovered grace interest. */
    Category interest(Installment i) {
      BigDecimal interest = round(zeroIfNull(i.interest()));
      var policy = in.policy();
      String deferred =
          " Native interest already includes any recovered deferred grace interest, so it is"
              + " taxed once; native Fineract records no separate deferred amount.";
      if (policy == null)
        return interestUnavailable(
            interest,
            null,
            "No published credit product policy version was effective on the submission date.");
      if (!policy.currencyCode().equals(in.currencyCode()))
        return interestUnavailable(
            interest, null, "The policy currency differs from the loan currency.");
      var vat = policy.vat();
      if (vat == null || !Boolean.TRUE.equals(vat.applyToInterest()))
        return new Category(
            NOT_APPLICABLE,
            interest,
            null,
            null,
            null,
            null,
            null,
            null,
            policySource(null),
            "The policy version applies no VAT to interest.",
            List.of());
      var component =
          CreditAmortizationScheduleCalculator.interestVat(
              policy, in.interestTaxGroups().apply(i.dueDate()));
      String source = policySource(component.source());
      if (component.status() != ComponentStatus.APPLIED) {
        notice(
            "INTEREST_VAT_RATE_UNAVAILABLE",
            i.number(),
            null,
            "The policy's native tax group has no verified rate on " + i.dueDate() + ".");
        return interestUnavailable(interest, source, component.detail());
      }
      BigDecimal tax = percent(interest, component.rate());
      BigDecimal gross = zeroIfNull(i.interest());
      BigDecimal waived = proportion(tax, zeroIfNull(i.interestWaived()), gross);
      BigDecimal waivedOrWrittenOff =
          proportion(
              tax, zeroIfNull(i.interestWaived()).add(zeroIfNull(i.interestWrittenOff())), gross);
      return new Category(
          PROJECTED,
          interest,
          tax,
          component.rate(),
          null,
          waived,
          waivedOrWrittenOff.subtract(waived),
          null,
          source,
          "Projected at the rate effective on the due date." + deferred,
          List.of());
    }

    Category interestUnavailable(BigDecimal interest, String source, String detail) {
      return new Category(
          UNAVAILABLE, interest, null, null, null, null, null, null, source, detail, List.of());
    }

    String policySource(String taxSource) {
      var ref = in.policyReference();
      String version = ref == null ? null : "CREDIT_POLICY_VERSION:" + ref.version();
      if (taxSource == null) return version;
      return version == null ? taxSource : version + "/" + taxSource;
    }

    Category recorded(
        List<ChargeLine> lines, String noneDetail, String detail, boolean noneNotApplicable) {
      if (lines.isEmpty())
        return noneNotApplicable
            ? notApplicable(noneDetail)
            : new Category(
                RECORDED,
                zero(),
                zero(),
                null,
                zero(),
                zero(),
                zero(),
                zero(),
                RECORDED_SOURCE,
                noneDetail,
                List.of());
      var rates = new HashSet<BigDecimal>();
      for (var l : lines) rates.add(l.vatRate());
      return new Category(
          RECORDED,
          sum(lines, ChargeLine::netAmount),
          sum(lines, ChargeLine::vat),
          rates.size() == 1 ? rates.iterator().next() : null,
          sum(lines, ChargeLine::vatPaid),
          sum(lines, ChargeLine::vatWaived),
          sum(lines, ChargeLine::vatWrittenOff),
          sum(lines, ChargeLine::vatOutstanding),
          RECORDED_SOURCE,
          detail,
          List.copyOf(lines));
    }

    static Category notApplicable(String detail) {
      return new Category(
          NOT_APPLICABLE, null, null, null, null, null, null, null, null, detail, List.of());
    }

    static Category unavailable(String detail, List<ChargeLine> lines) {
      return new Category(
          UNAVAILABLE,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          RECORDED_SOURCE,
          detail,
          List.copyOf(lines));
    }

    // ---- totals -------------------------------------------------------------------------------

    Totals totals(List<Period> periods, Category outsideCategory) {
      return new Totals(
          sumAll(periods, Period::principal),
          total(periods, Period::ordinaryInterest),
          total(periods, Period::fees),
          total(periods, Period::lateInterest),
          total(periods, Period::otherPenalties),
          new CategoryTotal(
              outsideCategory.status(), outsideCategory.amount(), outsideCategory.vat()),
          sumAll(periods, Period::recordedVat),
          sumAll(periods, Period::projectedVat),
          sumAll(periods, Period::totalVat),
          sumAll(periods, Period::nativeTotalDue),
          sumAll(periods, Period::totalDueWithProjectedVat));
    }

    CategoryTotal total(List<Period> periods, Function<Period, Category> column) {
      var categories = periods.stream().map(column).toList();
      VatStatus status = NOT_APPLICABLE;
      for (var s : List.of(UNAVAILABLE, PROJECTED, RECORDED))
        if (categories.stream().anyMatch(c -> c.status() == s)) {
          status = s;
          break;
        }
      BigDecimal amount = null;
      BigDecimal vat = null;
      boolean amountKnown = true;
      boolean vatKnown = true;
      for (var c : categories) {
        if (c.status() == NOT_APPLICABLE && c.amount() == null) continue;
        if (c.amount() == null) amountKnown = false;
        else amount = add(amount == null ? zero() : amount, c.amount());
        if (c.status() == UNAVAILABLE) vatKnown = false;
        else if (c.vat() != null) vat = add(vat == null ? zero() : vat, c.vat());
      }
      return new CategoryTotal(status, amountKnown ? amount : null, vatKnown ? vat : null);
    }

    BigDecimal sumAll(List<Period> periods, Function<Period, BigDecimal> column) {
      BigDecimal total = zero();
      for (var p : periods) {
        var value = column.apply(p);
        if (value == null) return null;
        total = total.add(value);
      }
      return total;
    }

    // ---- arithmetic ---------------------------------------------------------------------------

    BigDecimal zero() {
      return BigDecimal.ZERO.setScale(in.digits());
    }

    BigDecimal round(BigDecimal value) {
      return value.setScale(in.digits(), in.mode());
    }

    BigDecimal percent(BigDecimal base, BigDecimal rate) {
      return round(base.multiply(rate).movePointLeft(2));
    }

    /** value × part / whole, rounded once; zero when whole is zero. */
    BigDecimal proportion(BigDecimal value, BigDecimal part, BigDecimal whole) {
      if (whole.signum() == 0) return zero();
      return value.multiply(part).divide(whole, in.digits(), in.mode());
    }

    BigDecimal sum(List<ChargeLine> lines, Function<ChargeLine, BigDecimal> column) {
      BigDecimal total = zero();
      for (var l : lines) total = total.add(column.apply(l));
      return total;
    }

    static BigDecimal add(BigDecimal a, BigDecimal b) {
      return a == null || b == null ? null : a.add(b);
    }

    static BigDecimal zeroIfNull(BigDecimal value) {
      return value == null ? BigDecimal.ZERO : value;
    }

    void notice(String code, Integer installment, Long loanChargeId, String detail) {
      notices.add(new Notice(code, installment, loanChargeId, detail));
    }
  }
}
