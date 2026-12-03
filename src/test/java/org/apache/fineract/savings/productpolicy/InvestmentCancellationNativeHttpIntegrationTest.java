/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.apache.fineract.savings.productpolicy.InvestmentApplicationNativeHttpIntegrationTest.*;
import static org.apache.fineract.savings.productpolicy.InvestmentInterestNativeHttpIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InvestmentCancellationNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  @Test
  void previewsNativeAndVersionedAmountsAndAuditsRequestDecisions() throws Exception {
    var fixture = fixture();
    var api = fixture.api();
    var date = LocalDate.parse(ProductTransactionNativeHttpIntegrationTest.DATE);
    String config = "/v1/investment-products/configuration/" + fixture.note();
    api.call(
        "PUT",
        config,
        """
        {"expectedRevision":1,"policy":{"investmentType":"PROMISSORY_NOTE","currencyCode":"MXN",
        "minimumTermDays":1,"maximumTermDays":1825,"termMultipleDays":1,
        "automaticReinvestmentEnabled":false,"capitalizationEligible":false,"capitalizationEnabled":false,
        "interestPayoutMode":"AT_MATURITY","principalSettlementMode":"AT_MATURITY",
        "earlyCancellationAllowed":true,"penaltyMode":"VERSIONED_REFERENCE",
        "cancellationPolicyReference":{"policyCode":"PEN","revision":1},"penaltyFreeNonRenewalSupported":true}}
        """,
        200);
    String policyRoot = "/v1/investment-products/" + fixture.note() + "/cancellation-policies/PEN/";
    var definition =
        Map.of(
            "effectiveFrom",
            date.toString(),
            "effectiveThrough",
            date.plusDays(100).toString(),
            "convention",
            "ACTUAL_CALENDAR_DAYS_FROM_ACTIVATION",
            "basis",
            "ORIGINAL_CYCLE_PRINCIPAL_AND_GROSS_EARNED_INTEREST",
            "termDays",
            90,
            "approvalReference",
            "SYNTHETIC-AUTHORIZATION",
            "bands",
            List.of(
                Map.of(
                    "firstDay", 1, "lastDay", 30, "interestPercent", 100, "principalPercent", 10),
                Map.of(
                    "firstDay", 31, "lastDay", 89, "interestPercent", 90, "principalPercent", 9)));
    api.call("PUT", policyRoot + "1", definition, 200);
    api.call("POST", policyRoot + "1/approve", null, 403);
    api.call(api.checker, "POST", policyRoot + "1/approve", null, 200);
    api.call("PUT", policyRoot + "2", definition, 200);
    api.call(api.checker, "POST", policyRoot + "2/approve", null, 400);

    String cedeConfig = "/v1/investment-products/configuration/" + fixture.cede();
    api.call(
        "PUT",
        cedeConfig,
        """
        {"expectedRevision":1,"policy":{"investmentType":"CEDE","currencyCode":"MXN",
        "minimumTermDays":60,"maximumTermDays":180,"termMultipleDays":30,
        "automaticReinvestmentEnabled":true,"maximumReinvestments":2,
        "renewalRatePolicy":"RATE_EFFECTIVE_AT_RENEWAL","capitalizationEligible":false,"capitalizationEnabled":false,
        "interestPayoutMode":"MONTHLY","principalSettlementMode":"AT_MATURITY",
        "earlyCancellationAllowed":false,"penaltyMode":"NONE","penaltyFreeNonRenewalSupported":true}}
        """,
        200);
    String notice =
        "/v1/investment-products/" + fixture.cede() + "/cancellation-policies/NON_RENEWAL/1";
    api.call(
        "PUT",
        notice,
        Map.of(
            "effectiveFrom",
            date.toString(),
            "effectiveThrough",
            date.plusDays(100).toString(),
            "convention",
            "CALENDAR_DAYS_BEFORE_MATURITY",
            "noticeDays",
            2,
            "approvalReference",
            "SYNTHETIC-NON-RENEWAL"),
        200);
    api.call(api.checker, "POST", notice + "/approve", null, 200);
    publish(fixture, fixture.cede(), true);
    var cedeRequest = request(fixture, fixture.cede(), true, "nonrenewal-cede");
    cedeRequest.addProperty("automaticReinvestment", true);
    cedeRequest.addProperty("requestedReinvestmentCount", 2);
    String cede =
        APPLICATIONS
            + "/"
            + api.call("POST", APPLICATIONS, cedeRequest.toString(), 200)
                .jsonPath()
                .getString("applicationId");
    link(fixture, cede, activate(fixture, fixture.cede(), date), date.plusDays(90));
    publish(fixture, fixture.note(), false);
    String app = create(fixture, false, "cancel-note");
    String root = app + "/cancellation";
    assertEquals(409, observe(root + "/requests", "draft").statusCode());
    api.call("GET", root + "/preview", null, 200);
    long nativeId = activate(fixture, fixture.note(), date);
    String nativePath = "/v1/fixeddepositaccounts/" + nativeId;
    link(fixture, app, nativeId, date.plusDays(90));
    Integer calendar =
        api.call("GET", "/v1/configurations", null, 200)
            .jsonPath()
            .get("globalConfiguration.find { it.name == 'enable-business-date' }.id");
    api.call("PUT", "/v1/configurations/" + calendar, Map.of("enabled", true), 200);
    var day = date.plusDays(31);
    api.call(
        "POST",
        "/v1/businessdate",
        Map.of(
            "type",
            "BUSINESS_DATE",
            "date",
            day.toString(),
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"),
        200);
    String financialBefore = api.financial();
    var preview = api.call("GET", root + "/preview", null, 200).jsonPath();
    assertEquals(31, preview.getInt("elapsedDays"));
    assertEquals(
        0, BigDecimal.valueOf(9).compareTo(new BigDecimal(preview.getString("principalPenalty"))));
    assertNotNull(preview.get("estimatedEarnedInterest"));
    assertTrue(preview.getList("blockers").contains("NATIVE_PRINCIPAL_PENALTY_UNSUPPORTED"));
    assertFalse(preview.getBoolean("financialExecutionSupported"));
    assertTrue(preview.getBoolean("requestEligible"));
    assertNull(preview.get("estimatedNetSettlement"));
    assertEquals(financialBefore, api.financial());
    var nativeEstimate =
        api.call("POST", nativePath + "?command=calculatePrematureAmount", closure(day), 200)
            .jsonPath()
            .getString("maturityAmount");
    assertEquals(
        0,
        new BigDecimal(nativeEstimate)
            .compareTo(new BigDecimal(preview.getString("nativePrematureAmountEstimate"))));
    String afterNativePreview = api.financial();

    long requestId;
    try (var workers = Executors.newFixedThreadPool(2)) {
      var gate = new CountDownLatch(1);
      java.util.concurrent.Callable<io.restassured.response.Response> write =
          () -> {
            gate.await();
            return observe(root + "/requests", "same-request");
          };
      var first = workers.submit(write);
      var second = workers.submit(write);
      gate.countDown();
      var response1 = first.get(30, TimeUnit.SECONDS);
      var response2 = second.get(30, TimeUnit.SECONDS);
      assertEquals(200, response1.statusCode(), response1::asString);
      assertEquals(200, response2.statusCode(), response2::asString);
      requestId = response1.jsonPath().getLong("id");
      assertEquals(requestId, response2.jsonPath().getLong("id"));
    }
    assertEquals(409, observe(root + "/requests", "new-key").statusCode());
    String approval = root + "/requests/" + requestId + "/approve";
    assertEquals(403, observe(approval, "approval").statusCode());
    var decision = checker(api, approval, "approval");
    assertEquals(200, decision.statusCode(), decision::asString);
    assertEquals(2, api.call("GET", root + "/history", null, 200).jsonPath().getList("id").size());
    api.call("POST", root + "/execute", "{}", 404);
    long role =
        api.post("/v1/roles", Map.of("name", "Cancellation no access", "description", "Synthetic"));
    api.call(user(api, role), "GET", root + "/preview", null, 403);
    assertEquals(afterNativePreview, api.financial());

    // The fixture drives the core command directly so the plugin can reconcile an external closure.
    var command = new java.util.HashMap<>(closure(day));
    command.put("onAccountClosureId", 100);
    api.call("POST", nativePath + "?command=prematureClose", command, 200);
    var evidence = api.call("GET", root + "/closure-evidence", null, 200).jsonPath();
    assertEquals("PRE_MATURE_CLOSURE", evidence.getString("status"));
    assertEquals(day.toString(), evidence.getString("closedDate"));
    assertFalse(evidence.getList("withdrawalCandidates").isEmpty());
    String afterClosure = api.financial();
    var audit = observe(root + "/closure-evidence", "closure-evidence");
    assertEquals(200, audit.statusCode(), audit::asString);
    assertEquals(
        audit.jsonPath().getLong("id"),
        observe(root + "/closure-evidence", "closure-evidence").jsonPath().getLong("id"));
    assertEquals(afterClosure, api.financial());
    assertEquals(409, observe(root + "/requests", "after-native-closure").statusCode());

    String nonRenewal = cede + "/cancellation";
    assertEquals(409, observe(nonRenewal + "/requests?nonRenewal=true", "too-early").statusCode());
    var maturity = date.plusDays(90);
    businessDate(api, maturity.minusDays(2));
    var optOut = api.call("GET", nonRenewal + "/non-renewal", null, 200).jsonPath();
    assertEquals(maturity.minusDays(1).toString(), optOut.getString("cutoffDate"));
    assertTrue(optOut.getBoolean("requestEligible"));
    String beforeOptOut = api.financial();
    var requested = observe(nonRenewal + "/requests?nonRenewal=true", "opt-out");
    assertEquals(200, requested.statusCode(), requested::asString);
    var approved =
        checker(
            api,
            nonRenewal
                + "/requests/"
                + requested.jsonPath().getLong("id")
                + "/approve?nonRenewal=true",
            "approve-opt-out");
    assertEquals(200, approved.statusCode(), approved::asString);
    var renewal = api.call("GET", cede + "/renewals/current", null, 200).jsonPath();
    assertEquals("NONE", renewal.getString("mode"));
    assertTrue(renewal.getList("blockers").contains("RENEWAL_OPT_OUT_APPROVED"));
    businessDate(api, maturity);
    assertEquals(
        409, observe(nonRenewal + "/requests?nonRenewal=true", "past-cutoff").statusCode());
    var due = api.call("GET", cede + "/maturity/status", null, 200).jsonPath();
    assertEquals("SETTLE_TO_MAIN_ACCOUNT", due.getString("proposedPath"));
    assertEquals(beforeOptOut, api.financial());
  }

  private static void link(Fixture fixture, String application, long nativeId, LocalDate maturity) {
    String id = application.substring(application.lastIndexOf('/') + 1);
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_investment_servicing_cycle(tenant_identifier,application_id,cycle_number,
        native_account_id,main_account_id,application_revision,policy_revision,rate_version,agreed_principal,expected_maturity_date)
        VALUES ('default',%s,0,%s,%s,1,2,1,100,%s);
        """,
        id, nativeId, fixture.mainAccount(), maturity);
  }

  private static io.restassured.response.Response checker(
      ProductTransactionNativeHttpIntegrationTest api, String path, String key) {
    return io.restassured.RestAssured.given(
            org.apache.fineract.testing.support.SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), api.checker, "Be06-review-26!"))
        .header("Idempotency-Key", key)
        .post(org.apache.fineract.testing.support.SavingsTestUtils.CONTEXT_PATH + "/api" + path);
  }

  private static void businessDate(
      ProductTransactionNativeHttpIntegrationTest api, LocalDate date) {
    api.call(
        "POST",
        "/v1/businessdate",
        Map.of(
            "type",
            "BUSINESS_DATE",
            "date",
            date.toString(),
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"),
        200);
  }

  private static Map<String, Object> closure(LocalDate date) {
    return Map.of("closedOnDate", date.toString(), "dateFormat", "yyyy-MM-dd", "locale", "en");
  }

  private static long activate(Fixture fixture, long product, LocalDate date) {
    var api = fixture.api();
    long id =
        api.post(
            "/v1/fixeddepositaccounts",
            Map.ofEntries(
                Map.entry("clientId", api.client), Map.entry("productId", product),
                Map.entry("submittedOnDate", date.toString()), Map.entry("depositAmount", 100),
                Map.entry("depositPeriod", 90), Map.entry("depositPeriodFrequencyId", 0),
                Map.entry("transferInterestToSavings", false),
                    Map.entry("maturityInstructionId", 100),
                Map.entry("dateFormat", "yyyy-MM-dd"), Map.entry("locale", "en")));
    for (var action : List.of("approve", "activate")) {
      api.call(
          "POST",
          "/v1/fixeddepositaccounts/" + id + "?command=" + action,
          Map.of(action + "dOnDate", date.toString(), "dateFormat", "yyyy-MM-dd", "locale", "en"),
          200);
    }
    return id;
  }
}
