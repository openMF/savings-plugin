/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.path.json.JsonPath;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

/**
 * Pinned Fineract runtime with the packaged plugin: a real renewal loan and liquid-collateral
 * savings account are created through native APIs, and the preview must report exactly the native
 * payoff and available balance without writing anything.
 */
class CreditFinancingPreviewNativeHttpIntegrationTest extends SavingsIntegrationTestBase {
  static final String PREVIEW = "/v1/credit-quotations/financing-preview";
  static final String POLICIES = "/v1/credit-product-policies";
  static final String PASSWORD = "CreditPolicy#123456";
  static final String DATE_FORMAT = "yyyy-MM-dd";
  final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  final AtomicInteger users = new AtomicInteger();

  Response call(String user, String method, String path, Object body, int expected) {
    var spec =
        user == null
            ? SavingsTestUtils.requestSpec(getFineractPort())
            : SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), user, user.equals("mifos") ? "password" : PASSWORD);
    if (body != null) spec.body(body instanceof String s ? s : CreditProductJson.JSON.toJson(body));
    var response = given(spec).request(method, SavingsTestUtils.CONTEXT_PATH + "/api" + path);
    assertEquals(
        expected, response.statusCode(), () -> method + " " + path + " " + response.asString());
    return response;
  }

  Response call(String method, String path, Object body, int expected) {
    return call("mifos", method, path, body, expected);
  }

  long post(String path, Object body) {
    return call("POST", path, body, 200).jsonPath().getLong("resourceId");
  }

  static JsonPath decimals(Response response) {
    return response.jsonPath(
        JsonPathConfig.jsonPathConfig()
            .numberReturnType(JsonPathConfig.NumberReturnType.BIG_DECIMAL));
  }

  static void assertAmount(String expected, Object actual) {
    assertNotNull(actual);
    assertEquals(0, new BigDecimal(expected).compareTo((BigDecimal) actual), () -> "was " + actual);
  }

  static Map<String, Object> map(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    return map;
  }

  static Map<String, Object> dated(Object... pairs) {
    var map = map(pairs);
    map.put("dateFormat", DATE_FORMAT);
    map.put("locale", "en");
    return map;
  }

  void enableMxn() {
    List<String> codes =
        new ArrayList<>(
            call("GET", "/v1/currencies", null, 200)
                .jsonPath()
                .getList("selectedCurrencyOptions.code"));
    if (!codes.contains("MXN")) {
      codes.add("MXN");
      call("PUT", "/v1/currencies", Map.of("currencies", codes), 200);
    }
  }

  long loanProduct(String name, List<Long> charges, boolean holdGuaranteeFunds) {
    var product =
        map(
            "name", name + " " + suffix,
            "shortName", name.substring(0, 1) + suffix.substring(0, 3),
            "currencyCode", "MXN",
            "digitsAfterDecimal", 2,
            "inMultiplesOf", 1,
            "principal", 950000,
            "minPrincipal", 10000,
            "maxPrincipal", 5000000,
            "numberOfRepayments", 60,
            "minNumberOfRepayments", 24,
            "maxNumberOfRepayments", 84,
            "repaymentEvery", 1,
            "repaymentFrequencyType", 2,
            "interestRatePerPeriod", 1.666667,
            "minInterestRatePerPeriod", 1,
            "maxInterestRatePerPeriod", 3,
            "interestRateFrequencyType", 2,
            "amortizationType", 1,
            "interestType", 0,
            "interestCalculationPeriodType", 1,
            "transactionProcessingStrategyCode", "mifos-standard-strategy",
            "accountingRule", 1,
            "daysInMonthType", 30,
            "daysInYearType", 360,
            "isInterestRecalculationEnabled", false,
            "graceOnPrincipalPayment", 12,
            "graceOnInterestPayment", 12,
            "holdGuaranteeFunds", holdGuaranteeFunds,
            "locale", "en");
    if (holdGuaranteeFunds) {
      product.put("mandatoryGuarantee", 10);
      product.put("minimumGuaranteeFromOwnFunds", 10);
      product.put("minimumGuaranteeFromGuarantor", 0);
    }
    product.put(
        "allowAttributeOverrides",
        map(
            "amortizationType", true,
            "interestType", true,
            "transactionProcessingStrategyCode", true,
            "interestCalculationPeriodType", true,
            "inArrearsTolerance", true,
            "repaymentEvery", true,
            "graceOnPrincipalAndInterestPayment", true,
            "graceOnArrearsAgeing", true));
    product.put("charges", charges.stream().map(id -> Map.of("id", id)).toList());
    return post("/v1/loanproducts", product);
  }

  long charge(String name, double amount, int calculation) {
    var charge =
        map(
            "name",
            name + " " + suffix,
            "currencyCode",
            "MXN",
            "amount",
            amount,
            "chargeAppliesTo",
            1,
            "chargeTimeType",
            1,
            "chargeCalculationType",
            calculation,
            "chargePaymentMode",
            0,
            "active",
            true,
            "penalty",
            false,
            "locale",
            "en");
    return post("/v1/charges", charge);
  }

  long taxGroup() {
    long liability =
        post(
            "/v1/glaccounts",
            map(
                "name",
                "CFP IVA " + suffix,
                "glCode",
                "cfp" + suffix,
                "type",
                2,
                "usage",
                1,
                "manualEntriesAllowed",
                true));
    long tax =
        post(
            "/v1/taxes/component",
            map(
                "name",
                "IVA " + suffix,
                "percentage",
                16,
                "creditAccountType",
                2,
                "creditAccountId",
                liability,
                "startDate",
                "2026-01-01",
                "dateFormat",
                DATE_FORMAT,
                "locale",
                "en"));
    return post(
        "/v1/taxes/group",
        map(
            "name",
            "IVA group " + suffix,
            "dateFormat",
            DATE_FORMAT,
            "locale",
            "en",
            "taxComponents",
            List.of(Map.of("taxComponentId", tax, "startDate", "2026-01-01"))));
  }

  long savingsProduct() {
    return post(
        "/v1/savingsproducts",
        map(
            "name", "TCG " + suffix,
            "shortName", "T" + suffix.substring(0, 3),
            "currencyCode", "MXN",
            "digitsAfterDecimal", 2,
            "inMultiplesOf", 1,
            "nominalAnnualInterestRate", 0,
            "interestCompoundingPeriodType", 1,
            "interestPostingPeriodType", 4,
            "interestCalculationType", 1,
            "interestCalculationDaysInYearType", 365,
            "accountingRule", 1,
            "locale", "en"));
  }

  String user(String... permissions) {
    int n = users.incrementAndGet();
    long role = post("/v1/roles", Map.of("name", "CFP " + suffix + n, "description", "WEB-1555"));
    var granted = new HashMap<String, Boolean>();
    for (String p : permissions) granted.put(p, true);
    if (!granted.isEmpty())
      call("PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted), 200);
    String username = "cfp" + suffix + n;
    post(
        "/v1/users",
        map(
            "username",
            username,
            "firstname",
            "Synthetic",
            "lastname",
            "Quotation",
            "email",
            username + "@example.test",
            "officeId",
            1,
            "roles",
            List.of(role),
            "password",
            PASSWORD,
            "repeatPassword",
            PASSWORD,
            "sendPasswordToEmail",
            false));
    return username;
  }

  /**
   * Publishes the policy effective on the tenant's business date. Publication rejects past dates,
   * so the first accepted candidate around the UTC date is the tenant's business date, whatever
   * time zone the tenant uses.
   */
  LocalDate publishOnBusinessDate(long product) {
    LocalDate utc = LocalDate.now(ZoneOffset.UTC);
    for (LocalDate candidate : List.of(utc.minusDays(1), utc, utc.plusDays(1))) {
      var spec = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
      spec.body(
          CreditProductJson.JSON.toJson(
              Map.of("expectedRevision", 1, "effectiveFrom", candidate.toString())));
      var response =
          given(spec)
              .post(SavingsTestUtils.CONTEXT_PATH + "/api" + POLICIES + "/" + product + "/publish");
      if (response.statusCode() == 200) {
        assertEquals("EFFECTIVE", response.jsonPath().getString("status"), response::asString);
        return candidate;
      }
      assertEquals(400, response.statusCode(), response::asString);
    }
    throw new AssertionError("The tenant business date is not within a day of the UTC date.");
  }

  String writes() {
    return querySingleValueInDefaultTenant(
        "SELECT (SELECT count(*) FROM m_loan) || '/' || (SELECT count(*) FROM m_loan_transaction)"
            + " || '/' || (SELECT count(*) FROM m_loan_charge) || '/' || (SELECT count(*) FROM"
            + " m_savings_account) || '/' || (SELECT count(*) FROM m_savings_account_transaction)"
            + " || '/' || (SELECT count(*) FROM m_deposit_account_on_hold_transaction) || '/' ||"
            + " (SELECT count(*) FROM acc_gl_journal_entry) || '/' || (SELECT count(*) FROM"
            + " m_portfolio_command_source) || '/' || (SELECT count(*) FROM"
            + " m_credit_product_policy_version) || '/' || (SELECT count(*) FROM"
            + " m_credit_product_policy_audit) || '/' || (SELECT md5(string_agg(row_to_json(l)::text,"
            + " '|' ORDER BY l.id)) FROM m_loan l) || '/' || (SELECT"
            + " md5(string_agg(row_to_json(s)::text, '|' ORDER BY s.id)) FROM m_savings_account s)");
  }

  @Test
  void previewUsesNativePayoffAndBalanceAndWritesNothing() {
    assertEquals(
        "CALCULATE_CREDIT_FINANCING_PREVIEW",
        querySingleValueInDefaultTenant(
            "SELECT string_agg(code, ',') FROM m_permission WHERE entity_name="
                + "'CREDIT_FINANCING_PREVIEW' AND grouping='portfolio' AND can_maker_checker=false"));

    enableMxn();
    long group = taxGroup();
    long commission = charge("Comision apertura", 5.75, 2);
    long insurance = charge("Seguro vida", 21500, 1);
    long renewalProduct = loanProduct("Renewal", List.of(), false);
    long product = loanProduct("CSAF", List.of(commission), true);
    long tcgProduct = savingsProduct();
    var ids =
        new CreditProductPolicyFixtures.Ids(
            renewalProduct, commission, insurance, group, tcgProduct);
    call(
        "PUT",
        POLICIES + "/" + product,
        CreditProductPolicyFixtures.request(0, ids, Map.of()),
        200);
    LocalDate today = publishOnBusinessDate(product);
    String date = today.toString();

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
                "Borrower " + suffix,
                "active",
                true,
                "activationDate",
                date));
    long loan =
        post(
            "/v1/loans",
            dated(
                "clientId", client,
                "productId", renewalProduct,
                "loanType", "individual",
                "principal", 200000,
                "loanTermFrequency", 24,
                "loanTermFrequencyType", 2,
                "numberOfRepayments", 24,
                "graceOnPrincipalPayment", 0,
                "graceOnInterestPayment", 0,
                "repaymentEvery", 1,
                "repaymentFrequencyType", 2,
                "interestRatePerPeriod", 1.666667,
                "amortizationType", 1,
                "interestType", 0,
                "interestCalculationPeriodType", 1,
                "transactionProcessingStrategyCode", "mifos-standard-strategy",
                "expectedDisbursementDate", date,
                "submittedOnDate", date));
    call("POST", "/v1/loans/" + loan + "?command=approve", dated("approvedOnDate", date), 200);
    call(
        "POST",
        "/v1/loans/" + loan + "?command=disburse",
        dated("actualDisbursementDate", date, "transactionAmount", 200000),
        200);
    long paymentType =
        post(
            "/v1/paymenttypes",
            map(
                "name",
                "Cash " + suffix,
                "description",
                "WEB-1555",
                "isCashPayment",
                true,
                "position",
                1));
    long tcg =
        post(
            "/v1/savingsaccounts",
            dated("clientId", client, "productId", tcgProduct, "submittedOnDate", date));
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "?command=approve",
        dated("approvedOnDate", date),
        200);
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "?command=activate",
        dated("activatedOnDate", date),
        200);
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "/transactions?command=deposit",
        dated("transactionDate", date, "transactionAmount", 100000, "paymentTypeId", paymentType),
        200);

    var request =
        map(
            "loanProductId",
            product,
            "clientId",
            client,
            "currencyCode",
            "MXN",
            "policyVersion",
            1,
            "quotationAmount",
            1000000,
            "downPaymentPercentage",
            10,
            "renewalLoanId",
            loan,
            "collateralSavingsAccountIds",
            List.of(tcg),
            "referenceAmountToDisburse",
            950000);
    String quoter = user("CALCULATE_CREDIT_FINANCING_PREVIEW", "READ_LOAN", "READ_SAVINGSACCOUNT");
    String calculator = user("CALCULATE_CREDIT_FINANCING_PREVIEW");
    String reader = user("READ_LOAN", "READ_SAVINGSACCOUNT");
    String before = writes();

    var response = call(quoter, "POST", PREVIEW, request, 200);
    var preview = decimals(response);
    // The payoff is compared with the native template on the same date the preview used.
    String asOf = preview.getString("renewal.asOf");
    assertEquals(preview.getString("businessDate"), asOf);
    assertFalse(LocalDate.parse(asOf).isBefore(today));
    BigDecimal nativePayoff =
        decimals(
                call(
                    "GET",
                    "/v1/loans/"
                        + loan
                        + "/transactions/template?command=prepayLoan&transactionDate="
                        + asOf
                        + "&dateFormat="
                        + DATE_FORMAT
                        + "&locale=en",
                    null,
                    200))
            .get("amount");
    BigDecimal nativeBalance =
        decimals(call("GET", "/v1/savingsaccounts/" + tcg, null, 200))
            .get("summary.availableBalance");
    assertAmount("100000", nativeBalance);
    // Without interest recalculation the native payoff includes the contractual interest, so it
    // exceeds the disbursed principal; the preview must use it as is.
    assertTrue(nativePayoff.compareTo(new BigDecimal("200000")) > 0, nativePayoff::toPlainString);
    var mode = java.math.RoundingMode.valueOf(preview.getString("roundingMode"));
    var base = new BigDecimal("900000.00").subtract(nativePayoff);
    var financedCommission =
        base.multiply(new BigDecimal("5.75")).movePointLeft(2).setScale(2, mode);
    var principal = base.add(financedCommission);
    assertEquals(1, preview.getInt("policy.version"));
    assertAmount("1000000", preview.get("amounts.quotationAmount"));
    assertAmount("100000", preview.get("amounts.downPaymentAmount"));
    assertAmount(nativePayoff.toPlainString(), preview.get("amounts.renewalSettlementAmount"));
    assertAmount(base.toPlainString(), preview.get("amounts.baseAmountToFinance"));
    assertAmount(financedCommission.toPlainString(), preview.get("amounts.financedCharges"));
    assertAmount(principal.toPlainString(), preview.get("amounts.totalFinancedPrincipal"));
    assertAmount(principal.toPlainString(), preview.get("amounts.grossDisbursement"));
    assertAmount("21500", preview.get("amounts.customerPaidDeductions"));
    assertAmount(
        base.subtract(new BigDecimal("21500")).toPlainString(),
        preview.get("amounts.netCustomerProceeds"));
    assertAmount(
        principal.movePointLeft(1).setScale(2, mode).toPlainString(),
        preview.get("amounts.requiredLiquidCollateral"));
    assertAmount(nativeBalance.toPlainString(), preview.get("amounts.verifiedLiquidCollateral"));
    assertAmount("0", preview.get("amounts.liquidCollateralShortfall"));
    assertEquals("NATIVE_PREPAYMENT_TEMPLATE", preview.getString("renewal.source"));
    assertEquals("NATIVE_SAVINGS_AVAILABLE_BALANCE", preview.getString("collateral[0].source"));
    assertTrue(preview.getBoolean("complete"));
    assertFalse(preview.getBoolean("readyForOrigination"));
    List<String> blockers = preview.getList("blockers.code");
    assertTrue(blockers.contains("REFERENCE_AMOUNT_UNRECONCILED"), blockers::toString);
    assertTrue(blockers.contains("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"), blockers::toString);
    assertFalse(blockers.contains("NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION"));
    assertEquals(
        preview.getString("previewHash"),
        decimals(call(quoter, "POST", PREVIEW, request, 200)).getString("previewHash"));

    // Balances cannot be supplied; stale versions and other customers are refused.
    var supplied = new HashMap<>(request);
    supplied.put("verifiedTcgBalance", 5000000);
    call(quoter, "POST", PREVIEW, supplied, 400);
    var stale = new HashMap<>(request);
    stale.put("policyVersion", 2);
    assertEquals(
        1, call(quoter, "POST", PREVIEW, stale, 409).jsonPath().getInt("effectivePolicyVersion"));
    var unknownClient = new HashMap<>(request);
    unknownClient.put("clientId", client + 100000);
    call(quoter, "POST", PREVIEW, unknownClient, 404);

    // Native permissions: renewal and collateral evidence need native read permissions too.
    var plain = new HashMap<>(request);
    plain.remove("renewalLoanId");
    plain.remove("collateralSavingsAccountIds");
    assertAmount(
        "900000",
        decimals(call(calculator, "POST", PREVIEW, plain, 200)).get("amounts.baseAmountToFinance"));
    call(calculator, "POST", PREVIEW, request, 403);
    var collateralOnly = new HashMap<>(request);
    collateralOnly.remove("renewalLoanId");
    call(calculator, "POST", PREVIEW, collateralOnly, 403);
    call(reader, "POST", PREVIEW, request, 403);
    call(null, "POST", PREVIEW, request, 401);

    // The read-only credit-application workflow is untouched.
    call("GET", "/v2/credit-applications", null, 200);

    assertEquals(before, writes());
  }
}
