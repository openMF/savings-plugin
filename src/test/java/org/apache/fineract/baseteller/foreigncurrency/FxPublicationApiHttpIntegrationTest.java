/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * WEB-1863 over authenticated HTTP against a native Fineract of its own, with USD and MXN enabled
 * and synthetic data only. Every test works on branches it creates.
 */
class FxPublicationApiHttpIntegrationTest {
  private static final String RATES = "/v2/foreign-currency/rates";
  private static final String TELLER = "/v2/base-teller/foreign-currency";
  private static final String ERROR = "error.msg.base.teller.fx.";
  private static final String SECRET = "Fx-Publication-63!";
  private static final Gson GSON = new Gson();
  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  /** What publishing and signing in may write besides Fineract's own scheduler bookkeeping. */
  private static final Set<String> EXPECTED_WRITES =
      Set.of(
          "m_fx_rate_draft",
          "m_fx_rate_audit",
          "m_fx_teller_session",
          "m_fx_session_rate",
          "m_portfolio_command_source");

  private static final Pattern SCHEDULER = Pattern.compile("(?i)(batch_|job|scheduled_|qrtz).*");

  private static FxNativeTestSupport fineract;
  private static String root;
  private static String operations;
  private static String drafter;
  private static String publisher;
  private static String checker;

  private record Branch(long office, long cashier, String teller) {}

  @BeforeAll
  static void setup() throws Exception {
    fineract = new FxNativeTestSupport();
    root = fineract.baseUrl() + "/fineract-provider/api";
    ok("mifos", "PUT", "/v1/currencies", Map.of("currencies", List.of("USD", "MXN")));
    String read = "READ_BASE_TELLER_FX_RATE";
    String create = "CREATE_BASE_TELLER_FX_RATE";
    String publish = "PUBLISH_BASE_TELLER_FX_RATE";
    operations = user("operations", 1, null, read, create, publish);
    drafter = user("drafter", 1, null, read, create);
    publisher = user("publisher", 1, null, read, publish);
    checker = user("checker", 1, null, read, publish + "_CHECKER");
  }

  @AfterAll
  static void cleanup() {
    if (fineract != null) fineract.close();
  }

  // ------------------------------------------------------------------------------- HTTP helpers

  private static Response call(
      String user, String method, String path, Object body, Map<String, String> headers) {
    var request =
        given()
            .relaxedHTTPSValidation()
            .header("Fineract-Platform-TenantId", "default")
            .contentType("application/json");
    request.headers(headers);
    if (user != null)
      request.auth().preemptive().basic(user, user.equals("mifos") ? "password" : SECRET);
    if (body != null) request.body(body instanceof String ? body : GSON.toJson(body));
    return request.request(method, root + path);
  }

  private static Response call(String user, String method, String path, Object body) {
    return call(user, method, path, body, Map.of());
  }

  private static JsonElement ok(String user, String method, String path, Object body) {
    var r = call(user, method, path, body);
    assertEquals(200, r.statusCode(), () -> path + ": " + r.asString());
    return JsonParser.parseString(r.asString());
  }

  private static JsonObject object(String user, String method, String path, Object body) {
    return ok(user, method, path, body).getAsJsonObject();
  }

  private static void refused(String code, Response r) {
    assertEquals(403, r.statusCode(), r::asString);
    assertEquals(ERROR + code, r.jsonPath().getString("errors[0].userMessageGlobalisationCode"));
  }

  private static void denied(Response r) {
    assertEquals(403, r.statusCode(), r::asString);
    assertFalse(r.asString().contains(ERROR), r::asString);
  }

  private static void rate(String expected, JsonObject o, String field) {
    assertTrue(o.has(field), () -> field + " missing in " + o);
    assertEquals(
        0, new BigDecimal(expected).compareTo(o.get(field).getAsBigDecimal()), () -> o.toString());
  }

  /** The web app's login. Only this request restarts a teller session. */
  private static Response signIn(String user, String password) {
    return call(null, "POST", "/v1/authentication", Map.of("username", user, "password", password));
  }

  private static void signIn(String user) {
    var r = signIn(user, SECRET);
    assertEquals(200, r.statusCode(), r::asString);
  }

  // ------------------------------------------------------------------------------ synthetic data

  private static LocalDate today() {
    return LocalDate.parse(
        object("mifos", "GET", RATES + "/context", null).get("businessDate").getAsString());
  }

  private static Map<String, Object> dated(Map<String, Object> body) {
    var all = new HashMap<>(body);
    all.put("dateFormat", "yyyy-MM-dd");
    all.put("locale", "en");
    return all;
  }

  private static String user(String name, long office, Long staff, String... permissions) {
    String username = name + SEQUENCE.incrementAndGet();
    long role =
        object(
                "mifos",
                "POST",
                "/v1/roles",
                Map.of("name", "FX " + username, "description", "Synthetic FX role"))
            .get("resourceId")
            .getAsLong();
    var granted = new HashMap<String, Boolean>();
    for (String permission : permissions) granted.put(permission, true);
    ok("mifos", "PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted));
    var body =
        new HashMap<String, Object>(
            Map.of(
                "username",
                username,
                "firstname",
                "Synthetic",
                "lastname",
                name,
                "email",
                username + "@example.invalid",
                "officeId",
                office,
                "roles",
                List.of(role),
                "sendPasswordToEmail",
                false,
                "password",
                SECRET,
                "repeatPassword",
                SECRET,
                "passwordNeverExpires",
                true));
    if (staff != null) body.put("staffId", staff);
    ok("mifos", "POST", "/v1/users", body);
    return username;
  }

  private static long office() {
    return object(
            "mifos",
            "POST",
            "/v1/offices",
            dated(
                Map.of(
                    "parentId",
                    1,
                    "name",
                    "Synthetic branch " + SEQUENCE.incrementAndGet(),
                    "openingDate",
                    "2020-01-01")))
        .get("resourceId")
        .getAsLong();
  }

  /** A branch with one open, funded drawer and the teller who works at it. */
  private static Branch branch() throws Exception {
    long office = office();
    int n = SEQUENCE.incrementAndGet();
    long staff =
        object(
                "mifos",
                "POST",
                "/v1/staff",
                dated(
                    Map.of(
                        "officeId",
                        office,
                        "firstname",
                        "Synthetic",
                        "lastname",
                        "Teller " + n,
                        "isLoanOfficer",
                        false,
                        "isActive",
                        true,
                        "joiningDate",
                        "2020-01-01")))
            .get("resourceId")
            .getAsLong();
    long window =
        object(
                "mifos",
                "POST",
                "/v1/tellers",
                dated(
                    Map.of(
                        "officeId",
                        office,
                        "name",
                        "Synthetic window " + n,
                        "description",
                        "WEB-1863",
                        "status",
                        300,
                        "startDate",
                        "2020-01-01")))
            .get("resourceId")
            .getAsLong();
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + window + "/cashiers",
        dated(
            Map.of(
                "staffId",
                staff,
                "description",
                "WEB-1863",
                "isFullDay",
                true,
                "startDate",
                "2020-01-01",
                "endDate",
                "2099-12-31")));
    long cashier =
        Long.parseLong(fineract.read("SELECT id FROM m_cashiers WHERE staff_id=" + staff));
    fund(cashier, office);
    return new Branch(
        office,
        cashier,
        user(
            "teller",
            office,
            staff,
            "READ_BASE_TELLER_FX",
            "READ_CLIENT",
            "CREATE_BASE_TELLER_FX_SALE",
            "CREATE_BASE_TELLER_FX_PURCHASE"));
  }

  /** The drawer's recorded opening for today, which the teller context requires. */
  private static void fund(long cashier, long office) throws Exception {
    String key = "web1863-" + SEQUENCE.incrementAndGet();
    fineract.read(
        """
        INSERT INTO m_cashier_transactions(cashier_id,txn_type,txn_date,txn_amount,created_date,currency_code,txn_note)
        VALUES(%1$d,101,'%2$s',1000,CURRENT_TIMESTAMP,'MXN','%3$s');
        INSERT INTO m_cash_allocation(idempotency_key,request_fingerprint,receipt_number,operation_type,status,business_date,office_id,office_name,initiated_by,initiated_by_username,source_name,destination_cashier_id,destination_name,destination_key,currency_code,amount,source_balance_before,source_balance_after,destination_balance_before,destination_balance_after,destination_cashier_transaction_id)
        SELECT '%3$s',repeat('a',64),'%3$s','HEAD_CASHIER_ALLOCATION','COMPLETED','%2$s',%4$d,'Synthetic branch',u.id,u.username,'Synthetic vault',%1$d,'Synthetic teller','CASHIER:%1$d','MXN',1000,1000,0,0,1000,t.id
        FROM m_appuser u,m_cashier_transactions t WHERE u.username='mifos' AND t.txn_note='%3$s';
        """
            .formatted(cashier, today(), key, office));
  }

  private static Map<String, Object> points(long office, long version, String buy, String sell) {
    return Map.of(
        "officeId",
        office,
        "expectedVersion",
        version,
        "buyPoints",
        new BigDecimal(buy),
        "sellPoints",
        new BigDecimal(sell));
  }

  @SafeVarargs
  private static Map<String, Object> request(String daily, Map<String, Object>... branches) {
    return new LinkedHashMap<>(
        Map.of(
            "effectiveDate",
            today().toString(),
            "baseCurrency",
            "USD",
            "quoteCurrency",
            "MXN",
            "dailyBaseRate",
            new BigDecimal(daily),
            "branches",
            List.of(branches)));
  }

  private static Map<String, Object> reviewed(String user, Map<String, Object> request) {
    var preview = object(user, "POST", RATES + "/preview", request);
    var confirmed = new LinkedHashMap<>(request);
    confirmed.put("previewToken", preview.get("previewToken").getAsString());
    return confirmed;
  }

  private static JsonObject publish(String user, Map<String, Object> request) {
    return object(user, "POST", RATES + "/publish", reviewed(user, request));
  }

  private static JsonObject activation(Branch branch) {
    return object(branch.teller(), "GET", TELLER + "/context", null)
        .getAsJsonObject("rateActivation");
  }

  private static JsonObject branchStatus(long office) {
    return status(object(operations, "GET", RATES + "/context", null), office);
  }

  private static JsonObject status(JsonObject source, long office) {
    for (var b : source.getAsJsonArray("branchActivations"))
      if (b.getAsJsonObject().get("officeId").getAsLong() == office) return b.getAsJsonObject();
    return fail("No activation status for office " + office);
  }

  private static JsonArray published(long office) {
    return ok(operations, "GET", RATES + "?status=PUBLISHED&officeId=" + office, null)
        .getAsJsonArray();
  }

  /** Row counts of every table in the tenant, so an unexpected write anywhere is noticed. */
  private static Map<String, String> rowCounts() throws Exception {
    var counts = new HashMap<String, String>();
    for (String row :
        fineract
            .read(
                "SELECT table_name||'='||(xpath('/row/c/text()',query_to_xml(format('SELECT"
                    + " COUNT(*) AS c FROM %I',table_name),false,true,'')))[1]::text FROM"
                    + " information_schema.tables WHERE table_schema='public' AND"
                    + " table_type='BASE TABLE'")
            .split("\n")) {
      var parts = row.split("=");
      counts.put(parts[0], parts[1]);
    }
    assertTrue(counts.containsKey("acc_gl_journal_entry"));
    assertTrue(counts.containsKey("m_cashier_transactions"));
    assertTrue(counts.containsKey("m_loan_transaction"));
    return counts;
  }

  private static Set<String> changed(Map<String, String> before, Map<String, String> after) {
    var changed = new TreeSet<String>();
    after.forEach(
        (table, rows) -> {
          if (!rows.equals(before.get(table)) && !SCHEDULER.matcher(table).matches())
            changed.add(table);
        });
    return changed;
  }

  // --------------------------------------------------------------------------------------- tests

  @Test
  void aPublishedRateReachesATellerOnlyAfterSigningInAgain() throws Exception {
    var branch = branch();
    assertEquals("NO_PUBLISHED_RATE", activation(branch).get("status").getAsString());
    signIn(branch.teller());
    var before = rowCounts();

    var context = object(operations, "GET", RATES + "/context", null);
    assertEquals("MXN", context.get("nationalCurrency").getAsString());
    assertEquals("MXN_PER_USD", context.get("rateConvention").getAsString());
    assertEquals("SIGNED_ADDITIVE", context.get("pointsConvention").getAsString());
    assertEquals(4, context.get("rateDisplayDecimals").getAsInt());
    assertTrue(context.getAsJsonObject("capabilities").get("publicationEnabled").getAsBoolean());
    // Whether a trade can be executed depends on the teller, so the administration does not say.
    assertFalse(context.getAsJsonObject("capabilities").has("executionEnabled"));

    var fixture = request("18.2500", points(branch.office(), 0, "-0.4500", "0.3500"));
    var change =
        object(operations, "POST", RATES + "/preview", fixture)
            .getAsJsonArray("changes")
            .get(0)
            .getAsJsonObject();
    rate("17.8000", change, "purchaseRate");
    rate("18.6000", change, "saleRate");
    assertEquals(0, published(branch.office()).size());

    var publication = publish(operations, fixture);
    assertEquals("PUBLISHED", publication.get("status").getAsString());
    assertFalse(publication.has("commandId"));
    var first = publication.getAsJsonArray("revisions").get(0).getAsJsonObject();
    rate("18.2500", first, "dailyBaseRate");
    rate("17.8000", first, "purchaseRate");
    rate("18.6000", first, "saleRate");
    assertNotNull(first.get("publishedAt"));
    var status = status(publication, branch.office());
    assertEquals("RESTART_PENDING", status.get("status").getAsString());
    assertEquals(1, status.get("sessionsPendingRestart").getAsInt());

    // Refreshing the page repeats authenticated reads, and a failed login is no restart either.
    for (int refresh = 0; refresh < 3; refresh++) {
      var waiting = activation(branch);
      assertEquals("NOT_ACTIVATED", waiting.get("status").getAsString());
      assertTrue(waiting.get("restartRequired").getAsBoolean());
      assertFalse(waiting.has("activePurchaseRate"));
    }
    assertEquals(401, signIn(branch.teller(), "Wrong-Password-1!").statusCode());
    assertEquals("NOT_ACTIVATED", activation(branch).get("status").getAsString());

    signIn(branch.teller());
    var current = activation(branch);
    assertEquals("CURRENT", current.get("status").getAsString());
    assertFalse(current.get("restartRequired").getAsBoolean());
    rate("17.8000", current, "activePurchaseRate");
    rate("18.6000", current, "activeSaleRate");
    assertEquals("SYNCHRONIZED", branchStatus(branch.office()).get("status").getAsString());

    var second =
        publish(operations, request("18.4000", points(branch.office(), 1, "-0.4500", "0.3500")))
            .getAsJsonArray("revisions")
            .get(0)
            .getAsJsonObject();
    assertEquals(first.get("id"), second.get("previousRevisionId"));
    var pinned = activation(branch);
    assertEquals("RESTART_REQUIRED", pinned.get("status").getAsString());
    rate("17.8000", pinned, "activePurchaseRate");
    assertEquals(first.get("id"), pinned.getAsJsonObject("activatedRevision").get("id"));
    assertEquals(second.get("id"), pinned.getAsJsonObject("publishedRevision").get("id"));
    assertEquals("RESTART_PENDING", branchStatus(branch.office()).get("status").getAsString());

    signIn(branch.teller());
    rate("17.9500", activation(branch), "activePurchaseRate");
    assertEquals("SYNCHRONIZED", branchStatus(branch.office()).get("status").getAsString());

    // The first publication is unchanged, and the audit names the operator.
    assertEquals(first, object(operations, "GET", RATES + "/" + first.get("id").getAsLong(), null));
    var audit =
        ok(operations, "GET", RATES + "/" + second.get("id").getAsLong() + "/audit", null)
            .getAsJsonArray();
    assertEquals(2, audit.size());
    for (var event : audit) {
      assertEquals("PUBLISHED", event.getAsJsonObject().get("action").getAsString());
      assertEquals(first.get("publishedBy"), event.getAsJsonObject().get("operatorId"));
    }

    // An activated rate still requires an approved execution policy to quote a trade.
    for (String path : List.of("/sales/quote", "/purchases/quote"))
      refused(
          "policy.required",
          call(branch.teller(), "POST", TELLER + path, Map.of("usdAmount", 1)));
    assertEquals(
        0,
        ok("mifos", "GET", "/exchange-rates?sourceCurrencyCode=USD&targetCurrencyCode=MXN", null)
            .getAsJsonArray()
            .size());
    var written = changed(before, rowCounts());
    assertTrue(EXPECTED_WRITES.containsAll(written), written::toString);
    assertFalse(
        fineract
            .read("SELECT string_agg(s::text,' ') FROM m_fx_teller_session s")
            .contains(SECRET));
  }

  @Test
  void branchesPublishTogetherWithTheirOwnRatesOrNotAtAll() {
    long matriz = office(), silao = office();
    var bulk =
        request(
            "18.2500",
            points(matriz, 0, "-0.4500", "0.3500"),
            points(silao, 0, "-0.5000", "0.4000"));
    var revisions = publish(operations, bulk).getAsJsonArray("revisions");
    assertEquals(2, revisions.size());
    rate("17.8000", revisions.get(0).getAsJsonObject(), "purchaseRate");
    rate("17.7500", revisions.get(1).getAsJsonObject(), "purchaseRate");
    rate("18.6500", revisions.get(1).getAsJsonObject(), "saleRate");

    var next =
        reviewed(
            operations,
            request("18.5", points(matriz, 1, "-0.45", "0.35"), points(silao, 1, "-0.5", "0.4")));
    // One branch moves on after the review: neither branch is published.
    ok(drafter, "POST", RATES, reviewed(drafter, request("18.9", points(silao, 1, "-0.5", "0.4"))));
    refused("version.conflict", call(operations, "POST", RATES + "/publish", next));
    assertEquals(1, published(matriz).size());
    assertEquals(1, published(silao).size());

    var altered = new LinkedHashMap<>(next);
    altered.put("branches", List.of(points(matriz, 1, "-0.10", "0.35")));
    refused("preview.stale", call(operations, "POST", RATES + "/publish", altered));
    next.remove("previewToken");
    next.put("branches", List.of(points(matriz, 1, "-0.45", "0.35")));
    refused("preview.stale", call(operations, "POST", RATES + "/publish", next));
    refused(
        "rate.effective.invalid",
        call(operations, "POST", RATES + "/preview", request("18", points(matriz, 1, "-18", "1"))));
  }

  @Test
  void draftingPublishingAndOfficeScopeAreSeparatelyAuthorized() throws Exception {
    long office = office();
    var branch = branch();
    var fixture = request("18.2500", points(office, 0, "-0.4500", "0.3500"));
    assertEquals(401, call(null, "POST", RATES + "/publish", fixture).statusCode());
    for (String path : List.of("/preview", "", "/publish"))
      denied(call(branch.teller(), "POST", RATES + path, fixture));
    denied(call(branch.teller(), "GET", RATES + "/context", null));

    refused(
        "publication.draft.required",
        call(publisher, "POST", RATES + "/publish", reviewed(publisher, fixture)));
    var draft = reviewed(drafter, fixture);
    denied(call(drafter, "POST", RATES + "/publish", draft));
    var saved = ok(drafter, "POST", RATES, draft).getAsJsonArray().get(0).getAsJsonObject();
    assertEquals("DRAFT", saved.get("status").getAsString());
    assertEquals(0, published(office).size());
    assertEquals("NO_PUBLISHED_RATE", branchStatus(office).get("status").getAsString());

    var released =
        publish(publisher, request("18.2500", points(office, 1, "-0.4500", "0.3500")))
            .getAsJsonArray("revisions")
            .get(0)
            .getAsJsonObject();
    assertEquals(saved.get("id"), released.get("previousRevisionId"));
    assertNotEquals(saved.get("createdBy"), released.get("publishedBy"));

    String local =
        user(
            "local",
            branch.office(),
            null,
            "READ_BASE_TELLER_FX_RATE",
            "CREATE_BASE_TELLER_FX_RATE",
            "PUBLISH_BASE_TELLER_FX_RATE");
    refused(
        "branch.forbidden",
        call(local, "POST", RATES + "/preview", request("18", points(office, 2, "-0.1", "0.1"))));
    refused("branch.forbidden", call(local, "GET", RATES + "?officeId=" + office, null));
    refused(
        "rate.not.found", call(local, "GET", RATES + "/" + released.get("id").getAsLong(), null));
    assertEquals(
        1,
        publish(local, request("18", points(branch.office(), 0, "-0.1", "0.1")))
            .getAsJsonArray("revisions")
            .size());
    var foreign =
        given()
            .relaxedHTTPSValidation()
            .header("Fineract-Platform-TenantId", "no-such-tenant")
            .auth()
            .preemptive()
            .basic("mifos", "password")
            .get(root + RATES);
    assertTrue(Set.of(400, 401).contains(foreign.statusCode()), foreign::asString);
  }

  @Test
  void makerCheckerPublishesNothingUntilSomebodyElseApproves() {
    long office = office();
    String permission = "PUBLISH_BASE_TELLER_FX_RATE";
    makerChecker(permission, true);
    try {
      var fixture = request("18.2500", points(office, 0, "-0.4500", "0.3500"));
      var pending = publish(operations, fixture);
      assertEquals("PENDING_APPROVAL", pending.get("status").getAsString());
      assertEquals(0, pending.getAsJsonArray("revisions").size());
      assertEquals("NO_PUBLISHED_RATE", status(pending, office).get("status").getAsString());
      assertEquals(
          0, ok(operations, "GET", RATES + "?officeId=" + office, null).getAsJsonArray().size());

      String approve =
          "/v1/makercheckers/" + pending.get("commandId").getAsLong() + "?command=approve";
      assertEquals(403, call(operations, "POST", approve, null).statusCode());
      assertEquals(0, published(office).size());
      // An invalid request is refused at once instead of waiting for a checker.
      var invalid = new LinkedHashMap<>(fixture);
      invalid.put("previewToken", "stale");
      refused("preview.stale", call(operations, "POST", RATES + "/publish", invalid));

      ok(checker, "POST", approve, null);
      var revision = published(office).get(0).getAsJsonObject();
      rate("17.8000", revision, "purchaseRate");
      assertNotEquals(revision.get("createdBy"), revision.get("publishedBy"));
      assertNotEquals(200, call(checker, "POST", approve, null).statusCode());
      assertEquals(1, published(office).size());
    } finally {
      makerChecker(permission, false);
    }
  }

  private static void makerChecker(String permission, boolean enabled) {
    ok("mifos", "PUT", "/v1/permissions", Map.of("permissions", Map.of(permission, enabled)));
    ok("mifos", "PUT", "/v1/configurations/name/maker-checker", Map.of("enabled", enabled));
  }

  @Test
  void simultaneousAndRepeatedPublicationsCreateOneRevision() throws Exception {
    long office = office();
    var confirmed =
        reviewed(operations, request("18.2500", points(office, 0, "-0.4500", "0.3500")));
    List<Callable<Response>> attempts = new ArrayList<>();
    for (int i = 0; i < 4; i++)
      attempts.add(() -> call(operations, "POST", RATES + "/publish", confirmed));
    int successes = 0;
    try (var pool = Executors.newFixedThreadPool(attempts.size())) {
      for (var attempt : pool.invokeAll(attempts)) {
        var r = attempt.get();
        if (r.statusCode() == 200) successes++;
        else refused("version.conflict", r);
      }
    }
    assertEquals(1, successes);
    assertEquals(1, published(office).size());

    // A retry after a lost response returns the first outcome when it repeats the key.
    var next = reviewed(operations, request("18.3", points(office, 1, "-0.45", "0.35")));
    var key = Map.of("Idempotency-Key", "web1863-" + SEQUENCE.incrementAndGet());
    var first = call(operations, "POST", RATES + "/publish", next, key);
    var retry = call(operations, "POST", RATES + "/publish", next, key);
    assertEquals(200, first.statusCode(), first::asString);
    assertEquals(200, retry.statusCode(), retry::asString);
    assertEquals(
        JsonParser.parseString(first.asString()).getAsJsonObject().get("revisions"),
        JsonParser.parseString(retry.asString()).getAsJsonObject().get("revisions"));
    assertEquals(2, published(office).size());
  }

  @Test
  void customersAreFoundByNameAndByNumberInsideTheTellersOffices() throws Exception {
    var branch = branch();
    var elsewhere = branch();
    List<Long> ids = new ArrayList<>();
    for (String lastname : List.of("Ríos", "Rivas", "Rivera", "Solís 100%"))
      ids.add(client(branch.office(), "Aurora", lastname, true));
    long inactive = client(branch.office(), "Aurora", "Pendiente", false);
    client(elsewhere.office(), "Aurora", "Rivas", true);

    var page = customers(branch.teller(), "name=aurora&limit=2&offset=0");
    assertEquals(5, page.get("totalFilteredRecords").getAsInt());
    assertEquals(2, page.getAsJsonArray("pageItems").size());
    var all = new ArrayList<Long>();
    for (int offset = 0; offset < 6; offset += 2)
      customers(branch.teller(), "name=aurora&limit=2&offset=" + offset)
          .getAsJsonArray("pageItems")
          .forEach(c -> all.add(c.getAsJsonObject().get("id").getAsLong()));
    ids.add(inactive);
    assertEquals(ids, all);
    assertEquals(
        0, customers(branch.teller(), "name=aurora&offset=10").getAsJsonArray("pageItems").size());

    var rivas = customers(branch.teller(), "name=riVAS");
    assertEquals(1, rivas.get("totalFilteredRecords").getAsInt());
    var found = rivas.getAsJsonArray("pageItems").get(0).getAsJsonObject();
    assertEquals(branch.office(), found.get("officeId").getAsLong());
    assertTrue(found.get("active").getAsBoolean());
    var pending = customers(branch.teller(), "name=Pendiente").getAsJsonArray("pageItems").get(0);
    assertFalse(pending.getAsJsonObject().get("active").getAsBoolean());
    // Wildcards are ordinary characters.
    assertEquals(
        1, customers(branch.teller(), "name=100%25").get("totalFilteredRecords").getAsInt());
    assertEquals(
        0, customers(branch.teller(), "name=a_rora").get("totalFilteredRecords").getAsInt());

    String number = found.get("number").getAsString();
    var byNumber = customers(branch.teller(), "clientNumber=" + number);
    assertEquals(1, byNumber.get("totalFilteredRecords").getAsInt());
    assertEquals(found, byNumber.getAsJsonArray("pageItems").get(0));
    assertEquals(
        0,
        customers(elsewhere.teller(), "clientNumber=" + number)
            .get("totalFilteredRecords")
            .getAsInt());
    refused("search.invalid", search(branch.teller(), "name=%20"));
    refused("search.invalid", search(branch.teller(), "name=aurora&limit=101"));
  }

  /** The query is already URL-encoded. */
  private static Response search(String teller, String query) {
    return given()
        .relaxedHTTPSValidation()
        .urlEncodingEnabled(false)
        .header("Fineract-Platform-TenantId", "default")
        .auth()
        .preemptive()
        .basic(teller, SECRET)
        .get(root + TELLER + "/customers?" + query);
  }

  private static JsonObject customers(String teller, String query) {
    var r = search(teller, query);
    assertEquals(200, r.statusCode(), () -> query + ": " + r.asString());
    return JsonParser.parseString(r.asString()).getAsJsonObject();
  }

  private static long client(long office, String firstname, String lastname, boolean active) {
    var body =
        dated(
            Map.of(
                "officeId",
                office,
                "legalFormId",
                1,
                "firstname",
                firstname,
                "lastname",
                lastname,
                "active",
                active,
                "submittedOnDate",
                "2026-01-01"));
    if (active) body.put("activationDate", "2026-01-01");
    return object("mifos", "POST", "/v1/clients", body).get("resourceId").getAsLong();
  }

  @Test
  void aNewBusinessDateNeedsItsOwnRateAndANewSession() throws Exception {
    var branch = branch();
    publish(operations, request("18.2500", points(branch.office(), 0, "-0.4500", "0.3500")));
    signIn(branch.teller());
    assertEquals("CURRENT", activation(branch).get("status").getAsString());
    var yesterday =
        reviewed(operations, request("18.3", points(branch.office(), 1, "-0.45", "0.35")));

    var tomorrow = today().plusDays(1);
    ok("mifos", "PUT", "/v1/configurations/name/enable-business-date", Map.of("enabled", true));
    ok(
        "mifos",
        "POST",
        "/v1/businessdate",
        dated(Map.of("type", "BUSINESS_DATE", "date", tomorrow.toString())));
    assertEquals(tomorrow, today());
    fund(branch.cashier(), branch.office());

    refused(
        "publication.date.unsupported", call(operations, "POST", RATES + "/publish", yesterday));
    var none = activation(branch);
    assertEquals("NO_PUBLISHED_RATE", none.get("status").getAsString());
    assertFalse(none.has("activePurchaseRate"));
    publish(operations, request("18.7000", points(branch.office(), 0, "-0.4500", "0.3500")));
    var expired = activation(branch);
    assertEquals("SESSION_EXPIRED", expired.get("status").getAsString());
    assertTrue(expired.get("restartRequired").getAsBoolean());
    assertFalse(expired.has("activePurchaseRate"));
    signIn(branch.teller());
    rate("18.2500", activation(branch), "activePurchaseRate");
  }
}
