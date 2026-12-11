/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewValidation.invalid;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AnnualFeeFinancing;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DownPaymentInputMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.LiquidCollateralBasis;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeCharge;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.VatAmountMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Version;

/**
 * Deterministic financing arithmetic for one quotation:
 *
 * <pre>
 * base amount to finance   B = quotation − down payment − renewal settlement ± approved adjustments
 * total financed principal P = B + financed charges F
 * gross disbursement       G = P (the native loan principal)
 * net customer proceeds    N = G − F (retained) − customer-paid deductions C
 * </pre>
 *
 * Every amount is a BigDecimal at the native currency precision, rounded once per line with the
 * tenant rounding mode. Nothing is balanced with a hidden plug: an externally quoted amount that
 * does not reconcile is reported as a blocker together with its difference.
 */
public final class CreditFinancingPreviewCalculator {
  static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  static final int PERCENT_SCALE = 6;

  /** Native ChargeCalculationType values that are known at origination. */
  static final int FLAT = 1;

  static final int PERCENT_OF_AMOUNT = 2;
  static final int PERCENT_OF_DISBURSEMENT_AMOUNT = 5;

  private CreditFinancingPreviewCalculator() {}

  /**
   * @param charges current native charges, aligned with the policy fees
   * @param renewal null when no renewal was requested
   * @param collateral resolved liquid collateral accounts of the customer
   */
  public record Inputs(
      Request request,
      Version version,
      NativeLoanProduct product,
      List<NativeCharge> charges,
      RenewalEvidence renewal,
      List<CollateralEvidence> collateral,
      boolean nativeChanged,
      LocalDate businessDate,
      RoundingMode roundingMode,
      Terms terms,
      Function<LocalDate, NativeTaxGroup> taxGroups,
      Map<String, CreditBonusAssessment.Applied> bonuses) {
    public Inputs(
        Request request,
        Version version,
        NativeLoanProduct product,
        List<NativeCharge> charges,
        RenewalEvidence renewal,
        List<CollateralEvidence> collateral,
        boolean nativeChanged,
        LocalDate businessDate,
        RoundingMode roundingMode,
        Terms terms,
        Function<LocalDate, NativeTaxGroup> taxGroups) {
      this(
          request,
          version,
          product,
          charges,
          renewal,
          collateral,
          nativeChanged,
          businessDate,
          roundingMode,
          terms,
          taxGroups,
          Map.of());
    }

    public Inputs(
        Request request,
        Version version,
        NativeLoanProduct product,
        List<NativeCharge> charges,
        RenewalEvidence renewal,
        List<CollateralEvidence> collateral,
        boolean nativeChanged,
        LocalDate businessDate,
        RoundingMode roundingMode) {
      this(
          request,
          version,
          product,
          charges,
          renewal,
          collateral,
          nativeChanged,
          businessDate,
          roundingMode,
          null,
          date -> version.nativeContext().taxGroup());
    }

    Inputs withTerms(Terms selectedTerms) {
      return withTerms(selectedTerms, Map.of());
    }

    Inputs withTerms(
        Terms selectedTerms, Map<String, CreditBonusAssessment.Applied> selectedBonuses) {
      return new Inputs(
          request,
          version,
          product,
          charges,
          renewal,
          collateral,
          nativeChanged,
          businessDate,
          roundingMode,
          selectedTerms,
          taxGroups,
          selectedBonuses);
    }
  }

  public static Preview calculate(Inputs in) {
    return new Calculation(in).run();
  }

  static BigDecimal add(BigDecimal a, BigDecimal b) {
    return a == null || b == null ? null : a.add(b);
  }

  private static final class Calculation {
    final Inputs in;
    final Request r;
    final CreditProductPolicyData.Policy policy;
    final int digits;
    final RoundingMode mode;
    final List<Blocker> blockers = new ArrayList<>();
    final LocalDate disbursement;
    final List<LocalDate> repaymentDates;
    final List<FeeAssessment> assessments = new ArrayList<>();
    final List<ReconciliationLine> lines = new ArrayList<>();
    boolean complete = true;

    Calculation(Inputs in) {
      this.in = in;
      this.r = in.request();
      this.policy = in.version().policy();
      this.digits = in.product().currencyDigits();
      this.mode = in.roundingMode();
      this.disbursement =
          in.terms() == null ? in.businessDate() : in.terms().expectedDisbursementDate();
      this.repaymentDates =
          in.terms() == null
              ? List.of()
              : CreditAmortizationScheduleCalculator.slots(in.terms()).stream()
                  .filter(
                      slot ->
                          in.terms().graceMode() != GraceMode.ZERO_PAYMENT
                              || slot.period() > in.terms().principalGracePeriods())
                  .map(CreditAmortizationScheduleCalculator.Slot::due)
                  .toList();
    }

    Preview run() {
      BigDecimal q = money(r.quotationAmount(), "quotationAmount");
      var downPayment = downPayment(q);
      BigDecimal d = downPayment.amount();
      BigDecimal renewal = renewal(q);
      var adjustments = adjustments();
      BigDecimal adjustmentsNet = zero();
      for (var a : adjustments)
        adjustmentsNet =
            a.direction() == AdjustmentDirection.INCREASE
                ? adjustmentsNet.add(a.amount())
                : adjustmentsNet.subtract(a.amount());

      step("QUOTATION", "=", q, q);
      BigDecimal running = q.subtract(d);
      step("DOWN_PAYMENT", "-", d, running);
      BigDecimal b = null;
      if (renewal != null) {
        running = running.subtract(renewal);
        step("RENEWAL_SETTLEMENT", "-", renewal, running);
        for (var a : adjustments) {
          boolean up = a.direction() == AdjustmentDirection.INCREASE;
          running = up ? running.add(a.amount()) : running.subtract(a.amount());
          step("ADJUSTMENT:" + a.code(), up ? "+" : "-", a.amount(), running);
        }
        b = running;
        if (b.signum() <= 0)
          throw invalid(
              "baseAmountToFinance",
              "Down payment, renewal settlement and adjustments leave nothing to finance ("
                  + b.toPlainString()
                  + ").");
        step("BASE_AMOUNT_TO_FINANCE", "=", b, b);
      }

      var treatments = treatments();
      List<ChargeLine> charges = new ArrayList<>();
      var occurrences = new ArrayList<List<CreditFeeSchedule.Occurrence>>();
      for (int i = 0; i < policy.fees().size(); i++) {
        var fee = policy.fees().get(i);
        charges.add(null);
        occurrences.add(
            CreditFeeSchedule.occurrences(
                fee, treatments.get(i), disbursement, in.terms(), repaymentDates));
        if (in.terms() == null
            && fee.recurrence() == FeeRecurrence.ANNUAL
            && fee.annualFinancing() != AnnualFeeFinancing.EXCLUDE_FUTURE_YEARS) {
          blocker(
              "ANNUAL_FEE_FUTURE_YEARS_NOT_PREVIEWED:" + fee.code(),
              BlockerType.EXECUTION,
              "fees[" + i + "].annualFinancing",
              "Dated assessment beyond the first year requires amortization terms.",
              null);
          if (fee.annualFinancing() == AnnualFeeFinancing.FINANCE_FULL_TERM) complete = false;
        }
      }

      BigDecimal financed = zero();
      for (int i = 0; i < policy.fees().size(); i++) {
        var upfront =
            occurrences.get(i).stream().filter(o -> o.collection() == FINANCED_UPFRONT).toList();
        if (treatments.get(i) == FeeTreatment.FINANCED || !upfront.isEmpty()) {
          var line =
              charge(i, FeeTreatment.FINANCED, b, CalculationBase.BASE_AMOUNT_TO_FINANCE, upfront);
          charges.set(i, line);
          financed =
              in.terms() == null
                      && policy.fees().get(i).annualFinancing()
                          == AnnualFeeFinancing.FINANCE_FULL_TERM
                  ? null
                  : add(financed, line.amount());
        }
      }
      BigDecimal p = add(b, financed);
      if (p != null) {
        running = b;
        for (var line : charges)
          if (line != null) {
            running = running.add(line.amount());
            step("FINANCED_CHARGE:" + line.code(), "+", line.amount(), running);
          }
        step("TOTAL_FINANCED_PRINCIPAL", "=", p, p);
        step("GROSS_DISBURSEMENT", "=", p, p);
      }
      BigDecimal deducted = zero(), separate = zero();
      for (int i = 0; i < policy.fees().size(); i++) {
        var deferred =
            occurrences.get(i).stream().filter(o -> o.collection() != FINANCED_UPFRONT).toList();
        if (charges.get(i) == null) {
          var initial = deferred.stream().filter(o -> o.year() == 1).toList();
          var line =
              charge(i, treatments.get(i), p, CalculationBase.TOTAL_FINANCED_PRINCIPAL, initial);
          charges.set(i, line);
          if (line.treatment() == FeeTreatment.DEDUCTED_FROM_DISBURSEMENT)
            deducted = add(deducted, line.amount());
          else separate = add(separate, line.amount());
          deferred = deferred.stream().filter(o -> o.year() > 1).toList();
        }
        // Future non-capitalized charges are assessed on the original native principal.
        for (var occurrence : deferred) assess(i, occurrence, p);
      }
      assessments.sort(
          java.util.Comparator.comparing(FeeAssessment::coverageFrom)
              .thenComparing(FeeAssessment::code));
      BigDecimal net = null;
      if (p != null && financed != null && deducted != null) {
        running = p;
        for (var line : charges)
          if (line.treatment() == FeeTreatment.FINANCED) {
            running = running.subtract(line.amount());
            step("RETAINED_FINANCED_CHARGE:" + line.code(), "-", line.amount(), running);
          }
        for (var line : charges)
          if (line.treatment() == FeeTreatment.DEDUCTED_FROM_DISBURSEMENT) {
            running = running.subtract(line.amount());
            step("DEDUCTED_CHARGE:" + line.code(), "-", line.amount(), running);
          }
        net = running;
        if (net.signum() < 0)
          throw invalid(
              "fees",
              "Customer-paid deductions exceed the amount to finance by "
                  + net.negate().toPlainString()
                  + ".");
        step("NET_CUSTOMER_PROCEEDS", "=", net, net);
      }
      if (p == null || net == null) complete = false;

      nativeLimits(p);
      var collateral = liquidCollateral(b, p);
      reference(p);
      policyBlockers();

      var amounts =
          new Amounts(
              q,
              d,
              d.multiply(HUNDRED).divide(q, PERCENT_SCALE, mode),
              renewal,
              adjustmentsNet,
              b,
              financed,
              p,
              p,
              deducted,
              net,
              separate,
              collateral[0],
              collateral[1],
              collateral[2]);
      var version = in.version();
      var preview =
          new Preview(
              in.product().loanProductId(),
              r.clientId(),
              in.product().currencyCode(),
              digits,
              mode.name(),
              in.businessDate(),
              new PolicyReference(
                  version.loanProductId(),
                  version.version(),
                  version.policyHash(),
                  version.effectiveFrom(),
                  version.productCode()),
              downPayment.source(),
              amounts,
              in.renewal(),
              List.copyOf(in.collateral()),
              List.copyOf(adjustments),
              List.copyOf(charges),
              List.copyOf(assessments),
              List.copyOf(lines),
              complete,
              complete && blockers.isEmpty(),
              List.copyOf(blockers),
              null);
      // Equal inputs and native state always produce the same hash; the hash excludes itself.
      String hash = CreditProductJson.sha256(CreditProductJson.JSON.toJson(preview));
      return new Preview(
          preview.loanProductId(),
          preview.clientId(),
          preview.currencyCode(),
          preview.currencyDigits(),
          preview.roundingMode(),
          preview.businessDate(),
          preview.policy(),
          preview.downPaymentSource(),
          preview.amounts(),
          preview.renewal(),
          preview.collateral(),
          preview.adjustments(),
          preview.charges(),
          preview.feeAssessments(),
          preview.reconciliation(),
          preview.complete(),
          preview.readyForOrigination(),
          preview.blockers(),
          hash);
    }

    record DownPayment(BigDecimal amount, DownPaymentSource source) {}

    DownPayment downPayment(BigDecimal q) {
      var dp = policy.downPayment();
      BigDecimal percentage = r.downPaymentPercentage(), amount = r.downPaymentAmount();
      if (percentage != null && !dp.inputModes().contains(DownPaymentInputMode.PERCENTAGE))
        throw invalid("downPaymentPercentage", "The policy does not accept a percentage.");
      if (amount != null && !dp.inputModes().contains(DownPaymentInputMode.AMOUNT))
        throw invalid("downPaymentAmount", "The policy does not accept an amount.");
      if (amount != null) amount = money(amount, "downPaymentAmount");
      DownPaymentSource source;
      if (percentage == null && amount == null) {
        if (dp.defaultPercentage() != null) {
          percentage = dp.defaultPercentage();
          source = DownPaymentSource.POLICY_DEFAULT;
        } else if (!dp.required()) {
          amount = zero();
          source = DownPaymentSource.NOT_REQUIRED;
        } else
          throw invalid(
              "downPaymentPercentage", "The policy requires a down payment percentage or amount.");
      } else
        source =
            percentage != null && amount != null
                ? DownPaymentSource.PERCENTAGE_AND_AMOUNT
                : percentage != null ? DownPaymentSource.PERCENTAGE : DownPaymentSource.AMOUNT;
      BigDecimal fromPercentage = percentage == null ? null : percent(q, percentage);
      if (fromPercentage != null && amount != null && fromPercentage.compareTo(amount) != 0)
        throw invalid(
            "downPaymentAmount",
            "The amount is inconsistent with the percentage: "
                + percentage.toPlainString()
                + "% of the quotation is "
                + fromPercentage.toPlainString()
                + ".");
      BigDecimal d = amount != null ? amount : fromPercentage;
      BigDecimal minimum = percent(q, dp.minimumPercentage());
      BigDecimal maximum = percent(q, dp.maximumPercentage());
      if (dp.minimumAmount() != null && dp.minimumAmount().compareTo(minimum) > 0)
        minimum = scaled(dp.minimumAmount());
      if (dp.maximumAmount() != null && dp.maximumAmount().compareTo(maximum) < 0)
        maximum = scaled(dp.maximumAmount());
      if (d.compareTo(minimum) < 0 || d.compareTo(maximum) > 0)
        throw invalid(
            amount != null ? "downPaymentAmount" : "downPaymentPercentage",
            "The policy allows a down payment from "
                + minimum.toPlainString()
                + " to "
                + maximum.toPlainString()
                + " for this quotation.");
      return new DownPayment(d, source);
    }

    BigDecimal renewal(BigDecimal q) {
      var evidence = in.renewal();
      if (evidence == null) return zero();
      BigDecimal settlement = evidence.settlementAmount();
      if (settlement == null || settlement.stripTrailingZeros().scale() > digits) {
        blocker(
            "RENEWAL_SETTLEMENT_UNAVAILABLE",
            BlockerType.EVIDENCE,
            "renewalLoanId",
            "Native Fineract did not provide a payoff amount for loan "
                + evidence.loanId()
                + " on "
                + evidence.asOf()
                + "; the amount to finance cannot be calculated.",
            null);
        return null;
      }
      settlement = scaled(settlement);
      if (r.expectedRenewalSettlement() != null
          && r.expectedRenewalSettlement().compareTo(settlement) != 0)
        throw invalid(
            "expectedRenewalSettlement",
            "The native payoff on "
                + evidence.asOf()
                + " is "
                + settlement.toPlainString()
                + "; only that amount can be renewed.");
      var share = policy.renewal().maximumShareOfQuotationPercentage();
      if (share != null && settlement.multiply(HUNDRED).compareTo(q.multiply(share)) > 0)
        throw invalid(
            "renewalLoanId",
            "The renewal settlement "
                + settlement.toPlainString()
                + " exceeds "
                + share.stripTrailingZeros().toPlainString()
                + "% of the quotation.");
      return settlement;
    }

    List<AdjustmentLine> adjustments() {
      List<AdjustmentLine> result = new ArrayList<>();
      if (r.adjustments() == null) return result;
      for (int i = 0; i < r.adjustments().size(); i++) {
        var a = r.adjustments().get(i);
        var amount = money(a.amount(), "adjustments[" + i + "].amount");
        result.add(
            new AdjustmentLine(a.code(), a.direction(), amount, a.approvalReference(), false));
        blocker(
            "ADJUSTMENT_APPROVAL_UNVERIFIED:" + a.code(),
            BlockerType.EVIDENCE,
            "adjustments[" + i + "].approvalReference",
            "No authoritative approval record exists for financing adjustments; the reference was"
                + " not verified.",
            amount);
      }
      return result;
    }

    List<FeeTreatment> treatments() {
      Map<String, FeeTreatment> selected = new HashMap<>();
      var fees = policy.fees();
      if (r.fees() != null)
        for (int i = 0; i < r.fees().size(); i++) {
          var s = r.fees().get(i);
          var fee = fees.stream().filter(f -> f.code().equals(s.code())).findFirst().orElse(null);
          if (fee == null)
            throw invalid("fees[" + i + "].code", "The policy has no fee " + s.code() + ".");
          if (!fee.allowedTreatments().contains(s.treatment()))
            throw invalid(
                "fees[" + i + "].treatment",
                "The policy allows " + fee.allowedTreatments() + " for " + s.code() + ".");
          selected.put(s.code(), s.treatment());
        }
      List<FeeTreatment> result = new ArrayList<>();
      for (int i = 0; i < fees.size(); i++) {
        var fee = fees.get(i);
        var treatment = selected.getOrDefault(fee.code(), fee.defaultTreatment());
        boolean financed = treatment == FeeTreatment.FINANCED;
        var annual = fee.annualFinancing();
        if ((annual == AnnualFeeFinancing.FINANCE_FULL_TERM
                    || annual == AnnualFeeFinancing.FINANCE_FIRST_YEAR_ONLY)
                && !financed
            || annual == AnnualFeeFinancing.CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT && financed)
          throw invalid(
              "fees",
              "The annual financing rule "
                  + annual
                  + " fixes the first-year treatment of "
                  + fee.code()
                  + ".");
        result.add(treatment);
      }
      return result;
    }

    ChargeLine charge(
        int i,
        FeeTreatment treatment,
        BigDecimal base,
        CalculationBase label,
        List<CreditFeeSchedule.Occurrence> occurrences) {
      FeePolicy fee = policy.fees().get(i);
      NativeCharge charge = in.charges().get(i);
      boolean percentage = isPercentage(charge);
      BigDecimal amount = zero();
      for (var occurrence : occurrences) amount = add(amount, assess(i, occurrence, base).total());
      return new ChargeLine(
          fee.code(),
          charge.chargeId(),
          charge.name(),
          fee.category(),
          fee.recurrence(),
          treatment,
          charge.calculation(),
          percentage ? charge.amount() : null,
          percentage ? label : CalculationBase.NOT_APPLICABLE,
          percentage ? base : null,
          amount,
          Boolean.TRUE.equals(fee.vatApplicable()));
    }

    private FeeAssessment assess(int i, CreditFeeSchedule.Occurrence occurrence, BigDecimal base) {
      FeePolicy fee = policy.fees().get(i);
      NativeCharge charge = in.charges().get(i);
      boolean percentage = isPercentage(charge);
      boolean excluded = occurrence.collection() == EXCLUDED;
      BigDecimal net = excluded ? zero() : nativeAmount(i, charge, base);
      var bonus = excluded ? null : in.bonuses().get(fee.code());
      BigDecimal original = net;
      if (bonus != null && net != null) net = net.subtract(percent(net, bonus.percentage()));
      BigDecimal originalNet = original;
      BigDecimal originalVat = original == null ? null : zero();
      BigDecimal tax = net == null ? null : zero();
      BigDecimal rate = null;
      Long groupId = policy.vat() == null ? null : policy.vat().taxGroupId();
      boolean taxable = !excluded && Boolean.TRUE.equals(fee.vatApplicable());
      if (taxable) {
        var group = in.taxGroups().apply(occurrence.collectionDate());
        if (fee.vatAmountMode() == null) {
          feeBlocker(
              i,
              "FEE_VAT_AMOUNT_MODE_UNAVAILABLE",
              "The published fee must specify whether the native amount includes VAT.");
          net = null;
          tax = null;
          originalNet = null;
          originalVat = null;
        } else if (group == null
            || group.activeComponents() == 0
            || group.activePercentage() == null
            || group.activePercentage().signum() < 0
            || !Objects.equals(charge.taxGroupId(), groupId)
            || !Objects.equals(groupId, group.taxGroupId())) {
          feeBlocker(
              i,
              "FEE_VAT_RATE_UNAVAILABLE",
              "The fee's approved native tax group has no verified rate on "
                  + occurrence.collectionDate()
                  + ".");
          net = null;
          tax = null;
          originalNet = null;
          originalVat = null;
        } else {
          rate = group.activePercentage();
          if (net != null && fee.vatAmountMode() == VatAmountMode.TAX_INCLUSIVE) {
            tax = net.multiply(rate).divide(HUNDRED.add(rate), digits, mode);
            net = net.subtract(tax);
            originalVat = original.multiply(rate).divide(HUNDRED.add(rate), digits, mode);
            originalNet = original.subtract(originalVat);
          } else if (net != null) {
            tax = percent(net, rate);
            originalVat = percent(original, rate);
          }
        }
      }
      if (net == null) complete = false;
      var result =
          new FeeAssessment(
              fee.code(),
              fee.chargeId(),
              fee.category(),
              fee.recurrence(),
              occurrence.year(),
              occurrence.coverageFrom(),
              occurrence.collectionDate(),
              occurrence.collection(),
              percentage && !excluded ? base : null,
              taxable ? groupId : null,
              rate,
              taxable ? fee.vatAmountMode() : null,
              net,
              tax,
              add(net, tax),
              bonus,
              bonus == null ? null : originalNet,
              bonus == null ? null : originalVat,
              bonus == null ? null : add(originalNet, originalVat));
      assessments.add(result);
      return result;
    }

    private BigDecimal nativeAmount(int i, NativeCharge charge, BigDecimal base) {
      if (!charge.active()
          || !in.product().currencyCode().equals(charge.currencyCode())
          || charge.amount() == null
          || charge.amount().signum() < 0) {
        feeBlocker(
            i,
            "FEE_NATIVE_AMOUNT_UNAVAILABLE",
            "The fee requires an active native charge with a valid amount in the product currency.");
        return null;
      }
      if (charge.calculation() == FLAT) return scaled(charge.amount());
      if ((charge.minimumCap() != null && charge.minimumCap().signum() < 0)
          || (charge.maximumCap() != null
              && (charge.maximumCap().signum() < 0
                  || (charge.minimumCap() != null
                      && charge.maximumCap().compareTo(charge.minimumCap()) < 0)))) {
        feeBlocker(
            i,
            "FEE_NATIVE_CAPS_INVALID",
            "The native minimum and maximum caps must be ordered and non-negative.");
        return null;
      }
      if (!isPercentage(charge)) {
        feeBlocker(
            i,
            "CHARGE_REQUIRES_SCHEDULE",
            "Native calculation type " + charge.calculation() + " is not priced by the quotation.");
        return null;
      }
      if (base == null) return null;
      var amount = base.multiply(charge.amount()).movePointLeft(2);
      if (charge.minimumCap() != null) amount = amount.max(charge.minimumCap());
      if (charge.maximumCap() != null) amount = amount.min(charge.maximumCap());
      return scaled(amount);
    }

    private static boolean isPercentage(NativeCharge charge) {
      return charge.calculation() == PERCENT_OF_AMOUNT
          || charge.calculation() == PERCENT_OF_DISBURSEMENT_AMOUNT;
    }

    private void feeBlocker(int i, String code, String detail) {
      String id = code + ":" + policy.fees().get(i).code();
      if (blockers.stream().noneMatch(b -> b.code().equals(id)))
        blocker(
            id,
            code.equals("CHARGE_REQUIRES_SCHEDULE") ? BlockerType.EXECUTION : BlockerType.EVIDENCE,
            "fees[" + i + "]",
            detail,
            null);
    }

    void nativeLimits(BigDecimal p) {
      var n = in.product();
      if (in.nativeChanged())
        blocker(
            "NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION",
            BlockerType.NATIVE,
            "policyVersion",
            "Native product, charge, tax or reference configuration differs from the published"
                + " snapshot; current native values were used.",
            null);
      if (n.closeDate() != null && n.closeDate().isBefore(in.businessDate()))
        blocker(
            "NATIVE_PRODUCT_CLOSED",
            BlockerType.NATIVE,
            "loanProductId",
            "Closed on " + n.closeDate() + ".",
            null);
      if (n.currencyMultiple() != null && n.currencyMultiple() > 1)
        blocker(
            "NATIVE_CURRENCY_MULTIPLE_NOT_APPLIED",
            BlockerType.NATIVE,
            "currencyCode",
            "Amounts are rounded to "
                + digits
                + " decimals, not to multiples of "
                + n.currencyMultiple()
                + ".",
            null);
      if (p == null) return;
      if (n.minimumPrincipal() != null && p.compareTo(n.minimumPrincipal()) < 0
          || n.maximumPrincipal() != null && p.compareTo(n.maximumPrincipal()) > 0)
        blocker(
            "PRINCIPAL_OUTSIDE_NATIVE_BOUNDS",
            BlockerType.NATIVE,
            "quotationAmount",
            "The native product accepts principal from "
                + plain(n.minimumPrincipal())
                + " to "
                + plain(n.maximumPrincipal())
                + ".",
            p);
    }

    /** Returns required, verified and shortfall; never reserves or holds anything. */
    BigDecimal[] liquidCollateral(BigDecimal b, BigDecimal p) {
      var c = policy.collateral();
      var accounts = in.collateral();
      BigDecimal verified = zero();
      for (var account : accounts) {
        if (account.availableBalance() == null) {
          blocker(
              "COLLATERAL_BALANCE_UNAVAILABLE:" + account.savingsAccountId(),
              BlockerType.EVIDENCE,
              "collateralSavingsAccountIds",
              "Native Fineract did not provide an available balance.",
              null);
          verified = null;
        } else if (verified != null)
          verified =
              verified.add(
                  account.availableBalance().max(zero()).setScale(digits, RoundingMode.DOWN));
      }
      if (c == null || c.liquidCollateralPercentage().signum() == 0)
        return new BigDecimal[] {zero(), verified, zero()};
      BigDecimal basis =
          c.liquidCollateralBasis() == LiquidCollateralBasis.BASE_AMOUNT_TO_FINANCE ? b : p;
      BigDecimal required = basis == null ? null : percent(basis, c.liquidCollateralPercentage());
      if (accounts.isEmpty())
        blocker(
            "LIQUID_COLLATERAL_EVIDENCE_MISSING",
            BlockerType.EVIDENCE,
            "collateralSavingsAccountIds",
            "The policy requires liquid collateral; no native savings account was referenced.",
            required);
      BigDecimal shortfall =
          required == null || verified == null ? null : required.subtract(verified).max(zero());
      if (shortfall != null && shortfall.signum() > 0 && !accounts.isEmpty())
        blocker(
            "LIQUID_COLLATERAL_SHORTFALL",
            BlockerType.EVIDENCE,
            "collateralSavingsAccountIds",
            "Verified available balances do not cover the required liquid collateral.",
            shortfall);
      return new BigDecimal[] {required, verified, shortfall};
    }

    void reference(BigDecimal g) {
      if (r.referenceAmountToDisburse() == null || g == null) return;
      var reference = money(r.referenceAmountToDisburse(), "referenceAmountToDisburse");
      var difference = reference.subtract(g);
      if (difference.signum() != 0)
        blocker(
            "REFERENCE_AMOUNT_UNRECONCILED",
            BlockerType.RECONCILIATION,
            "referenceAmountToDisburse",
            "The reference amount "
                + reference.toPlainString()
                + " differs from the gross disbursement "
                + g.toPlainString()
                + "; no fee or adjustment was invented to close the difference.",
            difference);
    }

    /** Execution gaps recorded when the version was published still apply to every preview. */
    void policyBlockers() {
      for (var b : in.version().readinessAtPublication().blockers())
        if (b.type() == CreditProductPolicyData.BlockerType.EXECUTION)
          blocker(b.code(), BlockerType.EXECUTION, b.field(), b.detail(), null);
    }

    void blocker(String code, BlockerType type, String field, String detail, BigDecimal amount) {
      blockers.add(new Blocker(code, type, field, detail, amount));
    }

    void step(String step, String operation, BigDecimal amount, BigDecimal result) {
      lines.add(new ReconciliationLine(step, operation, amount, result));
    }

    BigDecimal money(BigDecimal value, String field) {
      if (value.stripTrailingZeros().scale() > digits)
        throw invalid(
            field,
            "At most " + digits + " decimals are allowed in " + in.product().currencyCode() + ".");
      return value.setScale(digits, RoundingMode.UNNECESSARY);
    }

    BigDecimal percent(BigDecimal base, BigDecimal percentage) {
      return base.multiply(percentage).divide(HUNDRED).setScale(digits, mode);
    }

    BigDecimal scaled(BigDecimal value) {
      return value.setScale(digits, mode);
    }

    BigDecimal zero() {
      return BigDecimal.ZERO.setScale(digits);
    }

    static String plain(BigDecimal value) {
      return value == null ? "unbounded" : value.stripTrailingZeros().toPlainString();
    }
  }
}
