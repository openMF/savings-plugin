/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.CapabilityStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Component;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ExecutionCapability;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparison;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Backend-authoritative, read-only amortization preview for one quotation and one selected
 * amortization type. It reuses the financing preview for the principal and writes nothing: no loan,
 * schedule, transaction, charge, journal entry or audit row.
 */
@Service
@RequiredArgsConstructor
public class CreditAmortizationPreviewService {
  public static final String CALCULATE = "CALCULATE_CREDIT_AMORTIZATION_PREVIEW";

  private final PlatformSecurityContext security;
  private final CreditFinancingPreviewService financing;
  private final CreditAmortizationPreviewValidation validation;
  private final CreditAmortizationNativeSchedule nativeSchedule;
  private final CreditBonusAssessment bonusAssessment;

  /**
   * The preview embeds the financing breakdown, so it also requires the financing preview
   * permission. Native services run in their own read-only calculations; no surrounding transaction
   * is held.
   */
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CALCULATE_CREDIT_AMORTIZATION_PREVIEW')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Preview preview(String json) {
    var actor = authorize();
    return evaluate(json, actor);
  }

  Preview evaluate(String json, AppUser actor) {
    var request = validation.parse(json);
    var today = ThreadLocalContextUtil.getBusinessDate();
    var evaluation =
        CreditAmortizationPreviewValidation.nested(
            CreditAmortizationPreviewValidation.FINANCING,
            () -> financing.evaluate(request.financing(), actor, today));
    var policy = evaluation.version().policy();
    var terms = CreditAmortizationTerms.resolve(request, policy, today);
    var bonuses = bonusAssessment.resolve(request.bonuses(), evaluation, terms, actor);
    var quote = policy.fees().isEmpty() ? evaluation.preview() : evaluation.price(terms, bonuses);
    if (request.financingPreviewHash() != null
        && !request.financingPreviewHash().equals(evaluation.preview().previewHash())
        && !request.financingPreviewHash().equals(quote.previewHash()))
      throw new FinancingChanged(quote.previewHash());

    var vat = interestVat(evaluation, terms);
    var periodFees =
        quote.feeAssessments().stream()
            .filter(f -> f.collection() == FeeCollection.REPAYMENT_INSTALLMENT)
            .toList();
    var chargesByDate = new LinkedHashMap<LocalDate, BigDecimal>();
    for (var assessment : periodFees)
      if (assessment.total() != null)
        chargesByDate.merge(assessment.collectionDate(), assessment.total(), BigDecimal::add);
    var charges =
        new Component(
            periodFees.isEmpty()
                ? ComponentStatus.NOT_APPLICABLE
                : periodFees.stream().anyMatch(f -> f.total() == null)
                    ? ComponentStatus.UNAVAILABLE
                    : ComponentStatus.APPLIED,
            null,
            "EFFECTIVE_FEE_POLICY",
            "Annual assessments allocated to repayment due dates.");
    var product = evaluation.product();
    var principal = quote.amounts().totalFinancedPrincipal();

    List<Blocker> blockers = new ArrayList<>();
    Set<String> incomplete = new LinkedHashSet<>();
    if (!quote.complete()) incomplete.add("FINANCING_PREVIEW_INCOMPLETE");
    Schedule schedule = null;
    if (principal == null) {
      blocker(
          blockers,
          incomplete,
          "FINANCED_PRINCIPAL_UNAVAILABLE",
          BlockerType.EVIDENCE,
          "financing",
          "The financing preview could not determine the principal; no schedule was calculated.");
    } else
      schedule =
          CreditAmortizationScheduleCalculator.calculate(
              new CreditAmortizationScheduleCalculator.Inputs(
                  terms,
                  principal,
                  product.currencyDigits(),
                  evaluation.inputs().roundingMode(),
                  vat.component(),
                  charges,
                  vat.rates(),
                  chargesByDate));
    if (vat.component().status() == ComponentStatus.UNAVAILABLE)
      blocker(
          blockers,
          incomplete,
          vat.blocker(),
          BlockerType.EVIDENCE,
          "policy.vat.taxGroupId",
          vat.component().detail() + " VAT and every payment total are omitted.");
    if (charges.status() == ComponentStatus.UNAVAILABLE)
      blocker(
          blockers,
          incomplete,
          "INSTALLMENT_FEES_UNAVAILABLE",
          BlockerType.EVIDENCE,
          "policy.fees",
          "At least one annual installment fee could not be assessed. Payment totals are omitted.");
    boolean complete = incomplete.isEmpty();

    var comparison = compare(terms, schedule, complete, product, quote, today);
    switch (comparison.status()) {
      case NOT_EQUIVALENT ->
          blockers.add(
              new Blocker(
                  "NATIVE_SCHEDULE_NOT_EQUIVALENT",
                  BlockerType.EXECUTION,
                  "amortizationType",
                  "Native Fineract cannot reproduce this schedule: "
                      + String.join(", ", comparison.reasons())
                      + ".",
                  null));
      case MISMATCHED ->
          blockers.add(
              new Blocker(
                  "NATIVE_SCHEDULE_MISMATCH",
                  BlockerType.EXECUTION,
                  "amortizationType",
                  comparison.differenceCount()
                      + " values differ from the native schedule calculation.",
                  null));
      case UNAVAILABLE ->
          blockers.add(
              new Blocker(
                  "NATIVE_SCHEDULE_UNAVAILABLE",
                  BlockerType.NATIVE,
                  "loanProductId",
                  String.join(", ", comparison.reasons()),
                  null));
      default -> {}
    }
    if (schedule != null)
      blockers.add(
          new Blocker(
              "SIMULATOR_PARITY_NOT_APPROVED",
              BlockerType.RECONCILIATION,
              "amortizationType",
              "No approved simulator fixture covers this configuration; "
                  + (terms.amortizationType() == AmortizationType.PF
                      ? "the specification's PF examples rest on inconsistent principal and"
                          + " grace-interest inputs."
                      : "the specification's PD reference amounts use a 950,000.00 or 951,170.00"
                          + " principal and VAT rounded on the combined interest."),
              null));

    var capabilities = capabilities(complete, incomplete, comparison, quote.blockers(), blockers);
    var preview =
        new Preview(
            product.loanProductId(),
            quote.clientId(),
            quote.currencyCode(),
            quote.currencyDigits(),
            quote.roundingMode(),
            today,
            quote.policy(),
            quote,
            terms,
            schedule,
            comparison,
            capabilities,
            complete,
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
        preview.financing(),
        preview.terms(),
        preview.schedule(),
        preview.nativeComparison(),
        preview.capabilities(),
        preview.complete(),
        preview.blockers(),
        hash);
  }

  private record InterestVat(
      Component component, Map<LocalDate, BigDecimal> rates, String blocker) {}

  private static InterestVat interestVat(
      CreditFinancingPreviewService.Evaluation evaluation, Terms terms) {
    var policy = evaluation.version().policy();
    var groups = evaluation.inputs().taxGroups();
    var initial =
        CreditAmortizationScheduleCalculator.interestVat(
            policy,
            policy.vat() != null && Boolean.TRUE.equals(policy.vat().applyToInterest())
                ? groups.apply(terms.expectedDisbursementDate())
                : null);
    var rates = new LinkedHashMap<LocalDate, BigDecimal>();
    if (initial.status() != ComponentStatus.APPLIED)
      return new InterestVat(initial, Map.of(), "INTEREST_VAT_RATE_UNAVAILABLE");
    if (terms.deferredInterestTreatment() == DeferredInterestTreatment.CAPITALIZE
        && terms.principalGracePeriods() > 0
        && terms.annualInterestRate().signum() > 0)
      return unavailableVat(
          initial,
          "CAPITALIZED_INTEREST_VAT_UNVERIFIED",
          "An approved VAT collection basis for capitalized grace interest is required.");
    for (var slot : CreditAmortizationScheduleCalculator.slots(terms)) {
      var effective =
          CreditAmortizationScheduleCalculator.interestVat(policy, groups.apply(slot.due()));
      if (effective.status() != ComponentStatus.APPLIED)
        return unavailableVat(
            effective,
            "INTEREST_VAT_RATE_UNAVAILABLE",
            "The native tax group has no verified rate on " + slot.due() + ".");
      rates.put(slot.due(), effective.rate());
    }
    boolean varies = rates.values().stream().anyMatch(rate -> rate.compareTo(initial.rate()) != 0);
    if (varies && terms.amortizationType() == AmortizationType.PF)
      return unavailableVat(
          initial,
          "PF_VARIABLE_INTEREST_VAT_UNVERIFIED",
          "The approved PF annuity has a single interest VAT rate.");
    var component =
        varies
            ? new Component(
                ComponentStatus.APPLIED,
                null,
                initial.source(),
                "Interest VAT is assessed using the effective rate on each due date.")
            : initial;
    return new InterestVat(component, Map.copyOf(rates), null);
  }

  private static InterestVat unavailableVat(Component component, String code, String detail) {
    return new InterestVat(
        new Component(ComponentStatus.UNAVAILABLE, null, component.source(), detail),
        Map.of(),
        code);
  }

  /** Native is asked only when the quotation is complete and natively expressible. */
  private NativeComparison compare(
      Terms terms,
      Schedule schedule,
      boolean complete,
      NativeLoanProduct product,
      CreditFinancingPreviewData.Preview quote,
      LocalDate today) {
    int method = terms.amortizationType().nativeAmortizationMethod();
    if (schedule == null || !complete)
      return new NativeComparison(
          NativeComparisonStatus.NOT_COMPARED,
          method,
          List.of("SCHEDULE_INCOMPLETE"),
          0,
          0,
          List.of());
    var reasons = CreditAmortizationNativeComparison.nonEquivalence(schedule);
    if (!reasons.isEmpty())
      return new NativeComparison(
          NativeComparisonStatus.NOT_EQUIVALENT, method, reasons, 0, 0, List.of());
    var nativeTerms =
        CreditAmortizationNativeComparison.terms(schedule, product, quote.clientId(), today);
    return CreditAmortizationNativeComparison.compareFinancialColumns(
        schedule, nativeTerms, nativeSchedule.calculate(nativeTerms), quote, product);
  }

  /** Financial execution is never supported by a preview: it does not authorize origination. */
  static List<CapabilityStatus> capabilities(
      boolean complete,
      Set<String> incomplete,
      NativeComparison comparison,
      List<Blocker> financingBlockers,
      List<Blocker> scheduleBlockers) {
    boolean verified = comparison.status() == NativeComparisonStatus.MATCHED;
    List<String> nativeReasons = new ArrayList<>();
    if (!verified) {
      nativeReasons.add("NATIVE_" + comparison.status().name());
      nativeReasons.addAll(comparison.reasons());
    }
    Set<String> execution = new LinkedHashSet<>();
    execution.add("QUOTATION_PREVIEW_DOES_NOT_AUTHORIZE_ORIGINATION");
    for (var b : financingBlockers) if (b.type() == BlockerType.EXECUTION) execution.add(b.code());
    for (var b : scheduleBlockers) if (b.type() == BlockerType.EXECUTION) execution.add(b.code());
    return List.of(
        new CapabilityStatus(
            ExecutionCapability.QUOTATION_SUPPORTED, complete, List.copyOf(incomplete)),
        new CapabilityStatus(
            ExecutionCapability.NATIVE_SCHEDULE_VERIFIED, verified, List.copyOf(nativeReasons)),
        new CapabilityStatus(
            ExecutionCapability.FINANCIAL_EXECUTION_SUPPORTED, false, List.copyOf(execution)));
  }

  private static void blocker(
      List<Blocker> blockers,
      Set<String> incomplete,
      String code,
      BlockerType type,
      String field,
      String detail) {
    blockers.add(new Blocker(code, type, field, detail, null));
    incomplete.add(code);
  }

  AppUser authorize() {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(CALCULATE);
    actor.validateHasPermissionTo(CreditFinancingPreviewService.CALCULATE);
    if (ThreadLocalContextUtil.getTenant() == null)
      throw new AccessDeniedException("Authenticated tenant required.");
    return actor;
  }

  /** The financing result differs from the one the client displayed. */
  public static class FinancingChanged extends RuntimeException {
    final String currentHash;

    public FinancingChanged(String currentHash) {
      super("The financing preview changed.");
      this.currentHash = currentHash;
    }
  }
}
