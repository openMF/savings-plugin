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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InvestmentMaturityNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  @Test
  void observesNativeInterestAndReconcilesFailedSettlementWithoutDuplicatingFunds()
      throws Exception {
    var fixture = fixture();
    var api = fixture.api();
    publish(fixture, fixture.note(), false);
    String application = create(fixture, false, "maturity-note");
    String id = application.substring(application.lastIndexOf('/') + 1);
    String date = ProductTransactionNativeHttpIntegrationTest.DATE;
    long nativeId = activate(fixture, 90, 200);
    var maturityDate = LocalDate.parse(date).plusDays(90);
    api.payment =
        api.post(
            "/v1/paymenttypes",
            Map.of("name", "Maturity test payment", "description", "Synthetic", "position", 1));
    // Only 50 fits under the Main Account maximum of 55,000,000, so it cannot take the proceeds.
    String room =
        querySingleValueInDefaultTenant(
            "SELECT 55000000-50-account_balance_derived FROM m_savings_account WHERE id="
                + fixture.mainAccount());
    move(fixture, "deposit", room, date);
    assertEquals(
        "300|100.000000",
        querySingleValueInDefaultTenant(
            """
        SELECT status_enum || '|' || account_balance_derived FROM m_savings_account WHERE id=%d
        """
                .formatted(nativeId)));
    var unrelated =
        api.call("GET", application + "/maturity/settlement-preview", null, 200).jsonPath();
    assertNull(unrelated.get("observedFundedPrincipal"));
    link(fixture, id, nativeId, maturityDate);
    var shortRequest = request(fixture, fixture.note(), false, "native-interest-short");
    shortRequest.addProperty("termDays", 30);
    String shortId =
        api.call("POST", APPLICATIONS, shortRequest.toString(), 200)
            .jsonPath()
            .getString("applicationId");
    String shortPath = APPLICATIONS + "/" + shortId;
    var shortMaturity = LocalDate.parse(date).plusDays(30);
    long shortNativeId = activate(fixture, 30, 100);
    link(fixture, shortId, shortNativeId, shortMaturity);
    var projection = api.call("GET", shortPath + "/interest/schedule", null, 200).jsonPath();
    var grossProjection = sum(projection.getList("periods", Map.class), "projectedGrossInterest");
    var preview =
        api.call("GET", application + "/maturity/settlement-preview", null, 200).jsonPath();
    assertEquals("NOT_DUE", preview.getString("status.maturityStatus"));
    assertEquals(
        0,
        BigDecimal.valueOf(100)
            .compareTo(new BigDecimal(preview.getString("observedFundedPrincipal"))));
    assertNull(preview.get("netSettlementAmount"));
    var renewal = api.call("GET", application + "/renewals/current", null, 200).jsonPath();
    assertEquals("NONE", renewal.getString("mode"));
    assertEquals(0, renewal.getInt("remainingRenewals"));

    Integer configurationId =
        api.call("GET", "/v1/configurations", null, 200)
            .jsonPath()
            .get("globalConfiguration.find { it.name == 'enable-business-date' }.id");
    assertNotNull(configurationId);
    api.call("PUT", "/v1/configurations/" + configurationId, Map.of("enabled", true), 200);
    Integer job =
        api.call("GET", "/v1/jobs", null, 200)
            .jsonPath()
            .get("find { it.displayName == 'Update Deposit Accounts Maturity details' }.jobId");
    assertNotNull(job);
    businessDate(api, shortMaturity);
    assertEquals("success", runJob(api, job));
    assertEquals(
        "800",
        querySingleValueInDefaultTenant(
            "SELECT status_enum FROM m_savings_account WHERE id=" + shortNativeId));
    var postings =
        api.call("GET", shortPath + "/interest/postings", null, 200)
            .jsonPath()
            .getList("$", Map.class);
    assertFalse(postings.isEmpty());
    assertTrue(
        postings.stream()
            .allMatch(
                t ->
                    "INTEREST_POSTING".equals(t.get("type"))
                        && Boolean.FALSE.equals(t.get("reversed"))
                        && t.get("id") != null));
    var actual = sum(postings, "amount");
    assertTrue(actual.signum() > 0);
    assertTrue(
        grossProjection.subtract(actual).abs().compareTo(new BigDecimal("0.02")) <= 0,
        () -> "Projection " + grossProjection + ", native posted interest " + actual);
    assertEquals("[]", api.call("GET", shortPath + "/interest/payouts", null, 200).asString());

    businessDate(api, maturityDate);
    String beforeFailedJob = api.financial();
    assertEquals("failed", runJob(api, job));
    var failed = observe(application + "/maturity/reconcile", "missing-clearing-account");
    assertEquals(200, failed.statusCode(), failed::asString);
    assertTrue(
        failed
            .jsonPath()
            .getList("assessment.status.blockers")
            .contains("NATIVE_SAVINGS_TRANSFER_CLEARING_GL_UNVERIFIED"));
    assertTrue(failed.jsonPath().getList("assessment.maturityTransferCandidates").isEmpty());
    assertEquals(beforeFailedJob, api.financial());

    api.post(
        "/v1/financialactivityaccounts",
        Map.of("financialActivityId", 200, "glAccountId", api.suspense));
    assertEquals("failed", runJob(api, job));
    assertEquals(
        "300",
        querySingleValueInDefaultTenant(
            "SELECT status_enum FROM m_savings_account WHERE id=" + nativeId));
    String afterNative = api.financial();
    assertEquals(beforeFailedJob, afterNative);
    var evidence = observe(application + "/maturity/reconcile", "native-job-observation");
    assertEquals(200, evidence.statusCode(), evidence::asString);
    var report = evidence.jsonPath();
    assertEquals("DUE", report.getString("assessment.status.maturityStatus"));
    assertEquals("REVIEW_REQUIRED", report.getString("assessment.status.decision"));
    assertTrue(
        report
            .getList("assessment.status.blockers")
            .contains("MAIN_ACCOUNT_CREDIT_POLICY_UNVERIFIED"));
    assertFalse(
        report
            .getList("assessment.status.blockers")
            .contains("NATIVE_SAVINGS_TRANSFER_CLEARING_GL_UNVERIFIED"));
    assertTrue(report.getList("assessment.maturityTransferCandidates").isEmpty());
    assertTrue(report.getList("assessment.interestEvidence").isEmpty());
    assertEquals(
        report.getLong("id"),
        observe(application + "/maturity/reconcile", "native-job-observation")
            .jsonPath()
            .getLong("id"));
    var diagnostic =
        Integer.parseInt(
            querySingleValueInDefaultTenant("SELECT id FROM job WHERE short_name='IN_SERV'"));
    assertEquals("failed", runJob(api, diagnostic));
    long serviceRole =
        api.post(
            "/v1/roles",
            Map.of(
                "name",
                "Investment diagnostic service",
                "description",
                "Synthetic role with only the scheduler diagnostic permission"));
    api.call(
        "PUT",
        "/v1/roles/" + serviceRole + "/permissions",
        Map.of("permissions", Map.of("RUN_INVESTMENT_SERVICING_DIAGNOSTIC", true)),
        200);
    String systemUser =
        querySingleValueInDefaultTenant("SELECT id FROM m_appuser WHERE username='system'");
    api.call("PUT", "/v1/users/" + systemUser, Map.of("roles", List.of(serviceRole)), 200);
    assertEquals("success", runJob(api, diagnostic));
    assertEquals("success", runJob(api, diagnostic));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_investment_servicing_audit WHERE action='SCHEDULED_RECONCILE'"));
    assertEquals(afterNative, api.financial());

    // With room under the maximum the native job settles once, and repeating it moves nothing.
    move(fixture, "withdrawal", "1000", maturityDate.toString());
    assertEquals("success", runJob(api, job));
    String settled = api.financial();
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_account_transfer_transaction t JOIN m_account_transfer_details d"
                + " ON d.id=t.account_transfer_details_id WHERE d.from_savings_account_id="
                + nativeId
                + " AND d.to_savings_account_id="
                + fixture.mainAccount()));
    assertEquals("success", runJob(api, job));
    assertEquals(settled, api.financial());
  }

  private static long activate(Fixture fixture, int term, int instruction) {
    var api = fixture.api();
    String date = ProductTransactionNativeHttpIntegrationTest.DATE;
    var payload =
        new HashMap<String, Object>(
            Map.ofEntries(
                Map.entry("clientId", api.client), Map.entry("productId", fixture.note()),
                Map.entry("submittedOnDate", date), Map.entry("depositAmount", 100),
                Map.entry("depositPeriod", term), Map.entry("depositPeriodFrequencyId", 0),
                Map.entry("transferInterestToSavings", false),
                    Map.entry("maturityInstructionId", instruction),
                Map.entry("dateFormat", "yyyy-MM-dd"), Map.entry("locale", "en")));
    if (instruction == 200) payload.put("transferToSavingsId", fixture.mainAccount());
    long id = api.post("/v1/fixeddepositaccounts", payload);
    String root = "/v1/fixeddepositaccounts/" + id;
    api.call(
        "POST",
        root + "?command=approve",
        Map.of("approvedOnDate", date, "dateFormat", "yyyy-MM-dd", "locale", "en"),
        200);
    api.call(
        "POST",
        root + "?command=activate",
        Map.of("activatedOnDate", date, "dateFormat", "yyyy-MM-dd", "locale", "en"),
        200);
    return id;
  }

  private static void move(Fixture fixture, String command, String amount, String date) {
    fixture
        .api()
        .call(
            "POST",
            "/v1/savingsaccounts/" + fixture.mainAccount() + "/transactions?command=" + command,
            Map.of(
                "transactionDate",
                date,
                "transactionAmount",
                new BigDecimal(amount),
                "paymentTypeId",
                fixture.api().payment,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"),
            200);
  }

  private static void link(Fixture fixture, String id, long nativeId, LocalDate maturity) {
    // Model the trusted metadata a future activation workflow must supply. Ledger data is native.
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_investment_servicing_cycle(tenant_identifier,application_id,cycle_number,
          native_account_id,main_account_id,application_revision,policy_revision,rate_version,agreed_principal,expected_maturity_date)
        VALUES ('default',%s,0,%s,%s,1,1,1,100,%s);
        """,
        id, nativeId, fixture.mainAccount(), maturity);
  }

  private static BigDecimal sum(List<Map> rows, String field) {
    return rows.stream()
        .map(row -> new BigDecimal(row.get(field).toString()))
        .reduce(BigDecimal.ZERO, BigDecimal::add);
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

  private static String runJob(ProductTransactionNativeHttpIntegrationTest api, int id)
      throws InterruptedException {
    String where = " FROM job_run_history WHERE job_id=" + id;
    String previous = querySingleValueInDefaultTenant("SELECT COALESCE(MAX(id),0)" + where);
    api.call("POST", "/v1/jobs/" + id + "?command=executeJob", "{}", 202);
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(50);
    do {
      String status =
          querySingleValueInDefaultTenant(
              "SELECT LOWER(status)" + where + " AND id>" + previous + " ORDER BY id DESC LIMIT 1");
      if (!status.isEmpty()) return status;
      Thread.sleep(300);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("No native scheduler result for job " + id);
  }
}
