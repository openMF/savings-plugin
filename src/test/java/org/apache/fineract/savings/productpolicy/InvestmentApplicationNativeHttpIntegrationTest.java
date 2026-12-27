/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InvestmentApplicationNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  static final String APPLICATIONS = "/v1/investment-applications";

  @Test
  void prepareBothProductsAndRejectFinancialTransitionsOnPinnedNativeRuntime() throws Exception {
    var fixture = fixture();
    var api = fixture.api();
    var note = request(fixture, fixture.note(), false, "native-note");
    var finances = api.financial();
    String id;
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.concurrent.Callable<String> create =
          () -> {
            start.await();
            return api.call("POST", APPLICATIONS, note.toString(), 200)
                .jsonPath()
                .getString("applicationId");
          };
      var one = workers.submit(create);
      var two = workers.submit(create);
      start.countDown();
      id = one.get(30, TimeUnit.SECONDS);
      assertEquals(id, two.get(30, TimeUnit.SECONDS));
    }
    String path = APPLICATIONS + "/" + id;
    var saved = api.call("GET", path, null, 200).jsonPath();
    assertEquals("PROMISSORY_NOTE", saved.getString("investmentType"));
    assertEquals("DRAFT", saved.getString("applicationStatus"));
    assertNull(saved.get("nativeFixedDepositAccountId"));
    assertEquals("NOT_STARTED", saved.getString("fundingStatus"));
    var outcome = api.call("POST", path + "/validate", null, 200).jsonPath();
    assertFalse(outcome.getBoolean("readyForActivation"));
    assertTrue(
        outcome
            .getList("blockers", String.class)
            .containsAll(
                List.of(
                    "PRODUCT_POLICY_NOT_APPROVED",
                    "NATIVE_RATE_INTEGRATION_UNAVAILABLE",
                    "INSUFFICIENT_AVAILABLE_FUNDS",
                    "NATIVE_ACCOUNT_MISSING",
                    "NATIVE_ACCOUNTING_CONFIGURATION_INVALID")));
    var audit = api.call("GET", path + "/audit", null, 200).jsonPath();
    assertEquals(List.of("APPLICATION_CREATED", "PREREQUISITES_CHECKED"), audit.getList("event"));
    var cede = request(fixture, fixture.cede(), true, "native-cede");
    assertEquals(
        "CEDE",
        api.call("POST", APPLICATIONS, cede.toString(), 200)
            .jsonPath()
            .getString("investmentType"));
    var invalid = note.deepCopy();
    invalid.addProperty("investmentAmount", 101);
    api.call("POST", APPLICATIONS, invalid.toString(), 409);
    invalid.addProperty("requestKey", "different");
    invalid.addProperty("investmentAmount", 99);
    api.call("POST", APPLICATIONS, invalid.toString(), 400);
    invalid.addProperty("investmentAmount", 100);
    invalid.addProperty("clientId", fixture.otherClient());
    api.call("POST", APPLICATIONS, invalid.toString(), 400);
    cede.addProperty("termDays", 61);
    cede.addProperty("requestKey", "wrong-term");
    api.call("POST", APPLICATIONS, cede.toString(), 400);
    api.call("POST", path + "/submit", "{}", 400);
    var refused = api.call("POST", path + "/submit", Map.of("expectedRevision", 1), 409).jsonPath();
    assertEquals("SUBMISSION_BLOCKED", refused.getString("code"));
    assertTrue(refused.getList("blockers").contains("PRODUCT_POLICY_NOT_APPROVED"));
    api.call("POST", path + "/approve", Map.of("expectedRevision", 1), 409);
    api.call("POST", path + "/activate", "{}", 404);
    assertEquals(finances, api.financial());
    long deniedRole =
        api.post(
            "/v1/roles", Map.of("name", "No investment privileges", "description", "Synthetic"));
    String denied = user(api, deniedRole);
    api.call(denied, "GET", path, null, 403);
    api.call(denied, "POST", APPLICATIONS, note.toString(), 403);
    verifyNativePendingAndApproval(fixture);
  }

  private static void verifyNativePendingAndApproval(Fixture fixture) {
    var api = fixture.api();
    String money =
        querySingleValueInDefaultTenant(
            "SELECT (SELECT count(*) FROM m_savings_account_transaction)"
                + " || '|' || (SELECT count(*) FROM m_account_transfer_transaction)"
                + " || '|' || (SELECT count(*) FROM acc_gl_journal_entry)");
    String date = ProductTransactionNativeHttpIntegrationTest.DATE;
    long id =
        api.post(
            "/v1/fixeddepositaccounts",
            Map.ofEntries(
                Map.entry("clientId", api.client), Map.entry("productId", fixture.note()),
                Map.entry("submittedOnDate", date), Map.entry("depositAmount", 100),
                Map.entry("depositPeriod", 90), Map.entry("depositPeriodFrequencyId", 0),
                Map.entry("linkAccountId", fixture.mainAccount()),
                    Map.entry("transferInterestToSavings", false),
                Map.entry("dateFormat", "yyyy-MM-dd"), Map.entry("locale", "en")));
    String path = "/v1/fixeddepositaccounts/" + id;
    assertEquals(100, api.call("GET", path, null, 200).jsonPath().getInt("status.id"));
    api.call(
        api.checker,
        "POST",
        path + "?command=approve",
        Map.of("approvedOnDate", date, "dateFormat", "yyyy-MM-dd", "locale", "en"),
        200);
    assertEquals(200, api.call("GET", path, null, 200).jsonPath().getInt("status.id"));
    assertEquals(
        money,
        querySingleValueInDefaultTenant(
            "SELECT (SELECT count(*) FROM m_savings_account_transaction)"
                + " || '|' || (SELECT count(*) FROM m_account_transfer_transaction)"
                + " || '|' || (SELECT count(*) FROM acc_gl_journal_entry)"));
  }

  static Fixture fixture() {
    var api = new ProductTransactionNativeHttpIntegrationTest();
    api.call("PUT", "/v1/currencies", Map.of("currencies", List.of("MXN", "USD")), 200);
    api.cash = api.gl("Investment test cash", 1);
    api.control = api.gl("Investment test control", 2);
    api.interest = api.gl("Investment test interest expense", 5);
    api.income = api.gl("Investment test income", 4);
    api.suspense = api.gl("Investment test suspense", 2);
    api.checker = user(api, 1);
    api.client = api.client();
    long other = api.client();
    long mainProduct = api.product(0);
    long main = api.active(mainProduct);
    api.policy(mainProduct, true, true, false);
    api.historicalBinding(main, mainProduct);
    api.call(
        "PUT",
        "/v1/savings/account-relationships/clients/" + api.client + "/main",
        Map.of("savingsAccountId", main),
        200);
    return new Fixture(api, main, other, fixedDeposit(api, false), fixedDeposit(api, true));
  }

  private static long fixedDeposit(ProductTransactionNativeHttpIntegrationTest api, boolean cede) {
    String suffix = UUID.randomUUID().toString().substring(0, 4);
    int posting = cede ? 4 : 7;
    String product =
        """
        {"name":"Investment fixture %s","shortName":"%s","description":"Synthetic fixture",
        "currencyCode":"MXN","digitsAfterDecimal":2,"nominalAnnualInterestRate":8,
        "interestCompoundingPeriodType":%d,"interestPostingPeriodType":%d,"interestCalculationType":1,
        "interestCalculationDaysInYearType":365,"accountingRule":1,"minDepositTerm":1,"maxDepositTerm":1825,
        "minDepositTermTypeId":0,"maxDepositTermTypeId":0,"depositAmount":1000,"minDepositAmount":100,
        "maxDepositAmount":100000,"preClosurePenalApplicable":false,"locale":"en",
        "charts":[{"name":"Synthetic native baseline","fromDate":"2020-01-01","dateFormat":"yyyy-MM-dd","locale":"en",
        "isPrimaryGroupingByAmount":false,"chartSlabs":[{"periodType":0,"fromPeriod":1,"annualInterestRate":8,"locale":"en"}]}]}
        """
            .formatted(suffix, suffix, posting, posting);
    long id = api.post("/v1/fixeddepositproducts", product);
    String policy =
        """
        {"expectedRevision":0,"policy":{"investmentType":"%s","currencyCode":"MXN","minimumTermDays":%d,
        "maximumTermDays":%d,"termMultipleDays":%d,"automaticReinvestmentEnabled":false,
        "capitalizationEligible":false,"capitalizationEnabled":false,"interestPayoutMode":"%s",
        "principalSettlementMode":"AT_MATURITY","earlyCancellationAllowed":false,"penaltyMode":"NONE",
        "penaltyFreeNonRenewalSupported":true}}
        """
            .formatted(
                cede ? "CEDE" : "PROMISSORY_NOTE",
                cede ? 60 : 1,
                cede ? 180 : 1825,
                cede ? 30 : 1,
                cede ? "MONTHLY" : "AT_MATURITY");
    api.call("PUT", "/v1/investment-products/configuration/" + id, policy, 200);
    return id;
  }

  static JsonObject request(Fixture fixture, long product, boolean cede, String key) {
    return JsonParser.parseString(
            """
        {"clientId":%d,"productId":%d,"investmentAmount":100,"termDays":90,"requestedStartDate":"%s",
        "fundingAccountId":%d,"interestPayoutMode":"%s","capitalizationEnabled":false,
        "automaticReinvestment":false,"requestedReinvestmentCount":0,"requestKey":"%s"}
        """
                .formatted(
                    fixture.api().client,
                    product,
                    ProductTransactionNativeHttpIntegrationTest.DATE,
                    fixture.mainAccount(),
                    cede ? "MONTHLY" : "AT_MATURITY",
                    key))
        .getAsJsonObject();
  }

  static String user(ProductTransactionNativeHttpIntegrationTest api, long role) {
    String username = "investment-" + UUID.randomUUID().toString().substring(0, 8);
    api.post(
        "/v1/users",
        Map.ofEntries(
            Map.entry("username", username),
            Map.entry("firstname", "Investment"),
            Map.entry("lastname", "Synthetic"),
            Map.entry("officeId", 1),
            Map.entry("roles", List.of(role)),
            Map.entry("email", username + "@example.invalid"),
            Map.entry("sendPasswordToEmail", false),
            Map.entry("password", "Be06-review-26!"),
            Map.entry("repeatPassword", "Be06-review-26!"),
            Map.entry("passwordNeverExpires", true)));
    return username;
  }

  record Fixture(
      ProductTransactionNativeHttpIntegrationTest api,
      long mainAccount,
      long otherClient,
      long note,
      long cede) {}
}
