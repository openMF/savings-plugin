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

/**
 * Native Fineract HTTP helpers shared by the WEB-1555 quotation integration tests: MXN products, a
 * VAT tax group, synthetic users with exact permissions, policy publication on the tenant's
 * business date and a fingerprint of every table a quotation must never write.
 */
abstract class CreditQuotationHttpTestSupport extends SavingsIntegrationTestBase {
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
    // JSON integers are read as Integer or Long, decimals as BigDecimal.
    assertEquals(
        0,
        new BigDecimal(expected).compareTo(new BigDecimal(actual.toString())),
        () -> "was " + actual);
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
    return loanProduct(name, charges, holdGuaranteeFunds, Map.of());
  }

  /** The reference native product with some of its loan product fields replaced. */
  long loanProduct(
      String name, List<Long> charges, boolean holdGuaranteeFunds, Map<String, ?> changes) {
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
    product.putAll(changes);
    return post("/v1/loanproducts", product);
  }

  long charge(String name, double amount, int calculation) {
    return charge(name, amount, calculation, null);
  }

  long charge(String name, double amount, int calculation, Long taxGroupId) {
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
    if (taxGroupId != null) charge.put("taxGroupId", taxGroupId);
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
}
