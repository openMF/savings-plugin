/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.apache.fineract.savings.productpolicy.InvestmentApplicationNativeHttpIntegrationTest.*;
import static org.apache.fineract.savings.productpolicy.InvestmentContractingNativeHttpIntegrationTest.beneficiary;
import static org.apache.fineract.savings.productpolicy.InvestmentContractingNativeHttpIntegrationTest.versions;
import static org.apache.fineract.savings.productpolicy.InvestmentInterestNativeHttpIntegrationTest.publish;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** WEB-1729: draft to funded investment on the real native ledger, and every way it must not. */
class InvestmentOpeningNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  private static final String DATE = ProductTransactionNativeHttpIntegrationTest.DATE;
  private ProductTransactionNativeHttpIntegrationTest api;
  private Fixture fixture;

  @Test
  void opensBothProductsOnceAndLeavesNothingBehindWhenRefused() throws Exception {
    configure();
    String note = prepared(fixture.note(), false, 400);
    String cede = prepared(fixture.cede(), true, 300);
    var initial = api.financial();

    onlyAnIndependentAuthorizerCanOpen(note);
    submittedContentIsFrozen(note);
    assertEquals(initial, api.financial());
    refusalsRollBack(note);
    assertEquals(initial, api.financial());

    var opened = simultaneousApprovalsOpenOneAccount(note);
    assertEquals(DATE, opened.getString("openingDate"));
    assertEquals(LocalDate.parse(DATE).plusDays(90).toString(), opened.getString("maturityDate"));
    submit(cede);
    var second = approve(cede, api.checker, 200).jsonPath();
    assertEquals("CEDE", second.getString("investmentType"));
    ledgerMatches(opened, second);
    insufficientFundsNeverOpen();
    portfolioIsScopedAndFiltered(note, cede);
    openedInvestmentReachesServicing(note);
  }

  private void configure() {
    fixture = fixture();
    api = fixture.api();
    long clearing = api.gl("Investment transfer clearing", 2);
    api.post(
        "/v1/financialactivityaccounts",
        Map.of("financialActivityId", 200, "glAccountId", clearing));
    api.payment =
        api.post(
            "/v1/paymenttypes", Map.of("name", "Synthetic", "isCashPayment", false, "position", 1));
    fixture =
        new Fixture(
            api, fixture.mainAccount(), fixture.otherClient(), account(false), account(true));
    publish(fixture, fixture.note(), false);
    publish(fixture, fixture.cede(), true);
    api.transaction(fixture.mainAccount(), "deposit", "1000.00", 200);
  }

  /** The shared fixture product with its own general ledger accounts. */
  private long account(boolean cede) {
    long product = cede ? fixture.cede() : fixture.note();
    api.call(
        "PUT",
        "/v1/fixeddepositproducts/" + product,
        Map.of(
            "accountingRule",
            2,
            "savingsReferenceAccountId",
            api.cash,
            "savingsControlAccountId",
            api.gl((cede ? "CEDE" : "Note") + " control", 2),
            "transfersInSuspenseAccountId",
            api.suspense,
            "interestOnSavingsAccountId",
            api.gl((cede ? "CEDE" : "Note") + " interest", 5),
            "incomeFromFeeAccountId",
            api.income,
            "incomeFromPenaltyAccountId",
            api.income,
            "locale",
            "en"),
        200);
    return product;
  }

  private String prepared(long product, boolean cede, int amount) {
    var request = request(fixture, product, cede, UUID.randomUUID().toString());
    request.addProperty("investmentAmount", amount);
    String path =
        APPLICATIONS
            + "/"
            + api.call("POST", APPLICATIONS, request.toString(), 200)
                .jsonPath()
                .getString("applicationId");
    var early = api.call("POST", path + "/submit", Map.of("expectedRevision", 1), 409).jsonPath();
    assertEquals(List.of("BENEFICIARIES_REQUIRED", "CONTRACT_REQUIRED"), early.getList("blockers"));
    api.call("POST", path + "/beneficiaries?expectedRevision=0", beneficiary("One", "A", 100), 200);
    api.call("POST", path + "/contracts", versions(1, 1, 0), 200);
    assertEquals(
        List.of("CONTRACT_DOCUMENT_REQUIRED"),
        api.call("GET", path + "/contracts", null, 200).jsonPath().getList("blockers"));
    String link = path + "/contracts/1/document";
    api.call("POST", link, Map.of("documentId", upload(fixture.otherClient())), 400);
    api.call("POST", link, Map.of("documentId", upload(api.client)), 200);
    return path;
  }

  /** A native document of the customer. Its content is not read by the investment module. */
  private static long upload(long client) {
    String name = "Synthetic signed contract " + UUID.randomUUID();
    executeSqlInDefaultTenant(
        "INSERT INTO m_document(parent_entity_type,parent_entity_id,name,file_name,size,type,location)"
            + " VALUES('clients',%s,%s,'signed.pdf',1,'application/pdf','synthetic');",
        client, name);
    return Long.parseLong(
        querySingleValueInDefaultTenant("SELECT id FROM m_document WHERE name='" + name + "'"));
  }

  private void submit(String path) {
    for (int repeat = 0; repeat < 2; repeat++)
      assertEquals(
          "PENDING_AUTHORIZATION",
          api.call("POST", path + "/submit", Map.of("expectedRevision", 1), 200)
              .jsonPath()
              .getString("applicationStatus"));
  }

  private Response approve(String path, String user, int expected) {
    return api.call(
        user,
        "POST",
        path + "/approve",
        Map.of(
            "expectedRevision",
            1,
            "customerComplianceConfirmed",
            true,
            "beneficiaryReviewConfirmed",
            true,
            "contractSignatureConfirmed",
            true),
        expected);
  }

  private void onlyAnIndependentAuthorizerCanOpen(String path) {
    assertEquals(
        "APPLICATION_NOT_SUBMITTED", approve(path, api.checker, 409).jsonPath().getString("code"));
    submit(path);
    // The preparer holds every permission and still may not authorize this application.
    assertEquals(
        List.of("INDEPENDENT_AUTHORIZER_REQUIRED"),
        approve(path, "mifos", 409).jsonPath().getList("blockers"));
    long role =
        api.post("/v1/roles", Map.of("name", "No opening privileges", "description", "Synthetic"));
    String denied = user(api, role);
    approve(path, denied, 403);
    api.call(denied, "POST", path + "/submit", Map.of("expectedRevision", 1), 403);
    api.call(denied, "GET", APPLICATIONS, null, 403);
    // Each attestation is required, and only as an explicit true.
    var body = new HashMap<String, Object>(Map.of("expectedRevision", 1));
    api.call(api.checker, "POST", path + "/approve", body, 400);
    body.put("customerComplianceConfirmed", true);
    body.put("beneficiaryReviewConfirmed", true);
    body.put("contractSignatureConfirmed", false);
    api.call(api.checker, "POST", path + "/approve", body, 400);
    body.put("contractSignatureConfirmed", true);
    body.put("expectedRevision", 2);
    api.call(api.checker, "POST", path + "/approve", body, 409);
  }

  private void submittedContentIsFrozen(String path) {
    var change = request(fixture, fixture.note(), false, "unused");
    change.remove("requestKey");
    for (var response :
        List.of(
            api.call("PUT", path + "?expectedRevision=1", change.toString(), 409),
            api.call(
                "POST",
                path + "/beneficiaries?expectedRevision=1",
                beneficiary("Late", "B", 1),
                409),
            api.call("POST", path + "/contracts", versions(1, 1, 1), 409),
            api.call("POST", path + "/contracts/1/document", Map.of("documentId", 1), 409)))
      assertEquals("APPLICATION_NOT_EDITABLE", response.jsonPath().getString("code"));
    var returned = Map.of("expectedRevision", 1, "reason", "Synthetic correction");
    assertEquals(
        "DRAFT",
        api.call(api.checker, "POST", path + "/return", returned, 200)
            .jsonPath()
            .getString("applicationStatus"));
    submit(path);
    var events = api.call("GET", path + "/audit", null, 200).jsonPath();
    assertEquals(
        List.of(
            "APPLICATION_CREATED",
            "CONTRACT_DOCUMENT_LINKED",
            "APPLICATION_SUBMITTED",
            "APPLICATION_RETURNED",
            "APPLICATION_SUBMITTED"),
        events.getList("event"));
    assertEquals("Synthetic correction", events.getString("[3].detail.reason"));
  }

  /** Each refusal happens at a different depth of the native opening. */
  private void refusalsRollBack(String path) {
    api.call(
        "PUT",
        "/v1/permissions",
        Map.of("permissions", Map.of("ACTIVATE_FIXEDDEPOSITACCOUNT", true)),
        200);
    api.call("PUT", "/v1/configurations/name/maker-checker", Map.of("enabled", true), 200);
    // The native checker would finish the activation later, outside the opening transaction. A
    // super user bypasses native maker-checker, so this authorizer holds exact permissions.
    String authorizer = authorizer();
    var held = approve(path, authorizer, 409).jsonPath();
    assertEquals(List.of("NATIVE_APPROVAL_REQUIRED"), held.getList("blockers"));
    api.call("PUT", "/v1/configurations/name/maker-checker", Map.of("enabled", false), 200);
    executeSqlInDefaultTenant(
        "UPDATE acc_gl_financial_activity_account SET financial_activity_type=201;");
    assertEquals(
        List.of("FUNDING_CLEARING_ACCOUNT_MISSING"),
        approve(path, api.checker, 409).jsonPath().getList("blockers"));
    executeSqlInDefaultTenant(
        "UPDATE acc_gl_financial_activity_account SET financial_activity_type=200;");
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT count(*) FROM m_savings_account WHERE deposit_type_enum=200"));
    assertEquals(
        "PENDING_AUTHORIZATION",
        api.call("GET", path, null, 200).jsonPath().getString("applicationStatus"));
  }

  private String authorizer() {
    long role =
        api.post("/v1/roles", Map.of("name", "Investment authorizer", "description", "Synthetic"));
    var permissions = new HashMap<String, Boolean>();
    for (String code :
        List.of(
            "READ_INVESTMENT_APPLICATION",
            "APPROVE_INVESTMENT_APPLICATION",
            "READ_SAVINGS_ACCOUNT_RELATIONSHIP",
            "READ_INVESTMENT_PRODUCT_POLICY",
            "READ_INVESTMENT_RATE",
            "CREATE_FIXEDDEPOSITACCOUNT",
            "APPROVE_FIXEDDEPOSITACCOUNT",
            "ACTIVATE_FIXEDDEPOSITACCOUNT")) permissions.put(code, true);
    api.call("PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", permissions), 200);
    return user(api, role);
  }

  private JsonPath simultaneousApprovalsOpenOneAccount(String path) throws Exception {
    try (var workers = Executors.newFixedThreadPool(4)) {
      var start = new CountDownLatch(1);
      Callable<Response> attempt =
          () -> {
            start.await();
            return approve(path, api.checker, -1);
          };
      var attempts = IntStream.range(0, 4).mapToObj(i -> workers.submit(attempt)).toList();
      start.countDown();
      JsonPath opened = null;
      for (var one : attempts) {
        var response = one.get(60, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response::asString);
        var current = response.jsonPath();
        if (opened != null)
          assertEquals(opened.getLong("nativeAccountId"), current.getLong("nativeAccountId"));
        opened = current;
      }
      assertEquals("ACTIVE", opened.getString("lifecycle"));
      assertEquals("FUNDED", opened.getString("fundingStatus"));
      assertEquals(
          "1",
          querySingleValueInDefaultTenant("SELECT count(*) FROM m_account_transfer_transaction"));
      return opened;
    }
  }

  private void ledgerMatches(JsonPath note, JsonPath cede) {
    assertBalance(fixture.mainAccount(), "300.00");
    assertBalance(note.getLong("nativeAccountId"), "400.00");
    assertBalance(cede.getLong("nativeAccountId"), "300.00");
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT count(*) FROM (SELECT transaction_id FROM acc_gl_journal_entry GROUP BY transaction_id"
                + " HAVING SUM(CASE WHEN type_enum=1 THEN amount ELSE -amount END)<>0) unbalanced"));
    // Each product credits its own control account.
    for (var investment : List.of(note, cede))
      assertEquals(
          "1",
          querySingleValueInDefaultTenant(
              "SELECT count(*) FROM acc_gl_journal_entry j JOIN acc_product_mapping m ON m.gl_account_id=j.account_id"
                  + " AND m.product_type=2 AND m.financial_account_type=2 AND m.product_id="
                  + investment.getLong("productId")
                  + " WHERE j.type_enum=1 AND j.entity_id="
                  + investment.getLong("nativeAccountId")));
  }

  private static void assertBalance(long account, String expected) {
    assertEquals(
        0,
        new BigDecimal(expected)
            .compareTo(
                new BigDecimal(
                    querySingleValueInDefaultTenant(
                        "SELECT account_balance_derived FROM m_savings_account WHERE id="
                            + account))));
  }

  private void insufficientFundsNeverOpen() {
    String path = prepared(fixture.note(), false, 5000);
    submit(path);
    String before = api.financial();
    assertEquals(
        List.of("INSUFFICIENT_AVAILABLE_FUNDS"),
        approve(path, api.checker, 409).jsonPath().getList("blockers"));
    assertEquals(before, api.financial());
  }

  private void portfolioIsScopedAndFiltered(String note, String cede) {
    String list = APPLICATIONS + "?clientId=" + api.client;
    assertEquals(3, api.call("GET", list, null, 200).jsonPath().getInt("totalFilteredRecords"));
    assertEquals(
        List.of(cede.substring(cede.lastIndexOf('/') + 1)),
        api.call("GET", list + "&investmentType=CEDE&status=ACTIVE", null, 200)
            .jsonPath()
            .getList("pageItems.applicationId"));
    var page = api.call("GET", list + "&limit=1&offset=2", null, 200).jsonPath();
    assertEquals(3, page.getInt("totalFilteredRecords"));
    assertEquals(1, page.getList("pageItems").size());
    // The product filter offers both products although this page shows one investment.
    assertEquals(
        java.util.Set.of(fixture.note(), fixture.cede()),
        java.util.Set.copyOf(page.getList("products.productId", Long.class)));
    String maturity = LocalDate.parse(DATE).plusDays(90).toString();
    assertEquals(
        2,
        api.call("GET", list + "&maturityFrom=" + maturity + "&maturityTo=" + maturity, null, 200)
            .jsonPath()
            .getInt("totalFilteredRecords"));
    assertEquals(
        0,
        api.call("GET", APPLICATIONS + "?clientId=" + fixture.otherClient(), null, 200)
            .jsonPath()
            .getInt("totalFilteredRecords"));
    for (String invalid : List.of("&status=OPEN", "&limit=101", "&orderBy=id", "&maturityFrom=1"))
      api.call("GET", list + invalid, null, 400);
    executeSqlInDefaultTenant(
        "UPDATE m_investment_application SET tenant_identifier='other-tenant' WHERE id=%s;",
        note.substring(note.lastIndexOf('/') + 1));
    assertEquals(2, api.call("GET", list, null, 200).jsonPath().getInt("totalFilteredRecords"));
    executeSqlInDefaultTenant(
        "UPDATE m_investment_application SET tenant_identifier='default' WHERE tenant_identifier='other-tenant';");
  }

  private void openedInvestmentReachesServicing(String note) {
    var readiness = api.call("GET", note + "/interest/readiness", null, 200).jsonPath();
    for (String cleared :
        List.of(
            "APPLICATION_DRAFT",
            "CONTRACT_AUTHORIZATION_UNVERIFIED",
            "NATIVE_ACTIVATION_FUNDING_UNVERIFIED",
            "NATIVE_ACCOUNT_MISSING_OR_UNVERIFIED"))
      assertFalse(readiness.getList("blockers").contains(cleared), cleared);
    assertTrue(readiness.getList("blockers").contains("TAX_INTEGRATION_UNVERIFIED"));
  }
}
