/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.apache.fineract.creditproduct.CreditProductPolicyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CreditProductPolicyValidationTest {
  final CreditProductPolicyValidation validation = new CreditProductPolicyValidation();

  WriteRequest parse(Map<String, ?> changes) {
    return validation.parse(request(0, changes));
  }

  String rejected(Map<String, ?> changes) {
    return rejectedJson(request(0, changes));
  }

  String rejectedJson(String json) {
    var failure =
        assertThrows(PlatformApiDataValidationException.class, () -> validation.parse(json));
    assertEquals(CreditProductPolicyValidation.INVALID, failure.getGlobalisationMessageCode());
    return failure.getErrors().getFirst().getParameterName();
  }

  static Map<String, Object> changes(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  @Test
  void referencePolicyParsesWithTypedValues() {
    var request = parse(Map.of());
    var p = request.policy();
    assertEquals(0L, request.expectedRevision());
    assertEquals(List.of(CreditLine.CSAF, CreditLine.C_SIMPLE, CreditLine.AUTO), p.applicability());
    assertEquals(AmortizationType.PF, p.defaultAmortizationType());
    assertEquals(0, new BigDecimal("20").compareTo(p.interestRate().defaultAnnualRate()));
    assertEquals(60, p.term().defaultNumberOfRepayments());
    assertEquals(GraceMode.ZERO_PAYMENT, p.gracePolicies().getFirst().graceMode());
    assertEquals(FeeTreatment.FINANCED, p.fees().getFirst().defaultTreatment());
    assertEquals(1, AmortizationType.PF.nativeAmortizationMethod());
    assertEquals(0, AmortizationType.PD.nativeAmortizationMethod());
  }

  @Test
  void singleAmortizationProductsAreValidWithoutAccountSelection() {
    var pdOnly =
        parse(
                changes(
                    "supportedAmortizationTypes",
                    List.of("PD"),
                    "defaultAmortizationType",
                    "PD",
                    "accountOverrides.amortizationTypeSelectable",
                    false,
                    "gracePolicies",
                    List.of(
                        Map.of(
                            "amortizationType",
                            "PD",
                            "graceMode",
                            "NONE",
                            "principalGracePeriods",
                            0,
                            "interestPaymentGracePeriods",
                            0,
                            "maximumPrincipalGracePeriods",
                            0,
                            "deferredInterestTreatment",
                            "NOT_APPLICABLE"))))
            .policy();
    assertEquals(List.of(AmortizationType.PD), pdOnly.supportedAmortizationTypes());
  }

  @Test
  void pfAndPdAreMutuallyExclusiveChoicesNotACombination() {
    assertEquals(
        "accountOverrides.amortizationTypeSelectable",
        rejected(Map.of("accountOverrides.amortizationTypeSelectable", false)));
    assertEquals(
        "accountOverrides.amortizationTypeSelectable",
        rejected(
            changes(
                "supportedAmortizationTypes",
                List.of("PF"),
                "gracePolicies[1].amortizationType",
                "PF")));
    assertEquals(
        "supportedAmortizationTypes",
        rejected(Map.of("supportedAmortizationTypes", List.of("PF", "PF"))));
    assertEquals(
        "defaultAmortizationType",
        rejected(
            changes(
                "supportedAmortizationTypes",
                List.of("PF"),
                "defaultAmortizationType",
                "PD",
                "accountOverrides.amortizationTypeSelectable",
                false)));
    // PF and PD keep separate grace rules: neither can borrow or merge the other's.
    assertEquals(
        "gracePolicies[1].amortizationType",
        rejected(Map.of("gracePolicies[1].amortizationType", "PF")));
    assertEquals("gracePolicies", rejected(Map.of("-gracePolicies", "")));
  }

  @Test
  void flatInterestCannotExpressDecreasingPayments() {
    assertEquals(
        "interestRate.interestMethod", rejected(Map.of("interestRate.interestMethod", "FLAT")));
  }

  @Test
  void rateRangesMustBeOrderedAndBounded() {
    assertEquals("interestRate", rejected(Map.of("interestRate.minimumAnnualRate", 21)));
    assertEquals("interestRate", rejected(Map.of("interestRate.defaultAnnualRate", 37)));
    assertEquals("interestRate", rejected(Map.of("interestRate.maximumAnnualRate", 1001)));
    assertEquals(
        "interestRate", rejected(Map.of("accountOverrides.interestRateOverridable", false)));
    assertEquals(
        "interestRate.dayCountConvention",
        rejected(changes("interestRate.dayCountConvention", null)));
    // Rates above 100% are legitimate in Mexican microcredit and are accepted.
    parse(
        changes(
            "interestRate.defaultAnnualRate", 120,
            "interestRate.maximumAnnualRate", 150));
  }

  @Test
  void termAndFrequencyMustBeConsistent() {
    assertEquals("term", rejected(Map.of("term.minimumNumberOfRepayments", 0)));
    assertEquals("term", rejected(Map.of("term.defaultNumberOfRepayments", 90)));
    assertEquals(
        "term",
        rejected(
            changes("term.maximumNumberOfRepayments", 601, "term.defaultNumberOfRepayments", 60)));
    assertEquals("term.repaymentEvery", rejected(Map.of("term.repaymentEvery", 0)));
    assertEquals("term.repaymentEvery", rejected(Map.of("term.repaymentEvery", 101)));
    assertEquals(
        "term.repaymentEvery",
        rejected(changes("term.repaymentFrequency", "SEMI_MONTHLY", "term.repaymentEvery", 2)));
    parse(Map.of("term.repaymentFrequency", "SEMI_MONTHLY"));
  }

  @Test
  void graceMustFitInsideTheShortestTerm() {
    assertEquals(
        "gracePolicies[0].maximumPrincipalGracePeriods",
        rejected(
            changes(
                "term.minimumNumberOfRepayments", 12,
                "term.defaultNumberOfRepayments", 12)));
    assertEquals(
        "gracePolicies[0].maximumPrincipalGracePeriods",
        rejected(Map.of("gracePolicies[0].maximumPrincipalGracePeriods", 11)));
    assertEquals(
        "gracePolicies[0].maximumPrincipalGracePeriods",
        rejected(Map.of("gracePolicies[0].maximumPrincipalGracePeriods", 18)));
    var ranged =
        parse(
            changes(
                "accountOverrides.principalGraceOverridable",
                true,
                "gracePolicies[0].maximumPrincipalGracePeriods",
                18));
    assertEquals(18, ranged.policy().gracePolicies().getFirst().maximumPrincipalGracePeriods());
  }

  @Test
  void graceModesAndDeferredInterestTreatmentMustAgree() {
    // Zero-payment grace defers interest for exactly the principal grace periods.
    assertEquals(
        "gracePolicies[0]", rejected(Map.of("gracePolicies[0].interestPaymentGracePeriods", 6)));
    assertEquals(
        "gracePolicies[0].deferredInterestTreatment",
        rejected(Map.of("gracePolicies[0].deferredInterestTreatment", "NOT_APPLICABLE")));
    // Interest-only grace collects interest, so nothing is deferred.
    assertEquals(
        "gracePolicies[1]", rejected(Map.of("gracePolicies[1].interestPaymentGracePeriods", 12)));
    assertEquals(
        "gracePolicies[1].deferredInterestTreatment",
        rejected(Map.of("gracePolicies[1].deferredInterestTreatment", "CAPITALIZE")));
    assertEquals("gracePolicies[1]", rejected(Map.of("gracePolicies[1].graceMode", "NONE")));
    assertEquals(
        "gracePolicies[1]",
        rejected(
            changes(
                "gracePolicies[1].principalGracePeriods", 0,
                "gracePolicies[1].maximumPrincipalGracePeriods", 0)));
  }

  @Test
  void downPaymentRulesMustBeOrderedAndConsistent() {
    assertEquals("downPayment", rejected(Map.of("downPayment.maximumPercentage", 100)));
    assertEquals("downPayment", rejected(Map.of("downPayment.minimumPercentage", 60)));
    assertEquals(
        "downPayment.defaultPercentage", rejected(Map.of("downPayment.defaultPercentage", 5)));
    assertEquals(
        "downPayment.maximumAmount",
        rejected(
            changes("downPayment.minimumAmount", 200000, "downPayment.maximumAmount", 100000)));
    assertEquals("downPayment.required", rejected(Map.of("downPayment.required", false)));
    assertEquals(
        "downPayment.required",
        rejected(
            changes(
                "downPayment.minimumPercentage", 0,
                "downPayment.defaultPercentage", 0)));
    assertEquals("downPayment", rejected(Map.of("accountOverrides.downPaymentOverridable", false)));
    assertEquals("downPayment.inputModes", rejected(Map.of("downPayment.inputModes", List.of())));
    var optional =
        parse(
            changes(
                "downPayment.required", false,
                "downPayment.minimumPercentage", 0,
                "downPayment.defaultPercentage", 0));
    assertFalse(optional.policy().downPayment().required());
    var amountOnly =
        parse(
            changes(
                "downPayment.minimumPercentage", 0,
                "downPayment.defaultPercentage", null,
                "downPayment.minimumAmount", 50000));
    assertTrue(amountOnly.policy().downPayment().required());
  }

  @Test
  void renewalRulesNeedValidReferences() {
    assertEquals(
        "renewal.eligibleLoanProductIds",
        rejected(Map.of("renewal.eligibleLoanProductIds", List.of())));
    assertEquals(
        "renewal.eligibleLoanProductIds",
        rejected(Map.of("renewal.eligibleLoanProductIds", List.of(0))));
    assertEquals(
        "renewal.eligibleLoanProductIds",
        rejected(Map.of("renewal.eligibleLoanProductIds", List.of(11, 11))));
    assertEquals(
        "renewal.maximumShareOfQuotationPercentage",
        rejected(Map.of("renewal.maximumShareOfQuotationPercentage", 101)));
    assertEquals("renewal", rejected(Map.of("renewal.allowed", false)));
    var disabled =
        parse(
            changes(
                "renewal.allowed",
                false,
                "renewal.eligibleLoanProductIds",
                List.of(),
                "renewal.maximumShareOfQuotationPercentage",
                null));
    assertFalse(disabled.policy().renewal().allowed());
  }

  @Test
  void feeReferencesAndTreatmentsMustBeCoherent() {
    assertEquals("fees[1].code", rejected(Map.of("fees[1].code", "ORIGINATION_COMMISSION")));
    assertEquals("fees[1].chargeId", rejected(Map.of("fees[1].chargeId", 21)));
    assertEquals("fees[1].chargeId", rejected(Map.of("fees[1].chargeId", 0)));
    assertEquals("fees[0].code", rejected(Map.of("fees[0].code", "lower-case")));
    assertEquals(
        "fees[0].defaultTreatment",
        rejected(Map.of("fees[0].defaultTreatment", "PAID_SEPARATELY")));
    assertEquals("fees[0].annualFinancing", rejected(Map.of("fees[0].recurrence", "ANNUAL")));
    assertEquals(
        "fees[0].annualFinancing",
        rejected(Map.of("fees[0].annualFinancing", "FINANCE_FULL_TERM")));
    assertEquals(
        "fees[1].defaultTreatment",
        rejected(
            changes(
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "FINANCE_FULL_TERM")));
    assertEquals(
        "fees[1].allowedTreatments",
        rejected(
            changes(
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT")));
    var annual =
        parse(
            changes(
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT",
                "fees[1].allowedTreatments", List.of("DEDUCTED_FROM_DISBURSEMENT", "FINANCED")));
    assertEquals(FeeRecurrence.ANNUAL, annual.policy().fees().get(1).recurrence());
  }

  @Test
  void vatOnFeesRequiresAFeeVatPolicy() {
    assertEquals("fees[0].vatApplicable", rejected(Map.of("fees[0].vatApplicable", true)));
    assertEquals("vat", rejected(Map.of("vat.applyToInterest", false)));
    assertEquals("vat.taxGroupId", rejected(Map.of("vat.taxGroupId", 0)));
    parse(changes("fees[0].vatApplicable", true, "vat.applyToFees", true));
    parse(changes("vat", null, "fees[0].vatApplicable", false));
  }

  @Test
  void lateInterestIsAnOptionalExplicitListOfPenaltyCharges() {
    assertNull(parse(Map.of()).policy().lateInterest(), "no penalty is late interest by default");
    var policy =
        parse(changes("lateInterest", Map.of("penaltyChargeIds", List.of(91, 92)))).policy();
    assertEquals(List.of(91L, 92L), policy.lateInterest().penaltyChargeIds());
    assertEquals(
        "lateInterest.penaltyChargeIds",
        rejected(changes("lateInterest", Map.of("penaltyChargeIds", List.of()))));
    assertEquals(
        "lateInterest.penaltyChargeIds",
        rejected(changes("lateInterest", Map.of("penaltyChargeIds", List.of(91, 91)))));
    assertEquals(
        "lateInterest.penaltyChargeIds",
        rejected(changes("lateInterest", Map.of("penaltyChargeIds", List.of(0)))));
    var withNull = new java.util.ArrayList<Object>();
    withNull.add(null);
    assertEquals(
        "policy.lateInterest.penaltyChargeIds[0]",
        rejected(changes("lateInterest", Map.of("penaltyChargeIds", withNull))));
    assertEquals(
        "lateInterest.penaltyChargeIds",
        rejected(
            changes(
                "lateInterest", Map.of("penaltyChargeIds", List.of(UNIT_IDS.commissionCharge())))));
  }

  @Test
  void collateralPercentagesAndReferencesAreBounded() {
    assertEquals(
        "collateral.maximumLoanToValuePercentage",
        rejected(Map.of("collateral.maximumLoanToValuePercentage", 0)));
    assertEquals(
        "collateral.liquidCollateralPercentage",
        rejected(Map.of("collateral.liquidCollateralPercentage", 101)));
    assertEquals(
        "collateral.liquidCollateralBasis",
        rejected(changes("collateral.liquidCollateralBasis", null)));
    assertEquals(
        "collateral.eligibleCollateralSavingsProductIds",
        rejected(Map.of("collateral.eligibleCollateralSavingsProductIds", List.of())));
    assertEquals("collateral", rejected(Map.of("collateral.liquidCollateralPercentage", 0)));
    assertEquals(
        "collateral",
        rejected(
            changes(
                "collateral.liquidCollateralPercentage", 0,
                "collateral.liquidCollateralBasis", null,
                "collateral.eligibleCollateralSavingsProductIds", null,
                "collateral.maximumLoanToValuePercentage", null)));
    parse(
        changes(
            "collateral.liquidCollateralPercentage", 0,
            "collateral.liquidCollateralBasis", null,
            "collateral.eligibleCollateralSavingsProductIds", null));
    parse(changes("collateral", null));
  }

  @Test
  void bonusesAreBoundedReferences() {
    assertEquals(
        "bonuses[0].maximumPercentage", rejected(Map.of("bonuses[0].maximumPercentage", 0)));
    assertEquals(
        "bonuses[0].requiresAuthorization",
        rejected(changes("bonuses[0].requiresAuthorization", null)));
    parse(Map.of("bonuses", List.of()));
  }

  @Test
  void productIdentityIsRequired() {
    assertEquals("productCode", rejected(Map.of("productCode", "x")));
    assertEquals("displayName", rejected(Map.of("displayName", " ")));
    assertEquals("displayName", rejected(Map.of("displayName", "bad\u0007name")));
    assertEquals("applicability", rejected(Map.of("applicability", List.of())));
    assertEquals("targetCustomerTypes", rejected(Map.of("targetCustomerTypes", List.of())));
    assertEquals("currencyCode", rejected(Map.of("currencyCode", "mxn")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "[]",
        "{\"expectedRevision\":0}",
        "{\"expectedRevision\":-1,\"policy\":null}",
        "{\"expectedRevision\":0,\"expectedRevision\":1,\"policy\":null}",
        "{\"expectedRevision\":0,\"policy\":{},\"unknown\":1}",
        "{\"expectedRevision\":\"0\",\"policy\":{}}",
        "{\"expectedRevision\":0.5,\"policy\":{}}",
        "{\"expectedRevision\":0,\"policy\":{\"productCode\":\"CSAF\"",
      })
  void malformedOrAmbiguousJsonIsRejected(String json) {
    assertThrows(PlatformApiDataValidationException.class, () -> validation.parse(json));
  }

  @Test
  void numbersAreStrictDecimalsWithoutSignsOrExponents() {
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            validation.parse(
                request(0, Map.of())
                    .replace("\"defaultAnnualRate\":20", "\"defaultAnnualRate\":-20")));
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            validation.parse(
                request(0, Map.of())
                    .replace("\"defaultAnnualRate\":20", "\"defaultAnnualRate\":2e1")));
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            validation.parse(
                request(0, Map.of())
                    .replace("\"defaultAnnualRate\":20", "\"defaultAnnualRate\":20.0000001")));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parse(request(0, Map.of("downPayment.inputModes", List.of("CASH")))));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parse(request(0, Map.of("fees[0].unknownField", 1))));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parse(request(0, Map.of("displayName", "x".repeat(201)))));
    assertEquals(
        "expectedRevision",
        rejectedJson(
            request(0, Map.of()).replace("\"expectedRevision\":0", "\"expectedRevision\":null")));
  }

  @Test
  void requestsAreBoundedInSize() {
    String padding = " ".repeat(64001);
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parse(request(0, Map.of()) + padding));
  }

  @Test
  void nativeChecksRejectCurrencyAndPrecisionMismatches() {
    var policy = policy();
    validation.validateAgainstNative(policy, nativeProduct());
    var usd = withCurrency(nativeProduct(), "USD", 2);
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> validation.validateAgainstNative(policy, usd));
    assertEquals("currencyCode", failure.getErrors().getFirst().getParameterName());
    var precise =
        validation
            .parse(request(0, changes("downPayment.minimumAmount", new BigDecimal("50000.125"))))
            .policy();
    failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> validation.validateAgainstNative(precise, nativeProduct()));
    assertEquals("downPayment.minimumAmount", failure.getErrors().getFirst().getParameterName());
    validation.validateAgainstNative(precise, withCurrency(nativeProduct(), "MXN", 3));
  }

  @Test
  void publishRequestsNeedARevisionAndAnIsoDate() {
    var publish =
        validation.parsePublish("{\"expectedRevision\":2,\"effectiveFrom\":\"2026-12-31\"}");
    assertEquals(LocalDate.of(2026, 12, 31), publish.effectiveFrom());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parsePublish("{\"expectedRevision\":0,\"effectiveFrom\":\"2026-12-31\"}"));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parsePublish("{\"expectedRevision\":1}"));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parsePublish("{\"expectedRevision\":1,\"effectiveFrom\":\"31/12/2026\"}"));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> validation.parsePublish("{\"expectedRevision\":1,\"effectiveFrom\":\"2026-02-30\"}"));
  }

  static NativeLoanProduct withCurrency(NativeLoanProduct n, String currency, int digits) {
    return new NativeLoanProduct(
        n.loanProductId(),
        n.name(),
        n.shortName(),
        currency,
        digits,
        n.currencyMultiple(),
        n.startDate(),
        n.closeDate(),
        n.defaultPrincipal(),
        n.minimumPrincipal(),
        n.maximumPrincipal(),
        n.annualNominalInterestRate(),
        n.nominalInterestRatePerPeriod(),
        n.minimumNominalInterestRatePerPeriod(),
        n.maximumNominalInterestRatePerPeriod(),
        n.interestPeriodFrequency(),
        n.interestMethod(),
        n.amortizationMethod(),
        n.equalAmortization(),
        n.repaymentEvery(),
        n.repaymentFrequency(),
        n.numberOfRepayments(),
        n.minimumNumberOfRepayments(),
        n.maximumNumberOfRepayments(),
        n.graceOnPrincipalPeriods(),
        n.graceOnInterestPeriods(),
        n.graceInterestFreePeriods(),
        n.daysInMonth(),
        n.daysInYear(),
        n.loanScheduleType(),
        n.interestRecalculationEnabled(),
        n.floatingInterestRate(),
        n.nativeDownPaymentEnabled(),
        n.nativeDownPaymentPercentage(),
        n.holdGuaranteeFunds(),
        n.mandatoryGuaranteePercentage(),
        n.multipleDisbursals(),
        n.overrides(),
        n.productChargeIds());
  }
}
