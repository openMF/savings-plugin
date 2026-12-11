/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ExecutionCapability.*;
import static org.apache.fineract.creditproduct.CreditAmortizationPreviewValidation.invalid;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType.*;
import static org.apache.fineract.creditproduct.CreditOriginationReadinessData.*;
import static org.apache.fineract.creditproduct.CreditProductJson.JSON;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.CapabilityStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Composes existing read-only previews with the origination-specific evidence and gates. */
@Service
@RequiredArgsConstructor
public class CreditOriginationReadinessService {
  static final String ASSESS = "ASSESS_CREDIT_ORIGINATION_READINESS";
  private final PlatformSecurityContext security;
  private final CreditCostPreviewService costs;
  private final CreditProductPolicyVersions versions;
  private final CreditProductNativeAccess nativeAccess;
  private final CreditFinancingPreviewAccess financingAccess;
  private final CreditOriginationEvidence evidence;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','ASSESS_CREDIT_ORIGINATION_READINESS')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Assessment assess(String json) {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(ASSESS);
    actor.validateHasPermissionTo(CreditFinancialAnalysisService.CALCULATE);
    actor.validateHasReadPermission("CLIENT");
    var tenant = ThreadLocalContextUtil.getTenant();
    if (tenant == null) throw new AccessDeniedException("Authenticated tenant required.");

    var request =
        CreditProductJson.parse(
            json, Request.class, 28000, CreditAmortizationPreviewValidation::invalid);
    if (request.quotation() == null
        || request.quotation().financing() == null
        || request.quotation().financing().policyVersion() == null)
      throw invalid(
          "quotation.financing.policyVersion",
          "The reviewed quotation and its policy version are required.");
    if (request.creditLine() == null)
      throw invalid("creditLine", "Select the applicable credit line.");
    if (request.valuationReference() != null
        && !CreditOriginationEvidence.validReference(request.valuationReference()))
      throw invalid("valuationReference", "A valid approved appraisal reference is required.");
    validateHash(request.costPreviewHash(), "costPreviewHash");
    if (request.previousAssessmentHash() != null)
      validateHash(request.previousAssessmentHash(), "previousAssessmentHash");

    var cost =
        CreditAmortizationPreviewValidation.nested(
            "quotation", () -> costs.preview(JSON.toJson(request.quotation())));
    if (!cost.previewHash().equals(request.costPreviewHash()))
      throw new CreditFinancialAnalysisService.CostChanged(cost.previewHash());
    var quote = cost.amortization();
    var today = quote.businessDate();
    var disbursement = quote.terms().expectedDisbursementDate();
    var version = versions.effective(quote.loanProductId(), today);
    if (version == null) throw new CreditProductPolicyService.VersionNotFound();
    if (version.version() != quote.policy().version())
      throw new CreditFinancingPreviewService.PolicyVersionChanged(version.version());
    var policy = version.policy();
    var product = nativeAccess.product(quote.loanProductId());
    var client = financingAccess.visibleClient(quote.clientId(), actor.getOffice().getHierarchy());
    var customer = customer(quote.clientId(), client, policy);

    List<Blocker> eligibility = new ArrayList<>();
    if (!client.active())
      eligibility.add(
          new Blocker(
              "CUSTOMER_INACTIVE",
              NATIVE,
              "quotation.financing.clientId",
              "The native customer is not active.",
              null));
    if (customer.type() == null || !policy.targetCustomerTypes().contains(customer.type()))
      eligibility.add(
          new Blocker(
              "CUSTOMER_LEGAL_FORM_INELIGIBLE",
              NATIVE,
              "quotation.financing.clientId",
              "The native customer legal form is unavailable or outside the published policy.",
              null));
    var productBlockers =
        productBlockers(product, policy, request.creditLine(), today, disbursement);
    var scheduledVersion = versions.effective(quote.loanProductId(), disbursement);
    if (scheduledVersion == null || scheduledVersion.version() != version.version())
      productBlockers.add(
          new Blocker(
              "POLICY_NOT_EFFECTIVE_AT_DISBURSEMENT",
              NATIVE,
              "quotation.financing.policyVersion",
              "Requote against the policy in effect for the selected disbursement date.",
              null));

    var valuation =
        request.valuationReference() == null
                || policy.collateral() == null
                || policy.collateral().maximumLoanToValuePercentage() == null
            ? null
            : evidence.valuation(request.valuationReference(), quote.financing());
    var lineCap = creditLineCap(policy, request.creditLine());
    var principalCap = CreditCollateralAssessment.min(product.maximumPrincipal(), lineCap);
    var ltv =
        CreditCollateralAssessment.ltv(
            quote.financing(),
            policy.collateral(),
            valuation,
            disbursement,
            principalCap,
            request.valuationReference() != null);
    var limits = limits(product, lineCap, principalCap, ltv, quote.financing());
    var liquid = CreditCollateralAssessment.liquid(quote.financing(), policy.collateral(), product);
    var analysis = CreditFinancialAnalysisService.calculate(cost, policy.tirConvention());
    var bonusedFees =
        quote.financing().feeAssessments().stream().filter(f -> f.bonus() != null).toList();
    List<Blocker> execution = new ArrayList<>();
    execution.add(
        new Blocker(
            "NATIVE_ORIGINATION_NOT_ENFORCED_BY_PLUGIN",
            EXECUTION,
            "readiness",
            "Direct native loan creation does not consult this assessment.",
            null));
    if (!bonusedFees.isEmpty())
      execution.add(
          new Blocker(
              "NATIVE_BONUS_EXECUTION_UNVERIFIED",
              EXECUTION,
              "quotation.bonuses",
              "The quoted discounts have no verified native posting path.",
              null));

    var comparison = quote.nativeComparison();
    var full = comparison.fullComparison();
    boolean nativeVerified = full != null && full.status() == NativeComparisonStatus.MATCHED;
    if (!nativeVerified)
      execution.add(
          new Blocker(
              "FULL_NATIVE_SCHEDULE_UNVERIFIED",
              EXECUTION,
              "nativeComparison",
              "Native Fineract has not reproduced every required schedule column and charge term.",
              null));
    boolean productEligible =
        productBlockers.isEmpty()
            && limits.blockers().isEmpty()
            && quote.financing().blockers().stream().noneMatch(b -> b.type() == NATIVE);
    var unique = new LinkedHashSet<>(analysis.blockers());
    unique.addAll(eligibility);
    unique.addAll(productBlockers);
    unique.addAll(limits.blockers());
    unique.addAll(ltv.blockers());
    unique.addAll(liquid.blockers());
    unique.addAll(execution);
    var blockers = List.copyOf(unique);
    var nativeReasons = full == null ? comparison.reasons() : full.reasons();
    var capabilities =
        List.of(
            quote.capabilities().stream()
                .filter(c -> c.capability() == QUOTATION_SUPPORTED)
                .findFirst()
                .orElseThrow(),
            new CapabilityStatus(
                NATIVE_SCHEDULE_VERIFIED,
                nativeVerified,
                nativeVerified
                    ? List.of()
                    : java.util.stream.Stream.concat(
                            java.util.stream.Stream.of("FULL_NATIVE_SCHEDULE_UNVERIFIED"),
                            nativeReasons.stream())
                        .distinct()
                        .toList()),
            new CapabilityStatus(
                FINANCIAL_EXECUTION_SUPPORTED,
                false,
                blockers.stream()
                    .filter(b -> b.type() == EXECUTION)
                    .map(Blocker::code)
                    .distinct()
                    .toList()));

    var servicing = servicing(cost.accounting());
    var unsigned =
        new Assessment(
            quote.policy(),
            today,
            quote.currencyCode(),
            request.creditLine(),
            customer,
            productEligible,
            cost.previewHash(),
            quote.financing().previewHash(),
            quote.previewHash(),
            quote.terms(),
            quote.financing().amounts(),
            limits,
            ltv,
            liquid,
            bonusedFees,
            cost.accounting(),
            servicing,
            comparison,
            SimulatorParity.APPROVAL_EVIDENCE_UNAVAILABLE,
            analysis.tir(),
            analysis.cat(),
            capabilities,
            false,
            blockers,
            null);
    String hash =
        CreditProductJson.sha256(
            JSON.toJson(
                List.of(
                    tenant.getTenantIdentifier(),
                    request.creditLine(),
                    request.valuationReference() == null ? "" : request.valuationReference(),
                    unsigned)));
    if (request.previousAssessmentHash() != null && !hash.equals(request.previousAssessmentHash()))
      throw new AssessmentChanged(hash);
    return new Assessment(
        unsigned.policy(),
        today,
        unsigned.currencyCode(),
        unsigned.creditLine(),
        customer,
        productEligible,
        unsigned.costPreviewHash(),
        unsigned.financingPreviewHash(),
        unsigned.amortizationPreviewHash(),
        unsigned.terms(),
        unsigned.amounts(),
        limits,
        ltv,
        liquid,
        bonusedFees,
        cost.accounting(),
        servicing,
        comparison,
        unsigned.simulatorParity(),
        analysis.tir(),
        analysis.cat(),
        capabilities,
        false,
        blockers,
        hash);
  }

  static Customer customer(
      long id, CreditFinancingPreviewAccess.ClientReference client, Policy policy) {
    return new Customer(id, client.customerType(), client.active(), client.eligibleFor(policy));
  }

  private static List<Blocker> productBlockers(
      NativeLoanProduct product,
      Policy policy,
      CreditProductPolicyData.CreditLine line,
      LocalDate today,
      LocalDate disbursement) {
    List<Blocker> result = new ArrayList<>();
    if (!policy.applicability().contains(line))
      result.add(
          new Blocker(
              "CREDIT_LINE_INELIGIBLE",
              EVIDENCE,
              "creditLine",
              "The published product policy does not cover this credit line.",
              null));
    if (product.startDate() != null && product.startDate().isAfter(today)
        || product.closeDate() != null && product.closeDate().isBefore(disbursement))
      result.add(
          new Blocker(
              "NATIVE_PRODUCT_NOT_OPEN_FOR_QUOTATION",
              NATIVE,
              "quotation.financing.loanProductId",
              "The native product must be open now and through the selected disbursement date.",
              null));
    return result;
  }

  private static BigDecimal creditLineCap(Policy policy, CreditProductPolicyData.CreditLine line) {
    if (policy.creditLineLimits() == null) return null;
    return policy.creditLineLimits().stream()
        .filter(limit -> limit.creditLine() == line)
        .map(CreditProductPolicyData.CreditLineLimit::maximumFinancedPrincipal)
        .findFirst()
        .orElse(null);
  }

  private static FinancingLimits limits(
      NativeLoanProduct product,
      BigDecimal lineCap,
      BigDecimal principalCap,
      Ltv ltv,
      CreditFinancingPreviewData.Preview quote) {
    var blockers =
        new ArrayList<>(
            quote.blockers().stream()
                .filter(b -> b.code().equals("PRINCIPAL_OUTSIDE_NATIVE_BOUNDS"))
                .toList());
    var principal = quote.amounts().totalFinancedPrincipal();
    if (lineCap != null && principal != null && principal.compareTo(lineCap) > 0)
      blockers.add(
          new Blocker(
              "CREDIT_LINE_PRINCIPAL_LIMIT_EXCEEDED",
              RECONCILIATION,
              "creditLine",
              "Recalculate and review the quotation within the credit line principal limit.",
              principal.subtract(lineCap)));
    var basis = ltv.exposureBasis();
    if (basis == CreditProductPolicyData.LtvExposureBasis.TOTAL_FINANCED_PRINCIPAL
        || basis == CreditProductPolicyData.LtvExposureBasis.GROSS_DISBURSEMENT)
      principalCap = ltv.maximumPermissibleExposure();
    return new FinancingLimits(
        product.minimumPrincipal(),
        product.maximumPrincipal(),
        lineCap,
        principalCap,
        List.copyOf(blockers));
  }

  private static List<ServicingCheck> servicing(
      CreditCostPreviewData.AccountingReadiness accounting) {
    var checks = new ArrayList<ServicingCheck>();
    for (String operation :
        List.of(
            "LOAN_CREATION",
            "APPROVAL",
            "DISBURSEMENT",
            "FINANCING_ADJUSTMENTS",
            "INTEREST_POSTING_AND_ACCRUAL",
            "DEFERRED_INTEREST",
            "FEE_ASSESSMENT_AND_COLLECTION",
            "VAT_ACCOUNTING",
            "COLLATERAL_RESTRICTIONS",
            "REVERSALS",
            "LOAN_CLOSURE"))
      checks.add(
          new ServicingCheck(
              operation, EvidenceStatus.UNVERIFIED, "NO_QUOTATION_LIFECYCLE_EVIDENCE"));
    checks.add(
        new ServicingCheck(
            "REPAYMENT_ALLOCATION",
            accounting.allocationVerified()
                ? EvidenceStatus.CONFIGURATION_VERIFIED
                : EvidenceStatus.UNVERIFIED,
            accounting.allocationVerified()
                ? "NATIVE_PRODUCT_STRATEGY"
                : "PAYMENT_ALLOCATION_UNVERIFIED"));
    return List.copyOf(checks);
  }

  private static void validateHash(String value, String field) {
    if (value == null || !value.matches("[0-9a-f]{64}"))
      throw invalid(field, "A SHA-256 hex digest is required.");
  }

  static final class AssessmentChanged extends RuntimeException {
    final String currentHash;

    AssessmentChanged(String currentHash) {
      super("The origination assessment changed.");
      this.currentHash = currentHash;
    }
  }
}
