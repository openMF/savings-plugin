/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewFixtures.policy;
import static org.apache.fineract.creditproduct.CreditAmortizationPreviewFixtures.request;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Request;
import org.apache.fineract.creditproduct.CreditProductPolicyData.AmortizationType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DayCountConvention;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GraceMode;
import org.apache.fineract.creditproduct.CreditProductPolicyData.GracePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.InterestRatePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.RepaymentFrequency;
import org.apache.fineract.creditproduct.CreditProductPolicyData.TermPolicy;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class CreditAmortizationTermsTest {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 9);
  static final Policy REFERENCE = CreditProductPolicyFixtures.policy();

  static Map<String, Object> changes(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  static String rejected(Request r, Policy p) {
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> CreditAmortizationTerms.resolve(r, p, TODAY));
    return failure.getErrors().getFirst().getParameterName();
  }

  static String rejected(Map<String, ?> request) {
    return rejected(request(request), REFERENCE);
  }

  @Test
  void policyDefaultsResolveTheReferenceSchedule() {
    var t = CreditAmortizationTerms.resolve(request(Map.of()), REFERENCE, TODAY);
    assertEquals(AmortizationType.PF, t.amortizationType());
    assertEquals(DayCountConvention.THIRTY_360, t.dayCountConvention());
    assertEquals(0, new BigDecimal("20").compareTo(t.annualInterestRate()));
    assertEquals(60, t.numberOfRepayments());
    assertEquals(1, t.repaymentEvery());
    assertEquals(RepaymentFrequency.MONTHS, t.repaymentFrequency());
    assertEquals(GraceMode.ZERO_PAYMENT, t.graceMode());
    assertEquals(12, t.principalGracePeriods());
    assertEquals(DeferredInterestTreatment.DISTRIBUTE_EVENLY, t.deferredInterestTreatment());
    assertEquals(TODAY, t.expectedDisbursementDate());
    assertEquals(LocalDate.of(2027, 1, 9), t.firstRepaymentDate());
    assertEquals(LocalDate.of(2031, 12, 9), t.maturityDate());
  }

  @Test
  void requestValuesSelectWithinThePolicyBounds() {
    var t =
        CreditAmortizationTerms.resolve(
            request(
                changes(
                    "annualInterestRate", 24.5,
                    "numberOfRepayments", 48,
                    "repaymentEvery", 1,
                    "repaymentFrequency", "MONTHS",
                    "principalGracePeriods", 12,
                    "graceMode", "ZERO_PAYMENT",
                    "deferredInterestTreatment", "DISTRIBUTE_EVENLY",
                    "expectedDisbursementDate", "2027-01-15",
                    "firstRepaymentDate", "2027-02-28")),
            REFERENCE,
            TODAY);
    assertEquals(0, new BigDecimal("24.5").compareTo(t.annualInterestRate()));
    assertEquals(48, t.numberOfRepayments());
    assertEquals(LocalDate.of(2027, 1, 15), t.expectedDisbursementDate());
    assertEquals(LocalDate.of(2031, 1, 28), t.maturityDate());
  }

  @Test
  void decreasingPaymentsUseThePdGracePolicy() {
    var t =
        CreditAmortizationTerms.resolve(
            request(Map.of("amortizationType", "PD")), REFERENCE, TODAY);
    assertEquals(AmortizationType.PD, t.amortizationType());
    assertEquals(GraceMode.INTEREST_ONLY, t.graceMode());
    assertEquals(12, t.principalGracePeriods());
    assertEquals(DeferredInterestTreatment.NOT_APPLICABLE, t.deferredInterestTreatment());
    assertEquals(
        "graceMode", rejected(changes("amortizationType", "PD", "graceMode", "ZERO_PAYMENT")));
    assertEquals(
        "deferredInterestTreatment",
        rejected(changes("amortizationType", "PD", "deferredInterestTreatment", "CAPITALIZE")));
  }

  @Test
  void decreasingPaymentsNeverDeferGraceInterest() {
    var deferring =
        policy(
            Map.of(
                "gracePolicies[1].graceMode", "ZERO_PAYMENT",
                "gracePolicies[1].interestPaymentGracePeriods", 12,
                "gracePolicies[1].deferredInterestTreatment", "COLLECT_AT_FIRST_INSTALLMENT"));
    assertEquals(
        "policy.gracePolicies", rejected(request(Map.of("amortizationType", "PD")), deferring));
    assertEquals(
        AmortizationType.PF,
        CreditAmortizationTerms.resolve(request(Map.of()), deferring, TODAY).amortizationType());
  }

  @Test
  void onlyPolicyAllowedTypesCanBeSelected() {
    // Publication requires selection whenever both types are offered; a stored version without it
    // still never lets a request pick the other type.
    var o = REFERENCE.accountOverrides();
    var pdDefault =
        copy(
            REFERENCE,
            REFERENCE.supportedAmortizationTypes(),
            AmortizationType.PD,
            new CreditProductPolicyData.AccountOverrides(
                false,
                o.interestRateOverridable(),
                o.numberOfRepaymentsOverridable(),
                o.principalGraceOverridable(),
                o.downPaymentOverridable()),
            REFERENCE.interestRate(),
            REFERENCE.term(),
            REFERENCE.gracePolicies());
    assertEquals("amortizationType", rejected(request(Map.of()), pdDefault));
    var pfOnly = withTypes(REFERENCE, List.of(AmortizationType.PF));
    assertEquals("amortizationType", rejected(request(Map.of("amortizationType", "PD")), pfOnly));
  }

  @Test
  void ratesOutsideThePolicyOrAFixedRateAreRejected() {
    assertEquals("annualInterestRate", rejected(Map.of("annualInterestRate", 11.99)));
    assertEquals("annualInterestRate", rejected(Map.of("annualInterestRate", 36.01)));
    var fixed =
        policy(
            Map.of(
                "accountOverrides.interestRateOverridable", false,
                "interestRate.minimumAnnualRate", 20,
                "interestRate.maximumAnnualRate", 20));
    assertEquals("annualInterestRate", rejected(request(Map.of("annualInterestRate", 24)), fixed));
    assertNotNull(
        CreditAmortizationTerms.resolve(request(Map.of("annualInterestRate", 20)), fixed, TODAY));
    var flat =
        withRate(
            REFERENCE,
            new InterestRatePolicy(
                REFERENCE.interestRate().defaultAnnualRate(),
                REFERENCE.interestRate().minimumAnnualRate(),
                REFERENCE.interestRate().maximumAnnualRate(),
                CreditProductPolicyData.InterestMethod.FLAT,
                DayCountConvention.THIRTY_360));
    assertEquals("policy.interestRate.interestMethod", rejected(request(Map.of()), flat));
  }

  @Test
  void termsOutsideThePolicyAreRejected() {
    assertEquals("numberOfRepayments", rejected(Map.of("numberOfRepayments", 23)));
    assertEquals("numberOfRepayments", rejected(Map.of("numberOfRepayments", 85)));
    var fixed =
        policy(
            Map.of(
                "accountOverrides.numberOfRepaymentsOverridable", false,
                "term.minimumNumberOfRepayments", 60,
                "term.maximumNumberOfRepayments", 60));
    assertEquals("numberOfRepayments", rejected(request(Map.of("numberOfRepayments", 48)), fixed));
    assertEquals("repaymentEvery", rejected(Map.of("repaymentEvery", 2)));
    assertEquals("repaymentFrequency", rejected(Map.of("repaymentFrequency", "WEEKS")));
    var weekly = withTerm(REFERENCE, new TermPolicy(60, 24, 84, 1, RepaymentFrequency.WEEKS));
    assertEquals("policy.term.repaymentFrequency", rejected(request(Map.of()), weekly));
  }

  @Test
  void graceMustFollowThePolicyAndLeaveAmortizingInstallments() {
    assertEquals("principalGracePeriods", rejected(Map.of("principalGracePeriods", 6)));
    var overridable =
        policy(
            Map.of(
                "accountOverrides.principalGraceOverridable",
                true,
                "gracePolicies[0].maximumPrincipalGracePeriods",
                18));
    assertEquals(
        "principalGracePeriods",
        rejected(request(Map.of("principalGracePeriods", 19)), overridable));
    var six =
        CreditAmortizationTerms.resolve(
            request(Map.of("principalGracePeriods", 6)), overridable, TODAY);
    assertEquals(6, six.principalGracePeriods());
    assertEquals(GraceMode.ZERO_PAYMENT, six.graceMode());
    var none =
        CreditAmortizationTerms.resolve(
            request(Map.of("principalGracePeriods", 0)), overridable, TODAY);
    assertEquals(GraceMode.NONE, none.graceMode());
    assertEquals(DeferredInterestTreatment.NOT_APPLICABLE, none.deferredInterestTreatment());
    // A stored policy whose grace reaches the term (publication now prevents it) is still refused.
    var unbounded =
        withGrace(
            REFERENCE,
            new GracePolicy(
                AmortizationType.PF,
                GraceMode.ZERO_PAYMENT,
                60,
                60,
                60,
                DeferredInterestTreatment.DISTRIBUTE_EVENLY));
    assertEquals("principalGracePeriods", rejected(request(Map.of()), unbounded));
  }

  @Test
  void graceBehaviourCannotBeChangedAndCapitalizationNeedsThePolicy() {
    assertEquals("graceMode", rejected(Map.of("graceMode", "INTEREST_ONLY")));
    assertEquals("graceMode", rejected(Map.of("graceMode", "NONE")));
    for (String treatment :
        List.of("CAPITALIZE", "WAIVE", "COLLECT_AT_FIRST_INSTALLMENT", "NOT_APPLICABLE"))
      assertEquals(
          "deferredInterestTreatment",
          rejected(Map.of("deferredInterestTreatment", treatment)),
          treatment);
    var capitalize = policy(Map.of("gracePolicies[0].deferredInterestTreatment", "CAPITALIZE"));
    assertEquals(
        DeferredInterestTreatment.CAPITALIZE,
        CreditAmortizationTerms.resolve(request(Map.of()), capitalize, TODAY)
            .deferredInterestTreatment());
    var interestOnly =
        policy(
            Map.of(
                "gracePolicies[0].graceMode", "INTEREST_ONLY",
                "gracePolicies[0].interestPaymentGracePeriods", 0,
                "gracePolicies[0].deferredInterestTreatment", "NOT_APPLICABLE"));
    var t = CreditAmortizationTerms.resolve(request(Map.of()), interestOnly, TODAY);
    assertEquals(GraceMode.INTEREST_ONLY, t.graceMode());
    assertEquals(DeferredInterestTreatment.NOT_APPLICABLE, t.deferredInterestTreatment());
    assertEquals(
        "deferredInterestTreatment",
        rejected(request(Map.of("deferredInterestTreatment", "CAPITALIZE")), interestOnly));
  }

  @Test
  void disbursementAndFirstRepaymentDatesAreBounded() {
    assertEquals(
        "expectedDisbursementDate", rejected(Map.of("expectedDisbursementDate", "2026-12-08")));
    assertEquals(
        "expectedDisbursementDate", rejected(Map.of("expectedDisbursementDate", "2027-12-10")));
    assertNotNull(
        CreditAmortizationTerms.resolve(
            request(Map.of("expectedDisbursementDate", "2027-12-09")), REFERENCE, TODAY));
    assertEquals("firstRepaymentDate", rejected(Map.of("firstRepaymentDate", "2026-12-09")));
    assertEquals("firstRepaymentDate", rejected(Map.of("firstRepaymentDate", "2027-02-10")));
    var broken =
        CreditAmortizationTerms.resolve(
            request(Map.of("firstRepaymentDate", "2027-02-09")), REFERENCE, TODAY);
    assertEquals(LocalDate.of(2032, 1, 9), broken.maturityDate());
  }

  @Test
  void dueDatesNeverDriftFromTheFirstRepaymentDay() {
    var first = LocalDate.of(2027, 1, 31);
    assertEquals(LocalDate.of(2027, 2, 28), CreditAmortizationTerms.dueDate(first, 1, 2));
    assertEquals(LocalDate.of(2027, 3, 31), CreditAmortizationTerms.dueDate(first, 1, 3));
    assertEquals(LocalDate.of(2028, 2, 29), CreditAmortizationTerms.dueDate(first, 1, 14));
    assertEquals(LocalDate.of(2027, 7, 31), CreditAmortizationTerms.dueDate(first, 3, 3));
  }

  static Policy copy(
      Policy p,
      List<AmortizationType> types,
      InterestRatePolicy rate,
      TermPolicy term,
      List<GracePolicy> grace) {
    return copy(p, types, p.defaultAmortizationType(), p.accountOverrides(), rate, term, grace);
  }

  static Policy copy(
      Policy p,
      List<AmortizationType> types,
      AmortizationType defaultType,
      CreditProductPolicyData.AccountOverrides overrides,
      InterestRatePolicy rate,
      TermPolicy term,
      List<GracePolicy> grace) {
    return new Policy(
        p.productCode(),
        p.displayName(),
        p.applicability(),
        p.targetCustomerTypes(),
        p.currencyCode(),
        types,
        defaultType,
        rate,
        term,
        grace,
        p.downPayment(),
        p.renewal(),
        p.fees(),
        p.vat(),
        p.collateral(),
        p.bonuses(),
        overrides);
  }

  static Policy withTypes(Policy p, List<AmortizationType> types) {
    return copy(p, types, p.interestRate(), p.term(), p.gracePolicies());
  }

  static Policy withRate(Policy p, InterestRatePolicy rate) {
    return copy(p, p.supportedAmortizationTypes(), rate, p.term(), p.gracePolicies());
  }

  static Policy withTerm(Policy p, TermPolicy term) {
    return copy(p, p.supportedAmortizationTypes(), p.interestRate(), term, p.gracePolicies());
  }

  static Policy withGrace(Policy p, GracePolicy pf) {
    return copy(
        p,
        p.supportedAmortizationTypes(),
        p.interestRate(),
        p.term(),
        List.of(pf, p.gracePolicies().get(1)));
  }
}
