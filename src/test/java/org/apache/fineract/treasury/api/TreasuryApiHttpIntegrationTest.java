/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.apache.fineract.treasury.service.TreasuryFixtures;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The signature workflow over HTTP on a real Fineract, in a tenant of its own, with separately
 * authenticated users. Every test runs on its own business date, so each starts with unused limits.
 * Limits, people and accounts are synthetic, and nothing is connected to a bank.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TreasuryApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final String TENANT = "web1704";
  private static final String DATABASE = "fineract_" + TENANT;
  private static final String PASSWORD = "Treasury#Limits42";
  private static final String TRANSACTIONS = "/v2/treasury/transactions";
  private static final String BATCHES = "/v2/treasury/batches";
  private static final String REQUESTS = "/v2/treasury/authorizations";
  private static final String EXCEPTIONS = "/v2/treasury/exceptions";
  private static final String PROCESSING = "/v2/treasury/processing";
  private static final String RUNS = PROCESSING + "/runs";
  private static final String VERSIONS = "/v2/treasury/configuration/versions";

  private final AtomicInteger numbers = new AtomicInteger();
  private int day;
  private String today;
  private long north;
  private long client;
  private String accounting;

  @BeforeAll
  void tenant() {
    command("createdb", "-U", "postgres", DATABASE);
    command(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d "
            + DATABASE);
    command(
        "psql",
        "-U",
        "postgres",
        "-v",
        "ON_ERROR_STOP=1",
        "-d",
        "fineract_tenants",
        "-c",
        """
        WITH source AS (
          SELECT c.* FROM tenant_server_connections c JOIN tenants t ON t.oltp_id = c.id
          WHERE t.identifier = 'default'
        ), connection AS (
          INSERT INTO tenant_server_connections (schema_server, schema_name, schema_server_port,
            schema_username, schema_password, schema_connection_parameters, master_password_hash,
            pool_initial_size, pool_min_idle, pool_max_active, auto_update)
          SELECT schema_server, '%s', schema_server_port, schema_username, schema_password,
            schema_connection_parameters, master_password_hash, 1, 1, 8, auto_update FROM source
          RETURNING id
        )
        INSERT INTO tenants (identifier, name, timezone_id, oltp_id, report_id)
          SELECT '%s', 'Treasury test tenant', '%s', id, id FROM connection
        """
            .formatted(DATABASE, TENANT, TreasuryFixtures.TIMEZONE));
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("tenant", TENANT)
        .get(SavingsTestUtils.CONTEXT_PATH + "/api/v1/legal-figure-test-tenant")
        .then()
        .statusCode(204);
    sql("UPDATE c_configuration SET enabled = true WHERE name = 'enable-business-date'");
    // Fineract gives each job a key per tenant at startup. This tenant came later with cloned rows,
    // so its keys are set here; the scheduler records a run under them.
    String number =
        command(
                "psql",
                "-U",
                "postgres",
                "-tA",
                "-d",
                "fineract_tenants",
                "-c",
                "SELECT id FROM tenants WHERE identifier = '" + TENANT + "'")
            .trim();
    sql(
        "UPDATE job SET job_key = name || 'JobDetail"
            + number
            + " _ DEFAULT' WHERE short_name IN ('TR_AGENT', 'TR_EOD')");

    var currencies =
        new ArrayList<>(
            call("mifos", "GET", "/v1/currencies", null, 200)
                .getList("selectedCurrencyOptions.code", String.class));
    for (String currency : List.of("MXN", "USD"))
      if (!currencies.contains(currency)) currencies.add(currency);
    call("mifos", "PUT", "/v1/currencies", Map.of("currencies", currencies), 200);
    north =
        create("/v1/offices", dated("name", "North", "parentId", 1, "openingDate", "2020-01-01"));
    client =
        create(
            "/v1/clients",
            dated(
                "officeId",
                1,
                "legalFormId",
                1,
                "firstname",
                "Synthetic",
                "lastname",
                "Customer",
                "active",
                true,
                "activationDate",
                "2020-01-02"));

    user(
        "maker",
        1,
        "CREATE_TREASURY_TRANSACTION",
        "CREATE_TREASURY_BATCH",
        "UPDATE_TREASURY_CONFIGURATION");
    user("checker", 1, "APPROVE_TREASURY_BATCH", "APPROVE_TREASURY_CONFIGURATION");
    user("executive", 1, "APPROVE_TREASURY_EXCEPTION");
    // Holds every right to sign, so that only segregation of duties can stop this user.
    user(
        "allrounder",
        1,
        "CREATE_TREASURY_TRANSACTION",
        "CREATE_TREASURY_BATCH",
        "APPROVE_TREASURY_BATCH",
        "APPROVE_TREASURY_EXCEPTION",
        "READ_CLIENT");
    user(
        "supervisor",
        1,
        "CREATE_TREASURY_BATCH",
        "PROCESS_TREASURY_BATCH",
        "EXECUTE_TREASURY_PROCESSING",
        "RECOVER_TREASURY_PROCESSING");
    user("northern", north, "APPROVE_TREASURY_BATCH", "APPROVE_TREASURY_EXCEPTION");
    role("unauthorized", 1, List.of("READ_CLIENT"));
    accounting = accounting();
  }

  @BeforeEach
  void aNewDay() {
    today = "2026-11-%02d".formatted(++day);
    sql(
        "INSERT INTO m_business_date(type, date, version, created_by, last_modified_by,"
            + " created_on_utc, last_modified_on_utc) VALUES ('BUSINESS_DATE', DATE '"
            + today
            + "', 0, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP) ON CONFLICT (type) DO UPDATE SET"
            + " date = EXCLUDED.date");
    configure(Map.of());
  }

  @Test
  void makerSubmitsAndCheckerApprovesWithinTheLimits() {
    var batch = draft("maker", "100.10", "200.20");
    var limits = call("maker", "GET", BATCHES + "/" + batch.id() + "/limits", null, 200);
    assertEquals("GREEN", limits.getString("risk"));
    assertEquals("STANDARD", limits.getString("requirement"));

    var submitted = submit("maker", batch, null);
    assertEquals("PENDING_CHECKER", submitted.getString("request.status"));
    assertEquals("maker", submitted.getString("request.maker.username"));
    assertEquals(today, submitted.getString("request.businessDate"));
    assertEquals("BANORTE", submitted.getString("request.channel"));
    assertEquals("CUSTOMER", submitted.getString("request.classification"));
    assertEquals("MXN", submitted.getString("request.currencyCode"));
    assertEquals(2, submitted.getInt("request.transactionCount"));
    assertEquals(300.3f, submitted.getFloat("request.amount"));
    assertEquals(List.of("WITHDRAW"), submitted.getList("request.permittedActions"));
    assertNull(submitted.get("authorizedAmount"));

    var inbox =
        call(
            "checker",
            "GET",
            REQUESTS + "?status=PENDING_CHECKER&businessDate=" + today,
            null,
            200);
    assertEquals(1, inbox.getInt("totalFilteredRecords"));
    assertEquals(List.of("APPROVE", "REJECT"), inbox.getList("pageItems[0].permittedActions"));
    long id = inbox.getLong("pageItems[0].id");
    var approved = decide("checker", REQUESTS, id, "approve", null, 200);
    assertEquals("AUTHORIZED", approved.getString("request.status"));
    assertEquals("DRAFT", approved.getString("request.processingStatus"), "nothing was sent");
    assertEquals("checker", approved.getString("checker.user.username"));
    assertEquals(300.3f, approved.getFloat("authorizedAmount"));

    assertEquals(
        "AUTHORIZED|2|" + batch.hash(),
        value(
            "SELECT status || '|' || (SELECT count(DISTINCT u) FROM unnest(ARRAY[maker_id,"
                + " checker_id]) u) || '|' || content_hash FROM m_treasury_authorization WHERE id"
                + " = "
                + id));
    var history = call("checker", "GET", REQUESTS + "/" + id + "/history", null, 200);
    assertEquals(List.of("maker", "maker", "checker"), history.getList("actor.username"));
    assertEquals("AUTHORIZED", history.getString("[2].toStatus"));
    assertEquals("GREEN", history.getString("[2].details.risk"));
    call("checker", "POST", REQUESTS + "/" + id + "/approve", decision(batch.hash(), null), 409);
  }

  @Test
  void aRejectionNeedsAReasonAndReleasesTheMovements() {
    var batch = draft("maker", "50");
    long id = submit("maker", batch, null).getLong("request.id");
    call("checker", "POST", REQUESTS + "/" + id + "/reject", decision(batch.hash(), null), 400);
    call("checker", "POST", REQUESTS + "/" + id + "/reject", decision(batch.hash(), " "), 400);
    var rejected = decide("checker", REQUESTS, id, "reject", "Wrong beneficiary", 200);
    assertEquals("REJECTED", rejected.getString("request.status"));
    assertEquals("Wrong beneficiary", rejected.getString("checker.reason"));
    decide("checker", REQUESTS, id, "approve", null, 409);

    long movement = batch.movements().getFirst();
    var released = call("maker", "GET", TRANSACTIONS + "/" + movement, null, 200);
    assertEquals("DRAFT", released.getString("processingStatus"));
    call(
        "maker",
        "POST",
        TRANSACTIONS + "/" + movement + "/cancel",
        Map.of("version", released.getLong("version"), "reason", "Recorded again"),
        200);
    var corrected = draft("maker", "55");
    assertNotEquals(batch.hash(), corrected.hash());
    assertEquals(
        "UNSUBMITTED",
        call("maker", "GET", BATCHES + "/" + corrected.id(), null, 200)
            .getString("authorizationStatus"),
        "a correction needs its own signatures");
  }

  @Test
  void nobodySignsTheirOwnBatchWhateverTheirPermissions() {
    var batch = draft("allrounder", "50");
    var own = submit("allrounder", batch, null);
    assertEquals(List.of("WITHDRAW"), own.getList("request.permittedActions"));
    long id = own.getLong("request.id");
    assertEquals(
        "error.msg.treasury.self.approval",
        decide("allrounder", REQUESTS, id, "approve", null, 403)
            .getString("errors[0].userMessageGlobalisationCode"));
    assertEquals(
        "PENDING_CHECKER", value("SELECT status FROM m_treasury_authorization WHERE id = " + id));
    assertEquals(
        "1",
        value(
            "SELECT count(*) FROM m_treasury_audit_event WHERE event_type = 'ATTEMPT_BLOCKED' AND"
                + " resource_type = 'BATCH' AND resource_id = "
                + batch.id()));
    var body = new HashMap<String, Object>(decision(batch.hash(), null));
    body.put("checkerId", 1);
    call("checker", "POST", REQUESTS + "/" + id + "/approve", body, 400);
  }

  @Test
  void aWarningNeedsAReinforcedReview() {
    var batch = draft("maker", "1000", "500.50");
    var submitted = submit("maker", batch, null);
    assertEquals("AMBER", submitted.getString("request.risk"));
    assertEquals("REINFORCED", submitted.getString("request.requirement"));
    assertEquals(List.of("WARNING_AMOUNT_REACHED"), submitted.getList("request.reasons"));
    long id = submitted.getLong("request.id");
    decide("checker", REQUESTS, id, "approve", null, 400);
    assertEquals(
        "AUTHORIZED",
        decide("checker", REQUESTS, id, "approve", "Compared with the contracts", 200)
            .getString("request.status"));
  }

  @Test
  void aLimitIsExceededOnlyWithThreeSignatures() {
    var batch = draft("maker", "1000.01");
    var body = Map.of("version", 0);
    var missing = call("maker", "POST", BATCHES + "/" + batch.id() + "/submit", body, 400);
    assertEquals("exceptionReason", missing.getString("errors[0].parameterName"));
    var submitted = submit("maker", batch, "Agreed with the customer");
    assertEquals("RED", submitted.getString("request.risk"));
    assertTrue(submitted.getBoolean("request.exceptionRequired"));
    long id = submitted.getLong("request.id");
    call("executive", "POST", EXCEPTIONS + "/" + id + "/approve", decision(batch.hash(), "x"), 409);
    assertEquals(
        0,
        call("executive", "GET", EXCEPTIONS + "?businessDate=" + today, null, 200)
            .getInt("totalFilteredRecords"));

    var referred = decide("checker", REQUESTS, id, "approve", "Contract reviewed", 200);
    assertEquals("PENDING_EXCEPTION", referred.getString("request.status"));
    decide("checker", EXCEPTIONS, id, "approve", "Mine too", 403);
    var inbox = call("executive", "GET", EXCEPTIONS + "?status=PENDING_EXCEPTION", null, 200);
    assertEquals("Agreed with the customer", inbox.getString("pageItems[0].exceptionReason"));
    assertEquals(
        List.of("APPROVE_EXCEPTION", "REJECT_EXCEPTION"),
        inbox.getList("pageItems[0].permittedActions"));
    call(
        "executive", "POST", EXCEPTIONS + "/" + id + "/approve", decision(batch.hash(), null), 400);
    var approved = decide("executive", EXCEPTIONS, id, "approve", "Single payout", 200);
    assertEquals("AUTHORIZED", approved.getString("request.status"));
    assertEquals("executive", approved.getString("exceptionApprover.user.username"));
    var exceeded = "limits.find { it.limit == 'TRANSACTION' }.";
    assertEquals("EXCEEDED", approved.getString(exceeded + "outcome"));
    assertEquals(1000.01f, approved.getFloat(exceeded + "evaluated"));
    assertEquals(1000f, approved.getFloat(exceeded + "maximum"));

    var other = draft("maker", "1000.02");
    long refused = submit("maker", other, "Also agreed").getLong("request.id");
    decide("checker", REQUESTS, refused, "approve", "Reviewed", 200);
    assertEquals(
        "REJECTED",
        decide("executive", EXCEPTIONS, refused, "reject", "Too much for one day", 200)
            .getString("request.status"));
  }

  @Test
  void aFinalLimitAndAMissingLimitStopTheBatch() {
    var batch = draft("maker", "5000.01");
    var preview = call("maker", "GET", BATCHES + "/" + batch.id() + "/limits", null, 200);
    assertNull(preview.get("requirement"));
    var blocked =
        call(
            "maker",
            "POST",
            BATCHES + "/" + batch.id() + "/submit",
            Map.of("version", 0, "exceptionReason", "Please"),
            403);
    assertEquals(
        "error.msg.treasury.limit.exceeded",
        blocked.getString("errors[0].userMessageGlobalisationCode"));

    Map<String, Object> incomplete = new HashMap<>();
    incomplete.put("dailyLimits", null);
    long base = version();
    assertEquals(
        "dailyLimits",
        propose(base, incomplete, 400).getString("errors[0].parameterName"),
        "an incomplete proposal is refused");
    // As left by a configuration that was approved before daily limits existed.
    String json = TreasuryFixtures.json(incomplete).replace("'", "''");
    sql(
        "INSERT INTO m_treasury_configuration_version(version, status, configuration_json,"
            + " configuration_hash, maker_id, submitted_at, checker_id, decided_at) SELECT "
            + (base + 1)
            + ", 'APPROVED', j, encode(sha256(convert_to(j, 'UTF8')), 'hex'), 1, now(), 2, now()"
            + " FROM (SELECT '"
            + json
            + "'::text AS j) source");
    var small = draft("maker", "1");
    assertEquals(
        "UNAVAILABLE",
        call("maker", "GET", BATCHES + "/" + small.id() + "/limits", null, 200).getString("risk"));
    assertEquals(
        "error.msg.treasury.limit.not.configured",
        call("maker", "POST", BATCHES + "/" + small.id() + "/submit", Map.of("version", 0), 403)
            .getString("errors[0].userMessageGlobalisationCode"));
  }

  @Test
  void groupsAndCurrenciesStayApartAndPayrollIsNeverSent() {
    long customer = movement("maker", "10", Map.of());
    long supplier = movement("maker", "20", entity("ERP", "SUPPLIER"));
    long payroll = movement("maker", "30", entity("HR", "PAYROLL"));
    long dollars =
        movement(
            "maker",
            "40",
            Map.of("currencyCode", "USD", "sourceAccountReference", "BANORTE-CUSTOMERS-USD"));
    batch("maker", "CUSTOMER_PAYMENTS", List.of(customer, supplier), 403);
    batch("maker", "CUSTOMER_PAYMENTS", List.of(customer, dollars), 403);
    for (String service : List.of("CUSTOMER_PAYMENTS", "SUPPLIER_PAYMENTS"))
      batch("maker", service, List.of(payroll), 403);
    assertEquals(
        "ADMINISTRATIVE",
        call("maker", "GET", TRANSACTIONS + "/" + payroll, null, 200).getString("classification"));

    long mxn = batch("maker", "SUPPLIER_PAYMENTS", List.of(supplier), 200).getLong("id");
    long usd = batch("maker", "CUSTOMER_PAYMENTS_USD", List.of(dollars), 200).getLong("id");
    for (long id : List.of(mxn, usd))
      call("maker", "POST", BATCHES + "/" + id + "/submit", Map.of("version", 0), 200);
    String daily = "limits.find { it.limit == 'DAILY' && it.classification == null }.evaluated";
    var requests =
        call("checker", "GET", REQUESTS + "?currencyCode=USD&businessDate=" + today, null, 200);
    assertEquals(1, requests.getInt("totalFilteredRecords"));
    var detail =
        call("checker", "GET", REQUESTS + "/" + requests.getLong("pageItems[0].id"), null, 200);
    assertEquals(40f, detail.getFloat(daily), "pesos are not added to dollars");
  }

  @Test
  void repeatedAndSimultaneousApprovalsCountOnce() throws Exception {
    var batch = draft("maker", "10");
    long id = submit("maker", batch, null).getLong("request.id");
    var body = new HashMap<String, Object>(decision(batch.hash(), null));
    body.put("idempotencyKey", "approve-" + id);
    var statuses =
        together(5, () -> raw("checker", "POST", REQUESTS + "/" + id + "/approve", body));
    assertTrue(statuses.contains(200), statuses.toString());
    assertTrue(List.of(200, 409).containsAll(statuses), statuses.toString());
    call("checker", "POST", REQUESTS + "/" + id + "/approve", body, 200);
    assertEquals(
        "1",
        value(
            "SELECT count(*) FROM m_treasury_audit_event WHERE resource_type = 'BATCH' AND"
                + " to_status = 'AUTHORIZED' AND resource_id = "
                + batch.id()));
    body.put("reason", "Something else");
    call("checker", "POST", REQUESTS + "/" + id + "/approve", body, 409);
  }

  @Test
  void simultaneousSubmissionsNeverPassTheDailyLimit() throws Exception {
    configure(
        Map.of(
            "dailyLimits.0.warningAmount", 1000,
            "dailyLimits.0.maximumAmount", 1000,
            "authorization.limitExceeded", "PROHIBITED"));
    List<Draft> drafts = new ArrayList<>();
    for (int i = 0; i < 5; i++) drafts.add(draft("maker", "400"));
    for (int round = 0; round < 4; round++) {
      var next = new AtomicInteger();
      together(
          drafts.size(),
          () ->
              raw(
                  "maker",
                  "POST",
                  BATCHES + "/" + drafts.get(next.getAndIncrement()).id() + "/submit",
                  Map.of("version", 0)));
    }
    assertEquals(
        "2|800.000000",
        value(
            "SELECT count(*) || '|' || sum(total_amount) FROM m_treasury_batch WHERE business_date"
                + " = DATE '"
                + today
                + "' AND authorization_status = 'PENDING_CHECKER'"));
    assertEquals(
        "2",
        value(
            "SELECT count(*) FROM m_treasury_limit_evaluation WHERE business_date = DATE '"
                + today
                + "'"));
    var pending = call("checker", "GET", REQUESTS + "?businessDate=" + today, null, 200);
    long id = pending.getLong("pageItems[0].id");
    decide("checker", REQUESTS, id, "reject", "Makes room", 200);
    int submitted = 0;
    for (var draft : drafts)
      if (raw("maker", "POST", BATCHES + "/" + draft.id() + "/submit", Map.of("version", 0))
              .statusCode()
          == 200) submitted++;
    assertEquals(1, submitted, "a rejection returns its amount to the day");
  }

  @Test
  void changedContentDayOrConfigurationNeedsNewSignatures() {
    var altered = draft("maker", "10");
    var outdated = draft("maker", "20");
    long first = submit("maker", altered, null).getLong("request.id");
    long second = submit("maker", outdated, null).getLong("request.id");
    call(
        "checker",
        "POST",
        REQUESTS + "/" + first + "/approve",
        decision("f".repeat(64), null),
        409);
    sql(
        "UPDATE m_treasury_transaction SET destination_account_reference = 'SOMEONE-ELSE' WHERE id"
            + " = "
            + altered.movements().getFirst());
    var detail = call("checker", "GET", REQUESTS + "/" + first, null, 200);
    assertEquals(List.of("CONTENT_CHANGED"), detail.getList("request.problems"));
    assertEquals("RED", detail.getString("request.risk"));
    assertEquals(List.of("REJECT"), detail.getList("request.permittedActions"));
    assertEquals(
        "error.msg.treasury.content.changed",
        decide("checker", REQUESTS, first, "approve", null, 403)
            .getString("errors[0].userMessageGlobalisationCode"));
    configure(Map.of("hostToHost.agentIntervalMinutes", 20));
    assertEquals(
        "error.msg.treasury.configuration.changed",
        decide("checker", REQUESTS, second, "approve", null, 403)
            .getString("errors[0].userMessageGlobalisationCode"));
    aNewDay();
    assertTrue(
        call("checker", "GET", REQUESTS + "/" + second, null, 200)
            .getList("request.problems")
            .contains("CONFIGURATION_CHANGED"));
    decide("checker", REQUESTS, second, "reject", "Outdated", 200);
  }

  @Test
  void permissionsOfficesAndTenantsAreEnforced() {
    var batch = draft("maker", "10");
    long id = submit("maker", batch, null).getLong("request.id");
    for (String path :
        List.of(
            REQUESTS,
            REQUESTS + "/" + id,
            REQUESTS + "/" + id + "/history",
            EXCEPTIONS,
            BATCHES,
            BATCHES + "/" + batch.id(),
            VERSIONS)) call("unauthorized", "GET", path, null, 403);
    decide("unauthorized", REQUESTS, id, "approve", null, 403);
    decide("maker", REQUESTS, id, "approve", null, 403);
    decide("executive", REQUESTS, id, "approve", null, 403);
    call("maker", "GET", EXCEPTIONS, null, 403);
    call("checker", "POST", BATCHES + "/" + batch.id() + "/submit", Map.of("version", 0), 403);
    assertEquals(401, raw(null, "GET", REQUESTS, null).statusCode());

    assertEquals(0, call("northern", "GET", REQUESTS, null, 200).getInt("totalFilteredRecords"));
    call("northern", "GET", REQUESTS + "/" + id, null, 404);
    call("northern", "POST", REQUESTS + "/" + id + "/approve", decision(batch.hash(), null), 404);

    var other =
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body(decision(batch.hash(), null))
            .post(SavingsTestUtils.CONTEXT_PATH + "/api" + REQUESTS + "/" + id + "/approve");
    assertEquals(404, other.statusCode(), "another tenant: " + other.asString());
    assertEquals(
        "PENDING_CHECKER", value("SELECT status FROM m_treasury_authorization WHERE id = " + id));

    var masked = call("checker", "GET", REQUESTS + "/" + id + "/transactions", null, 200);
    assertTrue(masked.getBoolean("pageItems[0].masked"));
    assertNull(masked.get("pageItems[0].clientId"));
    var shown = call("allrounder", "GET", REQUESTS + "/" + id + "/transactions", null, 200);
    assertEquals(client, shown.getLong("pageItems[0].clientId"));
    String visible = call("executive", "GET", VERSIONS, null, 200).prettify();
    assertFalse(visible.contains("vault:"), "key references are withheld");
    assertTrue(call("maker", "GET", VERSIONS, null, 200).prettify().contains("vault:"));
  }

  @Test
  void theInboxPagesAndFiltersOnTheServer() {
    List<String> references = new ArrayList<>();
    for (String amount : List.of("30", "10", "20", "20", "40")) {
      var batch = draft("maker", amount);
      references.add(submit("maker", batch, null).getString("request.reference"));
    }
    String sorted = REQUESTS + "?businessDate=" + today + "&orderBy=amount&sortOrder=ASC&limit=2";
    List<Object> found = new ArrayList<>();
    for (int offset : List.of(0, 2, 4)) {
      var page = call("checker", "GET", sorted + "&offset=" + offset, null, 200);
      assertEquals(5, page.getInt("totalFilteredRecords"));
      found.addAll(page.getList("pageItems.reference"));
    }
    assertEquals(
        List.of(
            references.get(1),
            references.get(2),
            references.get(3),
            references.get(0),
            references.get(4)),
        found);
    String day = REQUESTS + "?businessDate=" + today;
    Map<String, Integer> filters = new LinkedHashMap<>();
    filters.put("&transactionType=CUSTOMER_WITHDRAWAL", 5);
    filters.put("&transactionType=SUPPLIER_PAYMENT", 0);
    filters.put("&classification=CUSTOMER&channel=BANORTE&currencyCode=MXN&officeId=1", 5);
    filters.put("&officeId=" + north, 0);
    filters.put("&status=AUTHORIZED", 0);
    filters.put("&reference=" + references.get(2).toLowerCase(), 1);
    filters.put("&submittedByMe=true", 0);
    filters.forEach(
        (filter, expected) ->
            assertEquals(
                expected,
                call("checker", "GET", day + filter, null, 200).getInt("totalFilteredRecords"),
                filter));
    for (String unsupported :
        List.of("status=ALL", "limit=201", "orderBy=maker", "businessDate=yesterday"))
      call("checker", "GET", REQUESTS + "?" + unsupported, null, 400);
  }

  @Test
  void signingMovesNoMoney() {
    var batch = draft("maker", "10");
    long id = submit("maker", batch, null).getLong("request.id");
    decide("checker", REQUESTS, id, "approve", null, 200);
    assertEquals(accounting, accounting());
    assertEquals("0", value("SELECT count(*) FROM m_treasury_file"));
    assertEquals("0", value("SELECT count(*) FROM m_banorte_h2h_file"));
    assertEquals(
        "0",
        value(
            "SELECT count(*) FROM m_treasury_batch WHERE processing_status NOT IN ('DRAFT',"
                + " 'CANCELLED')"));
  }

  /** This server has no exchange installed, so nothing can leave it whatever a tenant enables. */
  @Test
  void theDayIsPreparedAndClosedWithoutSendingAnything() {
    long payment = movement("maker", "10.50", Map.of());
    // As if it had been recorded in the morning of its business date.
    sql(
        "UPDATE m_treasury_transaction SET updated_at = TIMESTAMP '"
            + today
            + " 15:00' WHERE id = "
            + payment);
    String key = "KEY-" + numbers.incrementAndGet();
    call("supervisor", "POST", RUNS, run("AGENT_CYCLE", null, key), 403);
    var run = call("supervisor", "POST", RUNS, run("DAILY_BATCH", null, key), 200);
    assertEquals("COMPLETED", run.getString("status"));
    assertEquals(1, run.getInt("batchesProcessed"));
    assertEquals(1, run.getInt("pendingAuthorization"));
    assertEquals(
        run.getLong("id"),
        call("supervisor", "POST", RUNS, run("DAILY_BATCH", today, key), 200).getLong("id"));
    call("supervisor", "POST", RUNS, run("END_OF_DAY", today, key), 409);
    call("supervisor", "POST", RUNS, run("END_OF_DAY", today, null), 400);
    call("supervisor", "POST", RUNS, run("WHATEVER", today, "other"), 400);

    var batches =
        call(
            "supervisor",
            "GET",
            PROCESSING
                + "/batches?daily=true&serviceCode=CUSTOMER_PAYMENTS&channel=BANORTE&currencyCode=MXN"
                + "&classification=CUSTOMER&orderBy=amount&sortOrder=ASC&limit=1&businessDate="
                + today,
            null,
            200);
    assertEquals(1, batches.getInt("totalFilteredRecords"));
    assertEquals(10.5f, batches.getFloat("pageItems[0].totalAmount"));
    assertEquals(today, batches.getString("pageItems[0].businessDate"));
    assertEquals("UNSUBMITTED", batches.getString("pageItems[0].authorizationStatus"));
    long batch = batches.getLong("pageItems[0].id");
    var detail = call("supervisor", "GET", PROCESSING + "/batches/" + batch, null, 200);
    assertEquals("PREPARATION", detail.getString("outcomes[0].stage"));
    assertEquals(
        run.getLong("id"),
        call(
                "supervisor",
                "GET",
                RUNS + "?serviceCode=CUSTOMER_PAYMENTS&businessDate=" + today,
                null,
                200)
            .getLong("pageItems[0].id"));

    var closing = call("supervisor", "POST", RUNS, run("END_OF_DAY", null, "CLOSE-" + today), 200);
    assertEquals("COMPLETED_WITH_EXCEPTIONS", closing.getString("status"));
    var outcomes =
        call("supervisor", "GET", RUNS + "/" + closing.getLong("id") + "/outcomes", null, 200);
    assertEquals(
        List.of("OUTBOUND", "INBOUND", "DAY_SUMMARY"), outcomes.getList("pageItems.stage"));
    assertEquals("EXCHANGE_NOT_INSTALLED", outcomes.getString("pageItems[0].errorCode"));
    var day = call("supervisor", "GET", PROCESSING + "/days/" + today, null, 200);
    assertEquals("PENDING_AUTHORIZATION", day.getString("[0].status"));
    assertEquals(
        1,
        call("supervisor", "GET", PROCESSING + "/days?businessDate=" + today, null, 200)
            .getInt("totalFilteredRecords"));
    call("supervisor", "GET", PROCESSING + "/days/2020-01-01", null, 404);
    call("supervisor", "GET", PROCESSING + "/days/yesterday", null, 400);

    assertEquals(today, value("SELECT date FROM m_business_date WHERE type = 'BUSINESS_DATE'"));
    assertEquals("0", value("SELECT count(*) FROM m_banorte_h2h_file"));
    assertEquals(accounting, accounting());
  }

  @Test
  void theNativeSchedulerRunsTheJobsAsTheSystemUser() throws Exception {
    var jobs = call("mifos", "GET", "/v1/jobs", null, 200);
    for (String name : List.of("Treasury agent", "Treasury end of day"))
      assertEquals(
          false,
          jobs.get("find { it.displayName == '" + name + "' }.active"),
          name + " is inactive until an administrator activates it");
    // Until an administrator grants it, the system user may do nothing in treasury.
    var refused = nativeRun("TR_EOD");
    assertEquals("failed", refused.getFirst(), refused::toString);
    assertEquals(
        "0", value("SELECT count(*) FROM m_treasury_job_execution WHERE slot IS NOT NULL"));

    long role = create("/v1/roles", Map.of("name", "Treasury jobs", "description", "WEB-1704"));
    call(
        "mifos",
        "PUT",
        "/v1/roles/" + role + "/permissions",
        Map.of(
            "permissions", Map.of("PROCESS_TREASURY_BATCH", true, "CREATE_TREASURY_BATCH", true)),
        200);
    long system = Long.parseLong(value("SELECT id FROM m_appuser WHERE username = 'system'"));
    call("mifos", "PUT", "/v1/users/" + system, Map.of("roles", List.of(role)), 200);

    var closed = nativeRun("TR_EOD");
    assertEquals("success", closed.getFirst(), closed::toString);
    assertEquals(
        "SCHEDULED/" + system + "/" + today,
        value(
            "SELECT trigger_type || '/' || started_by || '/' || business_date FROM"
                + " m_treasury_job_execution WHERE slot = 'END_OF_DAY/"
                + today
                + "'"));
    var agent = nativeRun("TR_AGENT");
    assertEquals("failed", agent.getFirst(), "an enabled exchange that is missing must be noticed");
    assertTrue(agent.getLast().contains("EXCHANGE_NOT_INSTALLED"), agent::toString);
    configure(Map.of("hostToHost.enabled", false));
    assertEquals("success", nativeRun("TR_AGENT").getFirst(), "nothing to do is no failure");

    var status = call("supervisor", "GET", PROCESSING + "/status", null, 200);
    assertEquals(List.of("TRANSMISSION_DISABLED"), status.getList("integration.problems"));
    assertEquals("END_OF_DAY", status.getString("jobs[1].job"));
    assertEquals("COMPLETED_WITH_EXCEPTIONS", status.getString("jobs[1].lastSuccess.status"));
    assertNull(status.get("figures.publishedFiles"), "unknown, which is not zero");
    assertEquals(accounting, accounting());
  }

  @Test
  void onlyAuthorizedHeadOfficeUsersReachTheJobs() {
    for (String path :
        List.of("/status", "/runs", "/runs/1", "/runs/1/outcomes", "/batches", "/batches/1"))
      forbidden("GET", path, null);
    for (String path : List.of("/days", "/days/" + today, "/issues")) forbidden("GET", path, null);
    forbidden("POST", "/runs", run("END_OF_DAY", null, "denied"));
    forbidden("POST", "/issues/1/retry", Map.of("version", 0, "reason", "Reason"));
    forbidden(
        "POST",
        "/issues/1/close",
        Map.of("version", 0, "reason", "Reason", "resolution", "REVIEWED"));
    call("checker", "GET", PROCESSING + "/issues", null, 200);
    call("checker", "POST", RUNS, run("END_OF_DAY", null, "denied"), 403);
    call("supervisor", "POST", PROCESSING + "/issues/999/retry", Map.of("version", 0), 404);
    call("supervisor", "GET", PROCESSING + "/issues?status=UNKNOWN", null, 400);
    call("supervisor", "GET", PROCESSING + "/batches?orderBy=password", null, 400);
    call("supervisor", "GET", PROCESSING + "/runs?limit=1000", null, 400);
  }

  private void forbidden(String method, String path, Object body) {
    assertEquals(401, raw(null, method, PROCESSING + path, body).statusCode(), path);
    call("unauthorized", method, PROCESSING + path, body, 403);
    call("northern", method, PROCESSING + path, body, 403);
  }

  private static Map<String, Object> run(String job, String businessDate, String key) {
    Map<String, Object> body = new HashMap<>();
    body.put("job", job);
    body.put("businessDate", businessDate);
    body.put("idempotencyKey", key);
    return body;
  }

  /** Runs a job the way an administrator does, and returns its recorded status and error. */
  private List<String> nativeRun(String job) throws Exception {
    long id = Long.parseLong(value("SELECT id FROM job WHERE short_name = '" + job + "'"));
    String history = " FROM job_run_history WHERE job_id = " + id;
    int before = Integer.parseInt(value("SELECT count(*)" + history));
    call("mifos", "POST", "/v1/jobs/" + id + "?command=executeJob", Map.of(), 202);
    for (int i = 0; i < 60; i++) {
      if (Integer.parseInt(value("SELECT count(*)" + history)) > before)
        return List.of(
            value("SELECT LOWER(status)" + history + " ORDER BY id DESC LIMIT 1"),
            value(
                "SELECT COALESCE(error_message, '') || COALESCE(error_log, '')"
                    + history
                    + " ORDER BY id DESC LIMIT 1"));
      Thread.sleep(500);
    }
    return fail("The native scheduler did not run " + job);
  }

  private record Draft(long id, String hash, List<Long> movements) {}

  private Draft draft(String maker, String... amounts) {
    List<Long> movements = new ArrayList<>();
    for (String amount : amounts) movements.add(movement(maker, amount, Map.of()));
    var batch = batch(maker, "CUSTOMER_PAYMENTS", movements, 200);
    return new Draft(batch.getLong("id"), batch.getString("contentHash"), movements);
  }

  private long movement(String maker, String amount, Map<String, ?> changes) {
    Map<String, Object> body = new HashMap<>();
    body.put("sourceSystem", "CORE");
    body.put("sourceCategory", "WITHDRAWAL");
    body.put("idempotencyKey", "KEY-" + numbers.incrementAndGet());
    body.put("officeId", 1);
    body.put("businessDate", today);
    body.put("direction", "OUTGOING");
    body.put("channel", "BANORTE");
    body.put("executionMode", "HOST_TO_HOST");
    body.put("currencyCode", "MXN");
    body.put("amount", new BigDecimal(amount));
    body.put("clientId", client);
    body.put("sourceAccountReference", "BANORTE-CUSTOMERS");
    body.put("destinationAccountReference", "BENEFICIARY-1");
    body.putAll(changes);
    return call(maker, "POST", TRANSACTIONS, body, 200).getLong("id");
  }

  private static Map<String, Object> entity(String system, String category) {
    Map<String, Object> changes = new HashMap<>();
    changes.put("sourceSystem", system);
    changes.put("sourceCategory", category);
    changes.put("clientId", null);
    changes.put("sourceAccountReference", "BANORTE-OPERATING");
    return changes;
  }

  private JsonPath batch(String maker, String service, List<Long> movements, int expected) {
    return call(
        maker,
        "POST",
        BATCHES,
        Map.of(
            "serviceCode",
            service,
            "idempotencyKey",
            "KEY-" + numbers.incrementAndGet(),
            "transactionIds",
            movements),
        expected);
  }

  private JsonPath submit(String maker, Draft batch, String exceptionReason) {
    Map<String, Object> body = new HashMap<>();
    body.put("version", 0);
    body.put("exceptionReason", exceptionReason);
    return call(maker, "POST", BATCHES + "/" + batch.id() + "/submit", body, 200);
  }

  /** Decides on the content that the signer reads at this moment. */
  private JsonPath decide(
      String signer, String path, long id, String decision, String reason, int expected) {
    String hash = value("SELECT content_hash FROM m_treasury_authorization WHERE id = " + id);
    return call(signer, "POST", path + "/" + id + "/" + decision, decision(hash, reason), expected);
  }

  private static Map<String, Object> decision(String hash, String reason) {
    Map<String, Object> body = new HashMap<>();
    body.put("contentHash", hash);
    body.put("reason", reason);
    return body;
  }

  private long version() {
    return Long.parseLong(
        value(
            "SELECT COALESCE(MAX(version), 0) FROM m_treasury_configuration_version WHERE status ="
                + " 'APPROVED'"));
  }

  private JsonPath propose(long base, Map<String, ?> changes, int expected) {
    return call(
        "maker",
        "POST",
        VERSIONS + "?baseVersion=" + base,
        TreasuryFixtures.json(changes),
        expected);
  }

  private void configure(Map<String, ?> changes) {
    long proposal = propose(version(), changes, 200).getLong("version");
    call("maker", "POST", VERSIONS + "/" + proposal + "/approve", Map.of(), 403);
    call("checker", "POST", VERSIONS + "/" + proposal + "/approve", Map.of(), 200);
  }

  private List<Integer> together(int count, Callable<Response> request) throws Exception {
    var barrier = new CyclicBarrier(count);
    List<Integer> statuses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(count)) {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < count; i++)
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(30, TimeUnit.SECONDS);
                  return request.call().statusCode();
                }));
      for (var future : futures) statuses.add(future.get(60, TimeUnit.SECONDS));
    }
    return statuses;
  }

  private void user(String name, long office, String... permissions) {
    var all = new ArrayList<>(List.of(permissions));
    all.add("READ_TREASURY");
    role(name, office, all);
  }

  private void role(String name, long office, List<String> permissions) {
    long role = create("/v1/roles", Map.of("name", "Treasury " + name, "description", "WEB-1704"));
    Map<String, Boolean> granted = new HashMap<>();
    permissions.forEach(permission -> granted.put(permission, true));
    call("mifos", "PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted), 200);
    Map<String, Object> user = new HashMap<>();
    user.put("username", name);
    user.put("firstname", "Synthetic");
    user.put("lastname", name);
    user.put("email", name + "@example.test");
    user.put("officeId", office);
    user.put("roles", List.of(role));
    user.put("password", PASSWORD);
    user.put("repeatPassword", PASSWORD);
    user.put("sendPasswordToEmail", false);
    create("/v1/users", user);
  }

  private long create(String path, Object body) {
    return call("mifos", "POST", path, body, 200).getLong("resourceId");
  }

  private JsonPath call(String user, String method, String path, Object body, int expected) {
    var response = raw(user, method, path, body);
    assertEquals(
        expected,
        response.statusCode(),
        () -> user + " " + method + " " + path + " " + response.asString());
    return response.jsonPath();
  }

  private Response raw(String user, String method, String path, Object body) {
    var request =
        given()
            .relaxedHTTPSValidation()
            .baseUri("https://localhost")
            .port(getFineractPort())
            .contentType("application/json")
            .header("Fineract-Platform-TenantId", TENANT);
    if (user != null)
      request.header(
          "Authorization",
          SavingsTestUtils.basicAuthHeader(user, "mifos".equals(user) ? "password" : PASSWORD));
    if (body != null) request.body(body);
    return request.request(method, SavingsTestUtils.CONTEXT_PATH + "/api" + path);
  }

  private static Map<String, Object> dated(Object... pairs) {
    Map<String, Object> map = new HashMap<>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    map.put("dateFormat", "yyyy-MM-dd");
    map.put("locale", "en");
    return map;
  }

  private static String accounting() {
    return value(
        "SELECT (SELECT count(*) FROM acc_gl_journal_entry) || '/' || (SELECT count(*) FROM"
            + " m_savings_account_transaction) || '/' || (SELECT count(*) FROM m_loan_transaction)"
            + " || '/' || (SELECT count(*) FROM m_account_transfer_transaction)");
  }

  private static void sql(String statement) {
    command("psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-d", DATABASE, "-c", statement);
  }

  private static String value(String query) {
    return command("psql", "-U", "postgres", "-d", DATABASE, "-t", "-A", "-c", query).trim();
  }

  private static String command(String... command) {
    try {
      var result = postgres.execInContainer(command);
      assertEquals(0, result.getExitCode(), result.getStderr());
      return result.getStdout();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
