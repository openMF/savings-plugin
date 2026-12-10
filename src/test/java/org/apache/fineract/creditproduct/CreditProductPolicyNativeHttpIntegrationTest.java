/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.response.Response;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

/**
 * Pinned Fineract runtime with the packaged plugin: the migration, permissions and every native
 * query run against the real schema, and native configuration is created through native APIs.
 */
class CreditProductPolicyNativeHttpIntegrationTest extends SavingsIntegrationTestBase {
  static final String ROOT = "/v1/credit-product-policies";
  static final String PASSWORD = "CreditPolicy#123456";
  final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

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

  static Map<String, Object> map(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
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

  long loanProduct(String name, List<Long> charges) {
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
            "holdGuaranteeFunds", true,
            "mandatoryGuarantee", 10,
            "minimumGuaranteeFromOwnFunds", 10,
            "minimumGuaranteeFromGuarantor", 0,
            "locale", "en");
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
    return post(
        "/v1/charges",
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
            "en"));
  }

  String user(String... permissions) {
    long role =
        post(
            "/v1/roles",
            Map.of("name", "CPP " + suffix + permissions.length, "description", "WEB-1555"));
    var granted = new HashMap<String, Boolean>();
    for (String p : permissions) granted.put(p, true);
    if (!granted.isEmpty())
      call("PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted), 200);
    String username = "cpp" + suffix + permissions.length;
    post(
        "/v1/users",
        map(
            "username",
            username,
            "firstname",
            "Synthetic",
            "lastname",
            "Policy",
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

  String nativeFingerprint(long... products) {
    var ids = java.util.Arrays.toString(products).replace("[", "(").replace("]", ")");
    return querySingleValueInDefaultTenant(
            "SELECT md5(string_agg(row_to_json(p)::text, '|' ORDER BY p.id)) FROM m_product_loan p"
                + " WHERE p.id IN "
                + ids)
        + querySingleValueInDefaultTenant(
            "SELECT md5(string_agg(row_to_json(c)::text, '|' ORDER BY c.id)) FROM m_charge c")
        + querySingleValueInDefaultTenant(
            "SELECT count(*) || '/' || (SELECT count(*) FROM m_loan_transaction) || '/' ||"
                + " (SELECT count(*) FROM acc_gl_journal_entry) || '/' || (SELECT count(*) FROM"
                + " m_product_loan_charge) FROM m_loan");
  }

  @Test
  void migrationPermissionsAndNativeQueriesWorkOnThePinnedRuntime() {
    assertEquals(
        "3",
        querySingleValueInDefaultTenant(
            "SELECT count(*) FROM information_schema.tables WHERE table_name IN"
                + " ('m_credit_product_policy','m_credit_product_policy_version',"
                + "'m_credit_product_policy_audit')"));
    assertEquals(
        "PUBLISH_CREDIT_PRODUCT_POLICY,READ_CREDIT_PRODUCT_POLICY,UPDATE_CREDIT_PRODUCT_POLICY",
        querySingleValueInDefaultTenant(
            "SELECT string_agg(code, ',' ORDER BY code) FROM m_permission WHERE entity_name="
                + "'CREDIT_PRODUCT_POLICY' AND grouping='portfolio' AND can_maker_checker=false"));

    enableMxn();
    long liability =
        post(
            "/v1/glaccounts",
            map(
                "name",
                "CPP IVA " + suffix,
                "glCode",
                "cpp" + suffix,
                "type",
                2,
                "usage",
                1,
                "manualEntriesAllowed",
                true));
    var component =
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
            "yyyy-MM-dd",
            "locale",
            "en");
    long tax = post("/v1/taxes/component", component);
    long group =
        post(
            "/v1/taxes/group",
            map(
                "name",
                "IVA group " + suffix,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en",
                "taxComponents",
                List.of(Map.of("taxComponentId", tax, "startDate", "2026-01-01"))));
    long commission = charge("Comision apertura", 5.75, 2);
    long insurance = charge("Seguro vida", 21500, 1);
    long renewal = loanProduct("Renewal", List.of());
    long product = loanProduct("CSAF", List.of(commission));
    long savings =
        post(
            "/v1/savingsproducts",
            map(
                "name",
                "TCG " + suffix,
                "shortName",
                "T" + suffix.substring(0, 3),
                "currencyCode",
                "MXN",
                "digitsAfterDecimal",
                2,
                "inMultiplesOf",
                1,
                "nominalAnnualInterestRate",
                0,
                "interestCompoundingPeriodType",
                1,
                "interestPostingPeriodType",
                4,
                "interestCalculationType",
                1,
                "interestCalculationDaysInYearType",
                365,
                "accountingRule",
                1,
                "locale",
                "en"));
    var ids = new CreditProductPolicyFixtures.Ids(renewal, commission, insurance, group, savings);
    String before = nativeFingerprint(product, renewal);

    // Legacy products keep working natively without a policy.
    var legacy = call("GET", ROOT + "/" + renewal, null, 200);
    assertEquals("UNCONFIGURED", legacy.jsonPath().getString("status"));
    assertEquals(
        "POLICY_NOT_CONFIGURED",
        call("GET", ROOT + "/" + renewal + "/readiness", null, 200)
            .jsonPath()
            .getString("readiness.blockers[0].code"));

    // Every native column the policy compares is read from the real schema.
    var nativeProduct = call("GET", ROOT + "/" + product, null, 200).jsonPath();
    assertEquals("MXN", nativeProduct.getString("nativeContext.product.currencyCode"));
    assertEquals(1, nativeProduct.getInt("nativeContext.product.amortizationMethod"));
    assertEquals(0, nativeProduct.getInt("nativeContext.product.interestMethod"));
    assertEquals(30, nativeProduct.getInt("nativeContext.product.daysInMonth"));
    assertEquals(360, nativeProduct.getInt("nativeContext.product.daysInYear"));
    assertEquals(12, nativeProduct.getInt("nativeContext.product.graceOnPrincipalPeriods"));
    assertEquals(2, nativeProduct.getInt("nativeContext.product.interestPeriodFrequency"));
    assertEquals("CUMULATIVE", nativeProduct.getString("nativeContext.product.loanScheduleType"));
    assertTrue(nativeProduct.getBoolean("nativeContext.product.holdGuaranteeFunds"));
    assertEquals(10, nativeProduct.getDouble("nativeContext.product.mandatoryGuaranteePercentage"));
    assertTrue(nativeProduct.getBoolean("nativeContext.product.overrides.amortization"));
    assertTrue(nativeProduct.getBoolean("nativeContext.product.overrides.moratorium"));
    assertEquals(
        List.of(commission),
        nativeProduct.getList("nativeContext.product.productChargeIds", Long.class));

    String json = CreditProductPolicyFixtures.request(0, ids, Map.of());
    var saved = call("PUT", ROOT + "/" + product, json, 200).jsonPath();
    assertEquals(1, saved.getInt("revision"));
    assertEquals(
        List.of(),
        saved.getList("readiness.blockers.findAll { it.type == 'CONFIGURATION' }.code"),
        () -> saved.prettify());
    assertFalse(saved.getBoolean("readiness.nativeExecutionReady"));
    assertEquals(16, saved.getDouble("nativeContext.taxGroup.activePercentage"));
    assertEquals(1, saved.getInt("nativeContext.charges[0].chargeTime"));
    assertEquals(2, saved.getInt("nativeContext.charges[0].calculation"));
    assertTrue(
        call("GET", ROOT + "/" + product + "/readiness", null, 200)
            .jsonPath()
            .getBoolean("publishable"));
    call("PUT", ROOT + "/" + product, json, 409);

    var history = call("GET", ROOT + "/" + product + "/history", null, 200).jsonPath();
    LocalDate businessDate = LocalDate.parse(history.getString("[0].businessDate"));
    LocalDate effective = businessDate.plusWeeks(1);
    var version =
        call(
                "POST",
                ROOT + "/" + product + "/publish",
                Map.of("expectedRevision", 1, "effectiveFrom", effective.toString()),
                200)
            .jsonPath();
    assertEquals(1, version.getInt("version"));
    assertEquals("SCHEDULED", version.getString("status"));
    call("GET", ROOT + "/" + product + "/effective", null, 404);
    assertEquals(
        1,
        call("GET", ROOT + "/" + product + "/effective?asOf=" + effective, null, 200)
            .jsonPath()
            .getInt("version"));
    assertEquals(
        List.of("PUBLISH", "CREATE_DRAFT"),
        call("GET", ROOT + "/" + product + "/history", null, 200).jsonPath().getList("operation"));
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT count(*) FROM m_credit_product_policy_version WHERE loan_product_id="
                + product));

    // Native permissions: read-only users cannot edit or publish; others cannot read.
    String reader = user("READ_CREDIT_PRODUCT_POLICY");
    call(reader, "GET", ROOT + "/" + product, null, 200);
    call(
        reader,
        "PUT",
        ROOT + "/" + product,
        CreditProductPolicyFixtures.request(1, ids, Map.of()),
        403);
    call(
        reader,
        "POST",
        ROOT + "/" + product + "/publish",
        Map.of("expectedRevision", 1, "effectiveFrom", effective.plusDays(1).toString()),
        403);
    String nobody = user();
    call(nobody, "GET", ROOT + "/" + product, null, 403);
    call(null, "GET", ROOT + "/" + product, null, 401);
    call("GET", ROOT + "/" + (product + 100000), null, 404);

    // The read-only credit-application workflow is untouched.
    call("GET", "/v2/credit-applications", null, 200);

    // No native product, charge, loan, transaction or journal entry was written.
    assertEquals(before, nativeFingerprint(product, renewal));
  }
}
