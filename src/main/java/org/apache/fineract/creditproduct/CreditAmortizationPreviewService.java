/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.CapabilityStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ExecutionCapability;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparison;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Schedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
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

  /**
   * The preview embeds the financing breakdown, so it also requires the financing preview
   * permission. Native services run in their own read-only calculations; no surrounding transaction
   * is held.
   */
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CALCULATE_CREDIT_AMORTIZATION_PREVIEW')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Preview preview(String json) {
    var actor = authorize();
    var request = validation.parse(json);
    var today = ThreadLocalContextUtil.getBusinessDate();
    var evaluation =
        CreditAmortizationPreviewValidation.nested(
            CreditAmortizationPreviewValidation.FINANCING,
            () -> financing.evaluate(request.financing(), actor, today));
    var quote = evaluation.preview();
    if (request.financingPreviewHash() != null
        && !request.financingPreviewHash().equals(quote.previewHash()))
      throw new FinancingChanged(quote.previewHash());

    var policy = evaluation.version().policy();
    var terms = CreditAmortizationTerms.resolve(request, policy, today);
    var vat =
        CreditAmortizationScheduleCalculator.interestVat(policy, evaluation.context().taxGroup());
    var charges = CreditAmortizationScheduleCalculator.otherCharges(policy);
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
                  MoneyHelper.getRoundingMode(),
                  vat,
                  charges));
    if (vat.status() == ComponentStatus.UNAVAILABLE)
      blocker(
          blockers,
          incomplete,
          "INTEREST_VAT_RATE_UNAVAILABLE",
          BlockerType.EVIDENCE,
          "policy.vat.taxGroupId",
          vat.detail() + " VAT and every payment total are omitted.");
    if (charges.status() == ComponentStatus.UNAVAILABLE)
      blocker(
          blockers,
          incomplete,
          "ANNUAL_FEES_NOT_SCHEDULED",
          BlockerType.EXECUTION,
          "policy.fees",
          charges.detail() + " Payment totals are omitted (" + charges.source() + ").");
    boolean complete = incomplete.isEmpty();

    var comparison =
        compare(terms, schedule, complete, product, request.financing().clientId(), today);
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
        preview.schedule(),
        preview.nativeComparison(),
        preview.capabilities(),
        preview.complete(),
        preview.blockers(),
        hash);
  }

  /** Native is asked only when the quotation is complete and natively expressible. */
  private NativeComparison compare(
      Terms terms,
      Schedule schedule,
      boolean complete,
      NativeLoanProduct product,
      long clientId,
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
    var nativeTerms = CreditAmortizationNativeComparison.terms(schedule, product, clientId, today);
    return CreditAmortizationNativeComparison.compare(
        schedule, nativeTerms, nativeSchedule.calculate(nativeTerms));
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
