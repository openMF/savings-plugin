/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.prospect.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * GET /v2/prospects on a real Fineract with the plugin and its Liquibase schema. Pending loan
 * applications alone never appear as prospects; registrations written by the prospect producer do,
 * with stage progress, pending credits, office scope, filters and pagination.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProspectsApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String PROSPECTS = "/v2/prospects";
  private static final String PASSWORD = "Prospect#Search42";
  private static final String DATE = "2026-01-05";
  private static final Set<String> FIELDS =
      Set.of(
          "prospectId",
          "externalRef",
          "displayName",
          "officeId",
          "clientId",
          "registrationStatus",
          "createdAt",
          "submittedAt",
          "lastUpdatedAt",
          "currentStage",
          "lastCompletedStage",
          "stoppedAtStage",
          "pendingCreditCount");

  private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  private final AtomicInteger users = new AtomicInteger();

  private long region;
  private long branch;
  private long sibling;
  private long client;
  private String reader;
  private String clientReader;
  private Response beforeRegistration;
  private long registrationsBefore;

  @BeforeAll
  void seed() {
    region = office("Prospect Region", 1);
    branch = office("Prospect Branch", region);
    sibling = office("Prospect Sibling", 1);
    client =
        post(
            "/v1/clients",
            dated(
                "officeId",
                branch,
                "legalFormId",
                1,
                "firstname",
                "Synthetic",
                "lastname",
                "Prospect " + suffix,
                "active",
                true,
                "activationDate",
                DATE));
    final long product = loanProduct();
    loanApplication(product);
    loanApplication(product);
    final long approved = loanApplication(product);
    call(
        "mifos",
        "POST",
        "/v1/loans/" + approved + "?command=approve",
        dated("approvedOnDate", DATE, "expectedDisbursementDate", "2026-01-10"),
        200);

    reader = user(region, "READ_PROSPECT");
    clientReader = user(region, "READ_CLIENT");

    // The reported symptom: loan applications exist, no prospect registration does.
    registrationsBefore = Long.parseLong(count("m_prospect_registration"));
    beforeRegistration = call("mifos", "GET", PROSPECTS, null, 200);

    registration("P1", branch, client, "IN_PROGRESS", "2026-09-01 08:00:00", "2026-09-01 10:00:00");
    executeSqlInDefaultTenant(
        "UPDATE m_prospect_registration SET submitted_on_utc = TIMESTAMP '2026-09-01 08:30:00',"
            + " assigned_user_id = 1 WHERE external_ref = %s;",
        ref("P1"));
    stage("P1", 1, "COMMERCIAL_REGISTRATION", "COMPLETED", "2026-09-01 08:30:00");
    stage("P1", 2, "KYC_LEVEL_1", "IN_PROGRESS", "2026-09-01 09:00:00");
    registration(
        "P2", branch, null, "PENDING", "2026-09-02 23:59:59.999", "2026-09-02 23:59:59.999");
    registration("P3", region, null, "SUBMITTED", "2026-09-03 00:00:00", "2026-09-03 00:00:00");
    stage("P3", 1, "COMMERCIAL_REGISTRATION", "COMPLETED", "2026-09-03 01:00:00");
    stage("P3", 2, "KYC_LEVEL_1", "COMPLETED", "2026-09-03 02:00:00");
    stage("P3", 3, "KYC_LEVEL_1", "IN_PROGRESS", "2026-09-03 03:00:00");
    registration("P4", sibling, null, "PENDING", "2026-09-04 00:00:00", "2026-09-04 00:00:00");
  }

  @Test
  void pendingLoanApplicationsAloneNeverBecomeProspects() {
    final JsonPath body = beforeRegistration.jsonPath();
    assertEquals(registrationsBefore, body.getLong("totalFilteredRecords"));
    assertEquals(registrationsBefore, body.getList("pageItems").size());
    assertEquals(0L, registrationsBefore, "No production code writes m_prospect_registration");
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_loan WHERE client_id = "
                + client
                + " AND loan_status_id = 100"));
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_permission WHERE code = 'READ_PROSPECT'"));
  }

  @Test
  void registrationsAppearWithStageProgressAndPendingCredits() {
    final JsonPath body = search(reader, "").jsonPath();
    assertEquals(3, body.getInt("totalFilteredRecords"));
    assertEquals(List.of(ref("P3"), ref("P2"), ref("P1")), refs(body));

    final Map<String, Object> linked = item(body, "P1");
    assertEquals(FIELDS, linked.keySet());
    assertEquals("Prospect P1", linked.get("displayName"));
    assertEquals(branch, ((Number) linked.get("officeId")).longValue());
    assertEquals(client, ((Number) linked.get("clientId")).longValue());
    assertEquals("IN_PROGRESS", linked.get("registrationStatus"));
    assertEquals("2026-09-01T08:00Z", linked.get("createdAt"));
    assertEquals("2026-09-01T08:30Z", linked.get("submittedAt"));
    assertEquals("2026-09-01T10:00Z", linked.get("lastUpdatedAt"));
    assertEquals("KYC_LEVEL_1", linked.get("currentStage"));
    assertEquals("COMMERCIAL_REGISTRATION", linked.get("lastCompletedStage"));
    assertEquals("KYC_LEVEL_1", linked.get("stoppedAtStage"));
    assertEquals(2, linked.get("pendingCreditCount"));

    final Map<String, Object> unlinked = item(body, "P2");
    assertNull(unlinked.get("clientId"));
    assertEquals(0, unlinked.get("pendingCreditCount"));
    assertEquals("UNKNOWN", unlinked.get("currentStage"));
    assertEquals("UNKNOWN", unlinked.get("lastCompletedStage"));
    assertEquals("UNKNOWN", unlinked.get("stoppedAtStage"));

    final Map<String, Object> reopened = item(body, "P3");
    assertEquals("KYC_LEVEL_1", reopened.get("currentStage"));
    assertEquals("COMMERCIAL_REGISTRATION", reopened.get("lastCompletedStage"));
    assertEquals("KYC_LEVEL_1", reopened.get("stoppedAtStage"));
  }

  @Test
  void filtersRunOnTheServerWithInclusiveUtcDates() {
    assertEquals(
        List.of(ref("P2")), refs(search(reader, "?registrationStatus=pending").jsonPath()));
    assertEquals(
        List.of(ref("P2")),
        refs(search(reader, "?createdFrom=2026-09-02&createdTo=2026-09-02").jsonPath()));
    assertEquals(List.of(ref("P1")), refs(search(reader, "?clientId=" + client).jsonPath()));
    assertEquals(List.of(ref("P3")), refs(search(reader, "?q=" + suffix + "-P3").jsonPath()));
    assertEquals(
        List.of(ref("P1")),
        refs(
            search(reader, "?lastCompletedStageCode=commercial_registration&officeId=" + branch)
                .jsonPath()));
  }

  @Test
  void paginationCountsEveryMatchBeforeTheRequestedPage() {
    final JsonPath first = search(reader, "?orderBy=createdAt&sortOrder=ASC&limit=2").jsonPath();
    assertEquals(3, first.getInt("totalFilteredRecords"));
    assertEquals(List.of(ref("P1"), ref("P2")), refs(first));
    final JsonPath second =
        search(reader, "?orderBy=createdAt&sortOrder=ASC&limit=2&offset=2").jsonPath();
    assertEquals(3, second.getInt("totalFilteredRecords"));
    assertEquals(List.of(ref("P3")), refs(second));
  }

  @Test
  void officeHierarchyLimitsWhatAUserSees() {
    final JsonPath outside = search(reader, "?officeId=" + sibling).jsonPath();
    assertEquals(0, outside.getInt("totalFilteredRecords"));
    assertEquals(List.of(), outside.getList("pageItems"));
    assertTrue(refs(search("mifos", "?officeId=" + sibling).jsonPath()).contains(ref("P4")));
  }

  @Test
  void readProspectPermissionIsRequired() {
    call(clientReader, "GET", PROSPECTS, null, 403);
  }

  @Test
  void invalidFiltersAreRejected() {
    call(reader, "GET", PROSPECTS + "?registrationStatus=ALL", null, 400);
    call(reader, "GET", PROSPECTS + "?createdFrom=2026-09-03&createdTo=2026-09-02", null, 400);
    call(reader, "GET", PROSPECTS + "?createdTo=02/09/2026", null, 400);
    call(reader, "GET", PROSPECTS + "?limit=201", null, 400);
    call(reader, "GET", PROSPECTS + "?orderBy=assignedUserId", null, 400);
  }

  @Test
  void searchingWritesNothing() {
    final String before = fingerprint();
    search(reader, "");
    search(reader, "?registrationStatus=SUBMITTED&orderBy=pendingCreditCount");
    search("mifos", "");
    assertEquals(before, fingerprint());
  }

  private Response search(final String user, final String query) {
    return call(user, "GET", PROSPECTS + query, null, 200);
  }

  private String ref(final String key) {
    return suffix + "-" + key;
  }

  private List<String> refs(final JsonPath body) {
    final List<String> refs = new ArrayList<>(body.getList("pageItems.externalRef", String.class));
    refs.removeIf(ref -> ref == null || !ref.startsWith(suffix));
    return refs;
  }

  private Map<String, Object> item(final JsonPath body, final String key) {
    final List<Map<String, Object>> items = body.getList("pageItems");
    return items.stream()
        .filter(item -> ref(key).equals(item.get("externalRef")))
        .findFirst()
        .orElseThrow();
  }

  private void registration(
      final String key,
      final long officeId,
      final Long clientId,
      final String status,
      final String createdOn,
      final String modifiedOn) {
    executeSqlInDefaultTenant(
        "INSERT INTO m_prospect_registration (external_ref, office_id, client_id, display_name,"
            + " registration_status, version, created_by, created_on_utc, last_modified_by,"
            + " last_modified_on_utc) VALUES (%s, %s, %s, %s, %s, 1, 1, CAST(%s AS TIMESTAMP), 1,"
            + " CAST(%s AS TIMESTAMP));",
        ref(key), officeId, clientId, "Prospect " + key, status, createdOn, modifiedOn);
  }

  private void stage(
      final String key,
      final long sequence,
      final String stageCode,
      final String status,
      final String occurredOn) {
    executeSqlInDefaultTenant(
        "INSERT INTO m_prospect_stage_event (case_id, sequence_no, stage_code, new_status,"
            + " occurred_on_utc, recorded_on_utc, actor_id, source, event_key)"
            + " SELECT id, %s, %s, %s, CAST(%s AS TIMESTAMP), CAST(%s AS TIMESTAMP), 1,"
            + " 'PROSPECT_PRODUCER', %s FROM m_prospect_registration WHERE external_ref = %s;",
        sequence, stageCode, status, occurredOn, occurredOn, ref(key) + "-" + sequence, ref(key));
  }

  private String count(final String table) {
    return querySingleValueInDefaultTenant("SELECT COUNT(*) FROM " + table);
  }

  private String fingerprint() {
    return querySingleValueInDefaultTenant(
        "SELECT (SELECT COUNT(*) FROM m_prospect_registration) || '/' ||"
            + " (SELECT COUNT(*) FROM m_prospect_stage_event) || '/' ||"
            + " (SELECT COUNT(*) FROM m_loan) || '/' ||"
            + " (SELECT md5(string_agg(row_to_json(p)::text, '|' ORDER BY p.id))"
            + " FROM m_prospect_registration p)");
  }

  private long office(final String name, final long parentId) {
    return post(
        "/v1/offices",
        dated("name", name + " " + suffix, "parentId", parentId, "openingDate", "2026-01-01"));
  }

  private long loanProduct() {
    final List<String> currencies =
        new ArrayList<>(
            call("mifos", "GET", "/v1/currencies", null, 200)
                .jsonPath()
                .getList("selectedCurrencyOptions.code", String.class));
    if (!currencies.contains("USD")) {
      currencies.add("USD");
      call("mifos", "PUT", "/v1/currencies", Map.of("currencies", currencies), 200);
    }
    return post(
        "/v1/loanproducts",
        dated(
            "name", "Prospect credit " + suffix,
            "shortName", "P" + suffix.substring(0, 3),
            "currencyCode", "USD",
            "digitsAfterDecimal", 2,
            "inMultiplesOf", 1,
            "principal", 1000,
            "numberOfRepayments", 12,
            "repaymentEvery", 1,
            "repaymentFrequencyType", 2,
            "interestRatePerPeriod", 1,
            "interestRateFrequencyType", 2,
            "amortizationType", 1,
            "interestType", 0,
            "interestCalculationPeriodType", 1,
            "transactionProcessingStrategyCode", "mifos-standard-strategy",
            "accountingRule", 1,
            "daysInMonthType", 30,
            "daysInYearType", 360,
            "isInterestRecalculationEnabled", false));
  }

  private long loanApplication(final long product) {
    return post(
        "/v1/loans",
        dated(
            "clientId", client,
            "productId", product,
            "loanType", "individual",
            "principal", 1000,
            "loanTermFrequency", 12,
            "loanTermFrequencyType", 2,
            "numberOfRepayments", 12,
            "repaymentEvery", 1,
            "repaymentFrequencyType", 2,
            "interestRatePerPeriod", 1,
            "amortizationType", 1,
            "interestType", 0,
            "interestCalculationPeriodType", 1,
            "transactionProcessingStrategyCode", "mifos-standard-strategy",
            "expectedDisbursementDate", "2026-01-10",
            "submittedOnDate", DATE));
  }

  private String user(final long officeId, final String permission) {
    final int n = users.incrementAndGet();
    final long role =
        post("/v1/roles", Map.of("name", "Prospects " + suffix + n, "description", "WEB-1690"));
    call(
        "mifos",
        "PUT",
        "/v1/roles/" + role + "/permissions",
        Map.of("permissions", Map.of(permission, true)),
        200);
    final String username = "prospects" + suffix + n;
    post(
        "/v1/users",
        Map.of(
            "username",
            username,
            "firstname",
            "Synthetic",
            "lastname",
            "Prospects",
            "email",
            username + "@example.test",
            "officeId",
            officeId,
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

  private long post(final String path, final Object body) {
    return call("mifos", "POST", path, body, 200).jsonPath().getLong("resourceId");
  }

  private Response call(
      final String user,
      final String method,
      final String path,
      final Object body,
      final int expected) {
    final var spec =
        SavingsTestUtils.requestSpecWithAuth(
            getFineractPort(), user, "mifos".equals(user) ? "password" : PASSWORD);
    if (body != null) {
      spec.body(body);
    }
    final Response response =
        given(spec).request(method, SavingsTestUtils.CONTEXT_PATH + "/api" + path);
    assertEquals(
        expected, response.statusCode(), () -> method + " " + path + " " + response.asString());
    return response;
  }

  private static Map<String, Object> dated(final Object... pairs) {
    final Map<String, Object> map = new LinkedHashMap<>();
    for (int index = 0; index < pairs.length; index += 2) {
      map.put((String) pairs[index], pairs[index + 1]);
    }
    map.put("dateFormat", "yyyy-MM-dd");
    map.put("locale", "en");
    return map;
  }
}
