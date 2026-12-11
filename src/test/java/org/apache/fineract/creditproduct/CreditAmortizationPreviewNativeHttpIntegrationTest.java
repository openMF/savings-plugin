/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;

import io.restassured.path.json.JsonPath;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pinned Fineract runtime with the packaged plugin. The schedule is quoted from the real financing
 * preview and, when native Fineract can express it, compared with the native schedule calculation
 * for the same terms. Nothing may be written: no loan, schedule, transaction or journal entry.
 */
class CreditAmortizationPreviewNativeHttpIntegrationTest extends CreditQuotationHttpTestSupport {
  static final String SCHEDULE = "/v1/credit-quotations/amortization-preview";
  static final String FINANCING = "/v1/credit-quotations/financing-preview";
  static final Map<String, Object> YEARLY_RATE =
      Map.of(
          "interestRateFrequencyType", 3,
          "interestRatePerPeriod", 20,
          "minInterestRatePerPeriod", 12,
          "maxInterestRatePerPeriod", 36);
  static final Map<String, Object> NATIVE_GRACE =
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
          "NOT_APPLICABLE");

  record Quotation(long product, long client, long taxGroup, LocalDate today) {
    Map<String, Object> financing() {
      return map(
          "loanProductId",
          product,
          "clientId",
          client,
          "currencyCode",
          "MXN",
          "quotationAmount",
          1000000,
          "downPaymentPercentage",
          10);
    }

    Map<String, Object> schedule(Object... changes) {
      var request = map("financing", financing(), "amortizationType", "PF");
      request.putAll(map(changes));
      return request;
    }
  }

  long group, renewal, tcg;

  /**
   * A native product, a published policy for it and an active client. The tax group, renewal
   * product and liquid-collateral product are shared by the quotations of one test.
   */
  Quotation quotation(String name, Map<String, ?> product, Map<String, ?> policy) {
    if (group == 0) {
      enableMxn();
      group = taxGroup();
      renewal = loanProduct("Renewal", List.of(), false);
      tcg = savingsProduct();
    }
    long commission =
        charge(
            "Comision " + name,
            5.75,
            2,
            Boolean.TRUE.equals(policy.get("fees[0].vatApplicable")) ? group : null);
    long insurance = charge("Seguro " + name, 21500, 1);
    long id = loanProduct(name, List.of(commission), true, product);
    var ids = new CreditProductPolicyFixtures.Ids(renewal, commission, insurance, group, tcg);
    call("PUT", POLICIES + "/" + id, CreditProductPolicyFixtures.request(0, ids, policy), 200);
    LocalDate today = publishOnBusinessDate(id);
    long client =
        post(
            "/v1/clients",
            dated(
                "officeId",
                1,
                "legalFormId",
                1,
                "firstname",
                "Synthetic",
                "lastname",
                name + " " + suffix,
                "active",
                true,
                "activationDate",
                today.toString()));
    return new Quotation(id, client, group, today);
  }

  @Test
  void quotesAnnualFeesAndReadsAllocationAndAccountingWithoutPosting() {
    String cost = "/v1/credit-quotations/cost-preview";
    var q =
        quotation(
            "Cost",
            Map.of(),
            Map.of(
                "vat.applyToFees", true,
                "fees[0].vatApplicable", true,
                "fees[0].vatAmountMode", "TAX_INCLUSIVE",
                "fees[1].category", "PROPERTY_INSURANCE",
                "fees[1].recurrence", "ANNUAL",
                "fees[1].annualFinancing", "CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT",
                "fees[1].allowedTreatments", List.of("DEDUCTED_FROM_DISBURSEMENT", "FINANCED")));
    String scheduleOnly =
        user("CALCULATE_CREDIT_AMORTIZATION_PREVIEW", "CALCULATE_CREDIT_FINANCING_PREVIEW");
    String costOnly = user("CALCULATE_CREDIT_COST_PREVIEW");
    String quoter =
        user(
            "CALCULATE_CREDIT_COST_PREVIEW",
            "CALCULATE_CREDIT_AMORTIZATION_PREVIEW",
            "CALCULATE_CREDIT_FINANCING_PREVIEW");
    String before = writes() + loanProductRows();
    call(scheduleOnly, "POST", cost, q.schedule(), 403);
    call(costOnly, "POST", cost, q.schedule(), 403);
    var json = decimals(call(quoter, "POST", cost, q.schedule("amortizationType", "PD"), 200));
    assertTrue(json.getBoolean("complete"));
    assertEquals(
        List.of("PENALTIES", "FEES", "INTEREST", "PRINCIPAL"),
        json.getList("accounting.allocationOrder"));
    assertTrue(json.getBoolean("accounting.allocationVerified"));
    assertFalse(json.getBoolean("accounting.requiredMappingsVerified"));
    assertFalse(json.getBoolean("accounting.executionVerified"));
    assertTrue(
        json.getList("blockers.code")
            .containsAll(
                List.of(
                    "VAT_POSTING_UNVERIFIED",
                    "ANNUAL_FEE_POSTING_UNVERIFIED",
                    "NATIVE_GL_MAPPING_UNVERIFIED:LOAN_PORTFOLIO")));
    assertAmount("21500", json.get("initialNonFinancedFees"));
    assertAmount("7137.93", json.get("vat.feeVat"));
    assertAmount("951750.00", json.get("amortization.financing.amounts.totalFinancedPrincipal"));
    assertAmount("86000", json.get("amortization.schedule.totals.otherCharges"));
    assertAmount("21500", json.get("payments[11].feeAmount"));
    assertAmount("0", json.get("payments[11].feeVat"));
    assertAmount("2538", json.get("payments[11].interestVat"));
    assertEquals(6, json.getList("amortization.financing.feeAssessments").size());
    assertEquals(before, writes() + loanProductRows());
  }

  @Test
  void financialAnalysisPinsTermsAndReturnsDatedPfAndPdCustomerCashFlows() {
    String cost = "/v1/credit-quotations/cost-preview";
    String analysis = "/v1/credit-quotations/financial-analysis";
    var q =
        quotation(
            "Yield",
            YEARLY_RATE,
            Map.of(
                "tirConvention",
                "DATED_ACTUAL_365_FIXED",
                "fees[1].defaultTreatment",
                "PAID_SEPARATELY",
                "fees[1].allowedTreatments",
                List.of("PAID_SEPARATELY")));
    long legacy = loanProduct("Legacy Cost", List.of(), false);
    String analyst =
        user(
            "CALCULATE_CREDIT_COST_PREVIEW",
            "CALCULATE_CREDIT_AMORTIZATION_PREVIEW",
            "CALCULATE_CREDIT_FINANCING_PREVIEW",
            "CALCULATE_CREDIT_FINANCIAL_ANALYSIS");
    String quoter =
        user(
            "CALCULATE_CREDIT_COST_PREVIEW",
            "CALCULATE_CREDIT_AMORTIZATION_PREVIEW",
            "CALCULATE_CREDIT_FINANCING_PREVIEW");
    String before = writes() + loanProductRows();

    for (String type : List.of("PF", "PD")) {
      var quotation = q.schedule("amortizationType", type);
      var financing = q.financing();
      financing.put("policyVersion", 1);
      quotation.put("financing", financing);
      var currentCost = decimals(call(quoter, "POST", cost, quotation, 200));
      var request =
          map("quotation", quotation, "costPreviewHash", currentCost.getString("previewHash"));
      call(quoter, "POST", analysis, request, 403);
      var result = decimals(call(analyst, "POST", analysis, request, 200));
      assertEquals("SIMULATOR_CUSTOMER_RECEIPTS_NEGATIVE", result.getString("cashFlowConvention"));
      assertTrue(result.getBoolean("cashFlowComplete"), result.getList("blockers.code").toString());
      assertFalse(result.getBoolean("financialReady"));
      assertEquals("CALCULATED", result.getString("tir.status"));
      assertEquals("METHODOLOGY_UNAPPROVED", result.getString("cat.status"));
      assertNull(result.get("cat.annualPercentage"));
      assertAmount("-878500.00", result.get("summary.initialCustomerCashFlow"));
      assertAmount("900000.00", result.get("summary.netDisbursement"));
      assertAmount("951750.00", result.get("summary.totalFinancedPrincipal"));
      assertAmount("951750.00", result.get("summary.totalRepaymentPrincipal"));
      assertAmount("51750.00", result.get("summary.totalCommissions"));
      assertEquals(61, result.getList("cashFlows").size());
      assertAmount(type.equals("PF") ? "190350.00" : "0", result.get("summary.totalGraceInterest"));
      assertAmount(
          type.equals("PF") ? "0" : "18400.50", result.get("cashFlows[1].signedNetAmount"));

      quotation.put("annualInterestRate", 21);
      var changed = call(analyst, "POST", analysis, request, 409).jsonPath();
      assertTrue(changed.getString("currentCostPreviewHash").matches("[0-9a-f]{64}"));
      financing.put("policyVersion", 2);
      assertEquals(
          1,
          call(analyst, "POST", analysis, request, 409)
              .jsonPath()
              .getLong("effectivePolicyVersion"));
      financing.put("loanProductId", legacy);
      call(analyst, "POST", analysis, request, 404);
    }
    assertEquals(before, writes() + loanProductRows());
  }

  String loanProductRows() {
    return querySingleValueInDefaultTenant(
        "SELECT md5(string_agg(row_to_json(p)::text, '|' ORDER BY p.id)) FROM m_product_loan p");
  }

  static String comparison(JsonPath p) {
    return p.getString("nativeComparison.status")
        + " "
        + p.getList("nativeComparison.reasons")
        + " "
        + p.getInt("nativeComparison.differenceCount")
        + " "
        + p.getList("nativeComparison.differences");
  }

  @Test
  void referencePfScheduleIsQuotedOnTheFinancedPrincipalAndWritesNothing() {
    assertEquals(
        "CALCULATE_CREDIT_AMORTIZATION_PREVIEW",
        querySingleValueInDefaultTenant(
            "SELECT string_agg(code, ',') FROM m_permission WHERE entity_name="
                + "'CREDIT_AMORTIZATION_PREVIEW' AND grouping='portfolio' AND"
                + " can_maker_checker=false"));
    var q = quotation("Fixed", Map.of(), Map.of());
    String quoter =
        user("CALCULATE_CREDIT_AMORTIZATION_PREVIEW", "CALCULATE_CREDIT_FINANCING_PREVIEW");
    String scheduleOnly = user("CALCULATE_CREDIT_AMORTIZATION_PREVIEW");
    String financingOnly = user("CALCULATE_CREDIT_FINANCING_PREVIEW");
    long legacy = loanProduct("Legacy", List.of(), false);
    String before = writes() + loanProductRows();

    var p = decimals(call(quoter, "POST", SCHEDULE, q.schedule(), 200));
    var financing = decimals(call(quoter, "POST", FINANCING, q.financing(), 200));
    assertEquals(financing.getString("previewHash"), p.getString("financing.previewHash"));
    assertAmount("951750", financing.get("amounts.totalFinancedPrincipal"));
    assertAmount("951750", p.get("schedule.financedPrincipal"));
    assertEquals(1, p.getInt("policy.version"));
    assertEquals(q.today().toString(), p.getString("businessDate"));
    assertEquals(60, p.getList("schedule.periods").size());
    assertEquals("APPLIED", p.getString("schedule.interestVat.status"));
    assertAmount("16", p.get("schedule.interestVat.rate"));
    assertEquals("NATIVE_TAX_GROUP:" + q.taxGroup(), p.getString("schedule.interestVat.source"));
    assertEquals("PRINCIPAL_INTEREST_AND_VAT", p.getString("schedule.installmentBasis"));
    // 12 ZERO_PAYMENT grace periods on 951,750.00: 15,862.50 accrued per period.
    assertAmount("0", p.get("schedule.periods[11].totalPayment"));
    assertAmount("190350", p.get("schedule.periods[11].deferredInterestBalance"));
    assertAmount("190350", p.get("schedule.totals.deferredInterest"));
    assertAmount("951750", p.get("schedule.totals.principal"));
    assertAmount("0", p.get("schedule.totals.finalOutstandingPrincipal"));
    assertAmount("0", p.get("schedule.totals.finalDeferredInterestBalance"));
    for (int k = 12; k < 59; k++)
      assertAmount(
          p.get("schedule.fixedInstallment").toString(),
          p.get("schedule.periods[" + k + "].totalPayment"));
    assertEquals("NOT_EQUIVALENT", p.getString("nativeComparison.status"), () -> comparison(p));
    assertEquals(
        List.of("PF_LEVEL_INSTALLMENT_INCLUDES_VAT", "DEFERRED_INTEREST_DISTRIBUTION_NOT_NATIVE"),
        p.getList("nativeComparison.reasons"));
    assertEquals(
        List.of(true, false, false),
        p.getList("capabilities.satisfied"),
        () -> p.getList("capabilities").toString());
    assertEquals(
        List.of("QUOTATION_SUPPORTED", "NATIVE_SCHEDULE_VERIFIED", "FINANCIAL_EXECUTION_SUPPORTED"),
        p.getList("capabilities.capability"));
    List<String> blockers = p.getList("blockers.code");
    assertTrue(blockers.contains("NATIVE_SCHEDULE_NOT_EQUIVALENT"), blockers::toString);
    assertTrue(blockers.contains("SIMULATOR_PARITY_NOT_APPROVED"), blockers::toString);
    assertTrue(
        p.getList("financing.blockers.code").contains("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"));
    assertEquals(
        p.getString("previewHash"),
        decimals(call(quoter, "POST", SCHEDULE, q.schedule(), 200)).getString("previewHash"));

    // The client's financing must still be current; stale or changed inputs are refused.
    call(
        quoter,
        "POST",
        SCHEDULE,
        q.schedule("financingPreviewHash", financing.getString("previewHash")),
        200);
    var changed =
        call(quoter, "POST", SCHEDULE, q.schedule("financingPreviewHash", "0".repeat(64)), 409)
            .jsonPath();
    assertEquals(
        financing.getString("previewHash"), changed.getString("currentFinancingPreviewHash"));
    var staleFinancing = new HashMap<>(q.financing());
    staleFinancing.put("policyVersion", 2);
    assertEquals(
        1,
        call(quoter, "POST", SCHEDULE, q.schedule("financing", staleFinancing), 409)
            .jsonPath()
            .getInt("effectivePolicyVersion"));
    var otherCurrency = new HashMap<>(q.financing());
    otherCurrency.put("currencyCode", "USD");
    assertEquals(
        "financing.currencyCode",
        call(quoter, "POST", SCHEDULE, q.schedule("financing", otherCurrency), 400)
            .jsonPath()
            .getString("errors[0].parameterName"));
    for (Object[] invalid :
        List.of(
            new Object[] {"amortizationType", "PX"},
            new Object[] {"deferredInterestTreatment", "CAPITALIZE"},
            new Object[] {"principalGracePeriods", 6},
            new Object[] {"annualInterestRate", 40},
            new Object[] {"fixedInstallment", 1}))
      assertEquals(
          invalid[0],
          call(quoter, "POST", SCHEDULE, q.schedule(invalid), 400)
              .jsonPath()
              .getString("errors[0].parameterName"));
    var unknownClient = new HashMap<>(q.financing());
    unknownClient.put("clientId", q.client() + 100000);
    call(quoter, "POST", SCHEDULE, q.schedule("financing", unknownClient), 404);
    var noPolicy = new HashMap<>(q.financing());
    noPolicy.put("loanProductId", legacy);
    call(quoter, "POST", SCHEDULE, q.schedule("financing", noPolicy), 404);

    call(scheduleOnly, "POST", SCHEDULE, q.schedule(), 403);
    call(financingOnly, "POST", SCHEDULE, q.schedule(), 403);
    call(null, "POST", SCHEDULE, q.schedule(), 401);
    // The financing preview and the read-only credit-application workflow are untouched.
    call(financingOnly, "POST", FINANCING, q.financing(), 200);
    call("GET", "/v2/credit-applications", null, 200);

    assertEquals(before, writes() + loanProductRows());
  }

  @Test
  void nativelyExpressibleSchedulesAreComparedWithTheNativeCalculation() {
    var yearly = quotation("Yearly", YEARLY_RATE, NATIVE_GRACE);
    var monthly = quotation("Monthly", Map.of(), NATIVE_GRACE);
    var collect =
        quotation(
            "Collect",
            YEARLY_RATE,
            Map.of(
                "vat.applyToInterest", false,
                "vat.applyToFees", true,
                "gracePolicies[0].deferredInterestTreatment", "COLLECT_AT_FIRST_INSTALLMENT"));
    var waive =
        quotation(
            "Waive",
            YEARLY_RATE,
            Map.of(
                "vat.applyToInterest", false,
                "vat.applyToFees", true,
                "gracePolicies[0].deferredInterestTreatment", "WAIVE"));
    String before = writes() + loanProductRows();

    var p = decimals(call("POST", SCHEDULE, yearly.schedule(), 200));
    assertEquals("NOT_APPLICABLE", p.getString("schedule.interestVat.status"));
    assertEquals("PRINCIPAL_AND_INTEREST", p.getString("schedule.installmentBasis"));
    assertAmount("15862.5", p.get("schedule.periods[0].interest"));
    assertAmount("0", p.get("schedule.periods[0].principal"));
    assertEquals("MATCHED", p.getString("nativeComparison.status"), () -> comparison(p));
    assertEquals(60, p.getInt("nativeComparison.comparedPeriods"));
    assertEquals(List.of(), p.getList("nativeComparison.reasons"));
    assertEquals(List.of(true, true, false), p.getList("capabilities.satisfied"));
    assertTrue(
        p.getList("capabilities[2].reasons")
            .contains("QUOTATION_PREVIEW_DOES_NOT_AUTHORIZE_ORIGINATION"));

    // A monthly native rate holds 20/12 only to six decimals, so native interest drifts by cents.
    var m = decimals(call("POST", SCHEDULE, monthly.schedule(), 200));
    assertEquals("MISMATCHED", m.getString("nativeComparison.status"), () -> comparison(m));
    assertEquals(
        List.of("NATIVE_RATE_PER_PERIOD_ROUNDED:1.666667"), m.getList("nativeComparison.reasons"));
    List<Map<String, String>> drift = m.getList("nativeComparison.differences");
    assertFalse(drift.isEmpty());
    for (var d : drift) {
      assertTrue(List.of("principal", "interest").contains(d.get("field")), d::toString);
      assertTrue(
          new BigDecimal(d.get("quoted"))
                  .subtract(new BigDecimal(d.get("nativeValue")))
                  .abs()
                  .compareTo(new BigDecimal("0.01"))
              <= 0,
          d::toString);
    }
    assertFalse(m.getBoolean("capabilities[1].satisfied"));
    assertTrue(m.getList("blockers.code").contains("NATIVE_SCHEDULE_MISMATCH"));

    // Native folds collected grace interest into the first EMI; PF adds it on top.
    var c = decimals(call("POST", SCHEDULE, collect.schedule(), 200));
    assertEquals("NOT_EQUIVALENT", c.getString("nativeComparison.status"), () -> comparison(c));
    assertEquals(
        List.of("PF_DEFERRED_INTEREST_OUTSIDE_NATIVE_EMI"), c.getList("nativeComparison.reasons"));
    assertAmount("190350", c.get("schedule.periods[12].deferredInterest"));

    // Waived grace interest is native interest-free grace.
    var w = decimals(call("POST", SCHEDULE, waive.schedule(), 200));
    assertEquals("MATCHED", w.getString("nativeComparison.status"), () -> comparison(w));
    assertAmount("190350", w.get("schedule.totals.waivedInterest"));
    assertEquals(List.of(true, true, false), w.getList("capabilities.satisfied"));

    assertEquals(before, writes() + loanProductRows());
  }

  @Test
  void decreasingPaymentsAreComparedWithNativeEqualPrincipal() {
    var yearly = quotation("Decreasing", YEARLY_RATE, Map.of());
    var monthly = quotation("Monthly PD", Map.of(), Map.of());
    String quoter =
        user("CALCULATE_CREDIT_AMORTIZATION_PREVIEW", "CALCULATE_CREDIT_FINANCING_PREVIEW");
    String before = writes() + loanProductRows();

    var p =
        decimals(call(quoter, "POST", SCHEDULE, yearly.schedule("amortizationType", "PD"), 200));
    var mode = java.math.RoundingMode.valueOf(p.getString("roundingMode"));
    var portion = new BigDecimal("951750.00").divide(BigDecimal.valueOf(48), 2, mode);
    assertEquals("PD", p.getString("schedule.terms.amortizationType"));
    assertEquals("INTEREST_ONLY", p.getString("schedule.terms.graceMode"));
    assertNull(p.get("schedule.levelInstallment"));
    assertAmount(portion.toPlainString(), p.get("schedule.principalInstallment"));
    for (int k = 0; k < 12; k++) {
      assertAmount("0", p.get("schedule.periods[" + k + "].principal"));
      assertAmount("15862.5", p.get("schedule.periods[" + k + "].interest"));
      assertAmount("2538", p.get("schedule.periods[" + k + "].interestVat"));
      assertAmount("18400.5", p.get("schedule.periods[" + k + "].totalPayment"));
    }
    assertAmount(portion.toPlainString(), p.get("schedule.periods[12].principal"));
    assertAmount("0", p.get("schedule.totals.deferredInterest"));
    assertAmount("951750", p.get("schedule.totals.principal"));
    assertAmount("0", p.get("schedule.totals.finalOutstandingPrincipal"));
    // VAT is outside native principal and interest, so the PD schedule is still comparable.
    assertEquals("MATCHED", p.getString("nativeComparison.status"), () -> comparison(p));
    assertEquals(0, p.getInt("nativeComparison.nativeAmortizationMethod"));
    assertEquals(60, p.getInt("nativeComparison.comparedPeriods"));
    assertEquals(List.of(true, true, false), p.getList("capabilities.satisfied"));
    List<String> execution = p.getList("capabilities[2].reasons");
    assertTrue(execution.contains("VAT_ON_INTEREST_NOT_NATIVE"), execution::toString);
    assertTrue(execution.contains("QUOTATION_PREVIEW_DOES_NOT_AUTHORIZE_ORIGINATION"));

    var m =
        decimals(call(quoter, "POST", SCHEDULE, monthly.schedule("amortizationType", "PD"), 200));
    assertEquals(
        List.of("NATIVE_RATE_PER_PERIOD_ROUNDED:1.666667"), m.getList("nativeComparison.reasons"));
    List<Map<String, String>> drift = m.getList("nativeComparison.differences");
    for (var d : drift) {
      assertEquals("interest", d.get("field"), d::toString);
      assertTrue(
          new BigDecimal(d.get("quoted"))
                  .subtract(new BigDecimal(d.get("nativeValue")))
                  .abs()
                  .compareTo(new BigDecimal("0.01"))
              <= 0,
          d::toString);
    }
    // Equal principal portions agree; only interest moves by a cent where the rate rounds.
    assertEquals("MISMATCHED", m.getString("nativeComparison.status"), () -> comparison(m));
    assertFalse(drift.isEmpty());
    assertTrue(m.getList("blockers.code").contains("NATIVE_SCHEDULE_MISMATCH"));

    // PF and PD of the same quotation share the financing and differ only in the schedule.
    var pf = decimals(call(quoter, "POST", SCHEDULE, yearly.schedule(), 200));
    assertEquals(p.getString("financing.previewHash"), pf.getString("financing.previewHash"));
    assertNotEquals(p.getString("previewHash"), pf.getString("previewHash"));
    assertEquals(before, writes() + loanProductRows());
  }
}
