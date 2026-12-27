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
import io.restassured.specification.RequestSpecification;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.junit.jupiter.api.TestInstance;

/** A tenant of its own on a real Fineract, with separately authenticated treasury users. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class TreasuryHttpSupport extends SavingsIntegrationTestBase {
  private static final String PASSWORD = "Treasury#Limits42";
  static final String TRANSACTIONS = "/v2/treasury/transactions";
  static final String BATCHES = "/v2/treasury/batches";
  static final String REQUESTS = "/v2/treasury/authorizations";
  static final String EXCEPTIONS = "/v2/treasury/exceptions";
  static final String PROCESSING = "/v2/treasury/processing";
  static final String RUNS = PROCESSING + "/runs";
  static final String VERSIONS = "/v2/treasury/configuration/versions";

  private final String tenant;
  private final String database;
  final AtomicInteger numbers = new AtomicInteger();
  private int day;
  String today;
  long north;
  long client;
  String accounting;

  /**
   * @param tenant tenant of this class, in a database of its own
   */
  TreasuryHttpSupport(String tenant) {
    this.tenant = tenant;
    database = "fineract_" + tenant;
  }

  @BeforeAll
  void tenant() {
    command("createdb", "-U", "postgres", database);
    command(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d "
            + database);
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
            .formatted(database, tenant, TreasuryFixtures.TIMEZONE));
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("tenant", tenant)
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
                "SELECT id FROM tenants WHERE identifier = '" + tenant + "'")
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

  static Map<String, Object> run(String job, String businessDate, String key) {
    Map<String, Object> body = new HashMap<>();
    body.put("job", job);
    body.put("businessDate", businessDate);
    body.put("idempotencyKey", key);
    return body;
  }

  /** Runs a job the way an administrator does, and returns its recorded status and error. */
  List<String> nativeRun(String job) throws Exception {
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

  record Draft(long id, String hash, List<Long> movements) {}

  JsonPath batch(String maker, String service, List<Long> movements, int expected) {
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

  JsonPath submit(String maker, Draft batch, String exceptionReason) {
    Map<String, Object> body = new HashMap<>();
    body.put("version", 0);
    body.put("exceptionReason", exceptionReason);
    return call(maker, "POST", BATCHES + "/" + batch.id() + "/submit", body, 200);
  }

  /** Decides on the content that the signer reads at this moment. */
  JsonPath decide(
      String signer, String path, long id, String decision, String reason, int expected) {
    String hash = value("SELECT content_hash FROM m_treasury_authorization WHERE id = " + id);
    return call(signer, "POST", path + "/" + id + "/" + decision, decision(hash, reason), expected);
  }

  static Map<String, Object> decision(String hash, String reason) {
    Map<String, Object> body = new HashMap<>();
    body.put("contentHash", hash);
    body.put("reason", reason);
    return body;
  }

  long version() {
    return Long.parseLong(
        value(
            "SELECT COALESCE(MAX(version), 0) FROM m_treasury_configuration_version WHERE status ="
                + " 'APPROVED'"));
  }

  JsonPath propose(long base, Map<String, ?> changes, int expected) {
    return call(
        "maker",
        "POST",
        VERSIONS + "?baseVersion=" + base,
        TreasuryFixtures.json(configuration(changes)),
        expected);
  }

  /** What a proposal changes in the synthetic configuration. */
  Map<String, ?> configuration(Map<String, ?> changes) {
    return changes;
  }

  void configure(Map<String, ?> changes) {
    long proposal = propose(version(), changes, 200).getLong("version");
    call("maker", "POST", VERSIONS + "/" + proposal + "/approve", Map.of(), 403);
    call("checker", "POST", VERSIONS + "/" + proposal + "/approve", Map.of(), 200);
  }

  List<Integer> together(int count, Callable<Response> request) throws Exception {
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

  void user(String name, long office, String... permissions) {
    var all = new ArrayList<>(List.of(permissions));
    all.add("READ_TREASURY");
    role(name, office, all);
  }

  void role(String name, long office, List<String> permissions) {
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

  long create(String path, Object body) {
    return call("mifos", "POST", path, body, 200).getLong("resourceId");
  }

  JsonPath call(String user, String method, String path, Object body, int expected) {
    var response = raw(user, method, path, body);
    assertEquals(
        expected,
        response.statusCode(),
        () -> user + " " + method + " " + path + " " + response.asString());
    return response.jsonPath();
  }

  Response raw(String user, String method, String path, Object body) {
    var request = request(user).contentType("application/json");
    if (body != null) request.body(body);
    return request.request(method, path(path));
  }

  RequestSpecification request(String user) {
    var request =
        given()
            .relaxedHTTPSValidation()
            .baseUri("https://localhost")
            .port(getFineractPort())
            .header("Fineract-Platform-TenantId", tenant);
    if (user != null)
      request.header(
          "Authorization",
          SavingsTestUtils.basicAuthHeader(user, "mifos".equals(user) ? "password" : PASSWORD));
    return request;
  }

  static String path(String path) {
    return SavingsTestUtils.CONTEXT_PATH + "/api" + path;
  }

  static Map<String, Object> dated(Object... pairs) {
    Map<String, Object> map = new HashMap<>();
    for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
    map.put("dateFormat", "yyyy-MM-dd");
    map.put("locale", "en");
    return map;
  }

  String accounting() {
    return value(
        "SELECT (SELECT count(*) FROM acc_gl_journal_entry) || '/' || (SELECT count(*) FROM"
            + " m_savings_account_transaction) || '/' || (SELECT count(*) FROM m_loan_transaction)"
            + " || '/' || (SELECT count(*) FROM m_account_transfer_transaction)");
  }

  void sql(String statement) {
    command("psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-d", database, "-c", statement);
  }

  String value(String query) {
    return command("psql", "-U", "postgres", "-d", database, "-t", "-A", "-c", query).trim();
  }

  static String command(String... command) {
    try {
      var result = postgres.execInContainer(command);
      assertEquals(0, result.getExitCode(), result.getStderr());
      return result.getStdout();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
