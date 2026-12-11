/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewFixtures.json;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewFixtures.DATE;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewFixtures.version;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.CapabilityStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ExecutionCapability;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativePeriod;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class CreditAmortizationPreviewServiceTest {
  static final String TENANT = "web1555-amortization-unit";
  final PlatformSecurityContext security = mock(PlatformSecurityContext.class);
  final CreditProductNativeAccess nativeAccess = mock(CreditProductNativeAccess.class);
  final CreditProductPolicyVersions versions = mock(CreditProductPolicyVersions.class);
  final CreditFinancingPreviewAccess access = mock(CreditFinancingPreviewAccess.class);
  final CreditFinancingEvidence evidence = mock(CreditFinancingEvidence.class);
  final CreditAmortizationNativeSchedule nativeSchedule =
      mock(CreditAmortizationNativeSchedule.class);
  final CreditAmortizationPreviewService service =
      new CreditAmortizationPreviewService(
          security,
          new CreditFinancingPreviewService(
              security,
              nativeAccess,
              versions,
              access,
              evidence,
              new CreditFinancingPreviewValidation()),
          new CreditAmortizationPreviewValidation(),
          nativeSchedule,
          new CreditBonusAssessment(null));

  @AfterEach
  void clear() {
    MoneyHelper.clearCacheForTenant(TENANT);
    ThreadLocalContextUtil.reset();
  }

  AppUser actor() {
    var actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".");
    when(actor.getOffice()).thenReturn(office);
    when(security.authenticatedUser()).thenReturn(actor);
    return actor;
  }

  void tenant() {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(TENANT);
    ThreadLocalContextUtil.setTenant(tenant);
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
    MoneyHelper.initializeTenantRoundingMode(TENANT, RoundingMode.HALF_EVEN.ordinal());
  }

  void published(Policy policy, long number, NativeTaxGroup taxGroup) {
    var context = CreditProductPolicyFixtures.context(CreditProductPolicyFixtures.nativeProduct());
    var current = CreditAmortizationPreviewFixtures.with(context, "taxGroup", taxGroup);
    when(nativeAccess.product(7)).thenReturn(context.product());
    when(nativeAccess.context(any(), any(), any())).thenReturn(current);
    org.mockito.Mockito.lenient().when(nativeAccess.taxGroup(eq(31L), any())).thenReturn(taxGroup);
    when(versions.effective(7, DATE)).thenReturn(version(policy, context, number));
  }

  void published(Policy policy) {
    published(policy, 1, new NativeTaxGroup(31, "IVA", new BigDecimal("16"), 1));
  }

  void ready() {
    actor();
    tenant();
    published(CreditProductPolicyFixtures.policy());
  }

  /** A natively expressible PF policy: VAT on fees only and interest-only grace. */
  static Policy nativePolicy() {
    return CreditAmortizationPreviewFixtures.policy(
        Map.of(
            "vat.applyToInterest",
            false,
            "vat.applyToFees",
            true,
            "gracePolicies[0].graceMode",
            "INTEREST_ONLY",
            "gracePolicies[0].interestPaymentGracePeriods",
            0,
            "gracePolicies[0].deferredInterestTreatment",
            "NOT_APPLICABLE"));
  }

  static CapabilityStatus capability(Preview p, ExecutionCapability c) {
    return p.capabilities().stream().filter(s -> s.capability() == c).findFirst().orElseThrow();
  }

  static Blocker blocker(Preview p, String code) {
    return p.blockers().stream().filter(b -> b.code().equals(code)).findFirst().orElse(null);
  }

  static String invalidField(Runnable call) {
    var failure = assertThrows(PlatformApiDataValidationException.class, call::run);
    return failure.getErrors().getFirst().getParameterName();
  }

  void deniedWithoutReachingStorage() {
    assertThrows(AccessDeniedException.class, () -> service.preview(json(Map.of())));
    assertThrows(AccessDeniedException.class, () -> service.preview("{"));
    verifyNoInteractions(nativeAccess, versions, access, evidence, nativeSchedule);
  }

  @Test
  void previewIsGuardedAndHoldsNoTransaction() throws Exception {
    var method = CreditAmortizationPreviewService.class.getMethod("preview", String.class);
    assertTrue(
        method
            .getAnnotation(PreAuthorize.class)
            .value()
            .contains(CreditAmortizationPreviewService.CALCULATE));
    assertEquals(
        Propagation.NOT_SUPPORTED, method.getAnnotation(Transactional.class).propagation());
  }

  @Test
  void unauthenticatedCallsCannotReachParsingOrStorage() {
    when(security.authenticatedUser()).thenThrow(new AccessDeniedException("Unauthenticated"));
    deniedWithoutReachingStorage();
  }

  @Test
  void bothTheScheduleAndTheFinancingPermissionsAreRequired() {
    for (String missing :
        List.of(
            CreditAmortizationPreviewService.CALCULATE, CreditFinancingPreviewService.CALCULATE)) {
      var actor = actor();
      tenant();
      doThrow(new AccessDeniedException("Forbidden")).when(actor).validateHasPermissionTo(missing);
      deniedWithoutReachingStorage();
      ThreadLocalContextUtil.reset();
    }
  }

  @Test
  void missingTenantIsDenied() {
    actor();
    deniedWithoutReachingStorage();
  }

  @Test
  void referenceScheduleAmortizesTheFinancedPrincipalAndIsNotNativelyExpressible() {
    ready();
    var p = service.preview(json(Map.of()));
    var s = p.schedule();
    assertEquals(p.financing().amounts().totalFinancedPrincipal(), s.financedPrincipal());
    assertEquals(new BigDecimal("951750.00"), s.financedPrincipal());
    assertEquals(60, s.periods().size());
    assertEquals(1, p.policy().version());
    assertEquals(p.financing().policy(), p.policy());
    assertEquals(DATE, p.businessDate());
    assertEquals("HALF_EVEN", p.roundingMode());
    assertEquals(ComponentStatus.APPLIED, s.interestVat().status());
    assertEquals(new BigDecimal("16"), s.interestVat().rate());
    assertEquals("NATIVE_TAX_GROUP:31", s.interestVat().source());
    assertEquals(ComponentStatus.NOT_APPLICABLE, s.otherCharges().status());

    assertEquals(NativeComparisonStatus.NOT_EQUIVALENT, p.nativeComparison().status());
    assertEquals(1, p.nativeComparison().nativeAmortizationMethod());
    verifyNoInteractions(nativeSchedule);
    assertEquals(BlockerType.EXECUTION, blocker(p, "NATIVE_SCHEDULE_NOT_EQUIVALENT").type());
    assertEquals(BlockerType.RECONCILIATION, blocker(p, "SIMULATOR_PARITY_NOT_APPROVED").type());
    // Financing blockers from PR 01/02 are kept, not removed because a schedule now exists.
    assertTrue(
        p.financing().blockers().stream()
            .anyMatch(b -> b.code().equals("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED")));

    assertEquals(p.complete(), capability(p, ExecutionCapability.QUOTATION_SUPPORTED).satisfied());
    assertTrue(p.complete());
    var nativeVerified = capability(p, ExecutionCapability.NATIVE_SCHEDULE_VERIFIED);
    assertFalse(nativeVerified.satisfied());
    assertTrue(nativeVerified.reasons().contains("NATIVE_NOT_EQUIVALENT"));
    assertTrue(nativeVerified.reasons().contains("PF_LEVEL_INSTALLMENT_INCLUDES_VAT"));
    var execution = capability(p, ExecutionCapability.FINANCIAL_EXECUTION_SUPPORTED);
    assertFalse(execution.satisfied());
    assertTrue(execution.reasons().contains("QUOTATION_PREVIEW_DOES_NOT_AUTHORIZE_ORIGINATION"));
    assertTrue(execution.reasons().contains("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"));
    assertTrue(execution.reasons().contains("NATIVE_SCHEDULE_NOT_EQUIVALENT"));

    assertTrue(p.previewHash().matches("[0-9a-f]{64}"));
    assertEquals(p, service.preview(json(Map.of())));
    assertNotEquals(
        p.previewHash(), service.preview(json(Map.of("annualInterestRate", 21))).previewHash());
  }

  @Test
  void financialAnalysisAddsAnAnnualInstallmentFeeOnceAndBlocksUnapprovedRates() {
    actor();
    tenant();
    published(
        CreditAmortizationPreviewFixtures.policy(
            Map.of(
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT",
                "fees[1].allowedTreatments", List.of("DEDUCTED_FROM_DISBURSEMENT", "FINANCED"))));
    var quote = service.preview(json(Map.of()));
    var analysis = CreditFinancialAnalysisService.calculate(asCost(quote), null);
    assertTrue(analysis.cashFlowComplete());
    assertEquals(
        CreditFinancialAnalysisData.RateStatus.METHODOLOGY_UNAPPROVED, analysis.tir().status());
    assertEquals(
        CreditFinancialAnalysisData.RateStatus.METHODOLOGY_UNAPPROVED, analysis.cat().status());
    var due = quote.schedule().periods().get(12);
    var flow = analysis.cashFlows().get(13);
    assertEquals(due.dueDate(), flow.date());
    assertEquals(due.totalPayment(), flow.signedNetAmount());
    assertEquals(
        1,
        flow.lines().stream()
            .filter(line -> line.kind() == CreditFinancialAnalysisData.CashFlowKind.INSTALLMENT_FEE)
            .count());
    assertEquals(new BigDecimal("107500.00"), analysis.summary().totalRecurringCharges());
    assertEquals(new BigDecimal("-878500.00"), analysis.summary().initialCustomerCashFlow());
  }

  @Test
  void financialAnalysisIncludesCapitalizedGraceInterestInPrincipalAndInItsCostDisclosure() {
    actor();
    tenant();
    published(
        CreditAmortizationPreviewFixtures.policy(
            Map.of(
                "vat.applyToInterest",
                false,
                "vat.applyToFees",
                true,
                "gracePolicies[0].deferredInterestTreatment",
                "CAPITALIZE")));
    var quote = service.preview(json(Map.of()));
    var analysis =
        CreditFinancialAnalysisService.calculate(
            asCost(quote), CreditProductPolicyData.TirConvention.DATED_ACTUAL_365_FIXED);
    assertTrue(analysis.cashFlowComplete());
    assertEquals(CreditFinancialAnalysisData.RateStatus.CALCULATED, analysis.tir().status());
    assertEquals(new BigDecimal("190350.00"), analysis.summary().totalGraceInterest());
    assertEquals(new BigDecimal("1142100.00"), analysis.summary().totalRepaymentPrincipal());
    assertEquals(new BigDecimal("0.00"), quote.schedule().totals().deferredInterest());
  }

  @Test
  void financialAnalysisKeepsAnIncompleteQuoteExplicitAndSuppressesTir() {
    actor();
    tenant();
    published(CreditProductPolicyFixtures.policy(), 1, new NativeTaxGroup(31, "IVA", null, 0));
    var analysis =
        CreditFinancialAnalysisService.calculate(
            asCost(service.preview(json(Map.of()))),
            CreditProductPolicyData.TirConvention.DATED_ACTUAL_365_FIXED);
    assertFalse(analysis.cashFlowComplete());
    assertNull(analysis.summary().totalCustomerFinancingCost());
    assertNull(analysis.tir().annualPercentage());
    assertEquals(
        CreditFinancialAnalysisData.RateStatus.INCOMPLETE_CASH_FLOW, analysis.tir().status());
  }

  private static CreditCostPreviewData.Preview asCost(Preview preview) {
    return CreditCostPreviewService.breakdown(
        preview,
        new CreditCostPreviewData.AccountingReadiness(
            "mifos-standard-strategy",
            List.of(),
            true,
            1,
            List.of(),
            false,
            false,
            null,
            List.of()));
  }

  @Test
  void theFinancingTheClientSawMustStillBeCurrent() {
    ready();
    String current = service.preview(json(Map.of())).financing().previewHash();
    assertNotNull(service.preview(json(Map.of("financingPreviewHash", current))).schedule());
    var changed =
        assertThrows(
            CreditAmortizationPreviewService.FinancingChanged.class,
            () -> service.preview(json(Map.of("financingPreviewHash", "0".repeat(64)))));
    assertEquals(current, changed.currentHash);
    verifyNoInteractions(nativeSchedule);
  }

  @Test
  void stalePolicyVersionsAreRejectedForRecalculation() {
    actor();
    tenant();
    published(
        CreditProductPolicyFixtures.policy(), 2, new NativeTaxGroup(31, "IVA", BigDecimal.TEN, 1));
    var financing = CreditFinancingPreviewFixtures.json(7, 5, Map.of("policyVersion", 1));
    var stale =
        assertThrows(
            CreditFinancingPreviewService.PolicyVersionChanged.class,
            () -> service.preview(json(financing, Map.of())));
    assertEquals(2, stale.effectiveVersion);
  }

  @Test
  void productsWithoutAnEffectiveVersionCannotBeScheduled() {
    actor();
    tenant();
    when(nativeAccess.product(7)).thenReturn(CreditProductPolicyFixtures.nativeProduct());
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class, () -> service.preview(json(Map.of())));
  }

  @Test
  void financingInconsistenciesAreReportedAgainstTheNestedField() {
    ready();
    assertEquals(
        "financing.currencyCode",
        invalidField(
            () ->
                service.preview(
                    json(
                        CreditFinancingPreviewFixtures.json(7, 5, Map.of("currencyCode", "USD")),
                        Map.of()))));
  }

  @Test
  void exactlyOneScheduleOfTheSelectedTypeIsReturned() {
    ready();
    when(nativeSchedule.calculate(any()))
        .thenReturn(new NativeSchedule(null, "NATIVE_SCHEDULE_FAILED:error.msg.test"));
    var pf = service.preview(json(Map.of("amortizationType", "PF")));
    var pd = service.preview(json(Map.of("amortizationType", "PD")));
    assertEquals(pf.financing(), pd.financing());
    assertEquals(AmortizationType.PF, pf.schedule().terms().amortizationType());
    assertNotNull(pf.schedule().levelInstallment());
    assertNull(pf.schedule().principalInstallment());
    assertEquals(AmortizationType.PD, pd.schedule().terms().amortizationType());
    assertNull(pd.schedule().levelInstallment());
    assertNull(pd.schedule().fixedInstallment());
    assertEquals(new BigDecimal("19828.12"), pd.schedule().principalInstallment());
    assertEquals(0, pd.schedule().totals().deferredInterest().signum());
    assertEquals(new BigDecimal("18400.50"), pd.schedule().periods().getFirst().totalPayment());
    assertNotEquals(pf.previewHash(), pd.previewHash());

    // PF with VAT is not natively expressible; PD keeps VAT outside principal and interest, so its
    // principal and interest are compared with native EQUAL_PRINCIPAL.
    assertEquals(NativeComparisonStatus.NOT_EQUIVALENT, pf.nativeComparison().status());
    assertEquals(NativeComparisonStatus.UNAVAILABLE, pd.nativeComparison().status());
    assertEquals(0, pd.nativeComparison().nativeAmortizationMethod());
    verify(nativeSchedule)
        .calculate(
            argThat(
                t ->
                    t.amortizationMethod() == 0
                        && t.graceOnPrincipalPayment() == 12
                        && t.graceOnInterestPayment() == 0
                        && t.principal().equals(new BigDecimal("951750.00"))));
    verifyNoMoreInteractions(nativeSchedule);
  }

  @Test
  void deferredInterestIsNeverCapitalizedWithoutThePolicy() {
    ready();
    assertEquals(
        "deferredInterestTreatment",
        invalidField(
            () -> service.preview(json(Map.of("deferredInterestTreatment", "CAPITALIZE")))));
  }

  @Test
  void nativelyExpressibleSchedulesAreVerifiedAgainstTheNativeCalculation() {
    actor();
    tenant();
    published(nativePolicy());
    List<NativeTerms> requested = new ArrayList<>();
    when(nativeSchedule.calculate(any()))
        .thenReturn(new NativeSchedule(null, "NATIVE_SCHEDULE_FAILED:error.msg.test"));

    var unmatched = service.preview(json(Map.of()));
    assertEquals(NativeComparisonStatus.UNAVAILABLE, unmatched.nativeComparison().status());
    assertEquals(BlockerType.NATIVE, blocker(unmatched, "NATIVE_SCHEDULE_UNAVAILABLE").type());

    var quoted = unmatched.schedule();
    when(nativeSchedule.calculate(any()))
        .thenAnswer(
            call -> {
              requested.add(call.getArgument(0));
              return new NativeSchedule(nativePeriods(quoted, 0), null);
            });
    var matched = service.preview(json(Map.of()));
    assertEquals(NativeComparisonStatus.MATCHED, matched.nativeComparison().status());
    assertTrue(capability(matched, ExecutionCapability.NATIVE_SCHEDULE_VERIFIED).satisfied());
    assertFalse(capability(matched, ExecutionCapability.FINANCIAL_EXECUTION_SUPPORTED).satisfied());
    assertNull(blocker(matched, "NATIVE_SCHEDULE_MISMATCH"));
    var terms = requested.getLast();
    assertEquals(7, terms.loanProductId());
    assertEquals(5, terms.clientId());
    assertEquals(new BigDecimal("951750.00"), terms.principal());
    assertEquals(12, terms.graceOnPrincipalPayment());
    assertEquals(0, terms.graceOnInterestPayment());
    assertEquals(DATE, terms.submittedOnDate());

    when(nativeSchedule.calculate(any()))
        .thenReturn(new NativeSchedule(nativePeriods(quoted, 1), null));
    var mismatched = service.preview(json(Map.of()));
    assertEquals(NativeComparisonStatus.MISMATCHED, mismatched.nativeComparison().status());
    assertEquals(BlockerType.EXECUTION, blocker(mismatched, "NATIVE_SCHEDULE_MISMATCH").type());
    var verified = capability(mismatched, ExecutionCapability.NATIVE_SCHEDULE_VERIFIED);
    assertFalse(verified.satisfied());
    assertTrue(verified.reasons().contains("NATIVE_MISMATCHED"));
  }

  /** The quoted periods as native would report them, optionally one unit off in period 13. */
  static List<NativePeriod> nativePeriods(CreditAmortizationPreviewData.Schedule s, int offset) {
    return s.periods().stream()
        .map(
            p ->
                new NativePeriod(
                    p.period(),
                    p.dueDate(),
                    p.period() == 13
                        ? p.principal().add(BigDecimal.valueOf(offset))
                        : p.principal(),
                    p.interest().add(p.deferredInterest())))
        .toList();
  }

  @Test
  void unverifiedVatOmitsTotalsAndSkipsTheNativeComparison() {
    actor();
    tenant();
    published(CreditProductPolicyFixtures.policy(), 1, new NativeTaxGroup(31, "IVA", null, 0));
    var p = service.preview(json(Map.of()));
    assertFalse(p.complete());
    assertEquals(BlockerType.EVIDENCE, blocker(p, "INTEREST_VAT_RATE_UNAVAILABLE").type());
    assertEquals(ComponentStatus.UNAVAILABLE, p.schedule().interestVat().status());
    assertNull(p.schedule().totals().payments());
    assertNull(p.schedule().fixedInstallment());
    assertEquals(NativeComparisonStatus.NOT_COMPARED, p.nativeComparison().status());
    var quotation = capability(p, ExecutionCapability.QUOTATION_SUPPORTED);
    assertFalse(quotation.satisfied());
    assertEquals(List.of("INTEREST_VAT_RATE_UNAVAILABLE"), quotation.reasons());
    verifyNoInteractions(nativeSchedule);
  }

  @Test
  void pdUsesDatedInterestRatesAndPfBlocksAnUnapprovedVariableVatAnnuity() {
    ready();
    when(nativeSchedule.calculate(any())).thenReturn(new NativeSchedule(null, "unavailable"));
    when(nativeAccess.taxGroup(31L, DATE.plusMonths(2)))
        .thenReturn(new NativeTaxGroup(31, "IVA", new BigDecimal("8"), 1));
    var p = service.preview(json(Map.of("amortizationType", "PD")));
    assertEquals(new BigDecimal("2538.00"), p.schedule().periods().get(0).interestVat());
    assertEquals(new BigDecimal("1269.00"), p.schedule().periods().get(1).interestVat());
    var pf = service.preview(json(Map.of()));
    assertFalse(pf.complete());
    assertNotNull(blocker(pf, "PF_VARIABLE_INTEREST_VAT_UNVERIFIED"));
  }

  @Test
  void withoutAFinancedPrincipalNoScheduleIsInvented() {
    ready();
    when(access.renewalLoan(5, 91))
        .thenReturn(new CreditFinancingPreviewAccess.AccountReference(91, 11, "MXN"));
    when(evidence.renewalSettlement(eq(91L), any())).thenReturn(null);
    var p =
        service.preview(
            json(CreditFinancingPreviewFixtures.json(7, 5, Map.of("renewalLoanId", 91)), Map.of()));
    assertFalse(p.complete());
    assertNull(p.schedule());
    assertNotNull(blocker(p, "FINANCED_PRINCIPAL_UNAVAILABLE"));
    assertNull(blocker(p, "SIMULATOR_PARITY_NOT_APPROVED"));
    assertEquals(NativeComparisonStatus.NOT_COMPARED, p.nativeComparison().status());
    assertTrue(
        capability(p, ExecutionCapability.QUOTATION_SUPPORTED)
            .reasons()
            .containsAll(
                List.of("FINANCING_PREVIEW_INCOMPLETE", "FINANCED_PRINCIPAL_UNAVAILABLE")));
    verifyNoInteractions(nativeSchedule);
  }
}
