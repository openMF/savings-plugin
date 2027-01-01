package org.apache.fineract.baseteller.foreigncurrency;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * WEB-1863 trades over authenticated HTTP against a native Fineract and PostgreSQL of their own.
 *
 * <p>Customers, documents, accounts, drawers, cash and rates are created through the public APIs.
 * SQL reads results back, ages a preview and injects database failures. It never writes cash,
 * journals or trades.
 */
class FxTradeApiHttpIntegrationTest {
  private static final String FX = "/v2/base-teller/foreign-currency";
  private static final String RATES = "/v2/foreign-currency/rates";
  private static final String HISTORY = "/v2/base-teller/transaction-history";
  private static final String CLOSING = "/v2/base-teller/end-of-day-closing";
  private static final String ERROR = "error.msg.base.teller.fx.";
  private static final String SECRET = "Fx-Trade-63-Synthetic!";
  private static final Gson GSON = new Gson();
  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  /** Fineract's own scheduler bookkeeping, which runs beside any test. */
  private static final Pattern SCHEDULER = Pattern.compile("(?i)(batch_|job|scheduled_|qrtz).*");

  private static final Map<String, Map<String, Integer>> FLOAT =
      Map.of(
          "USD", Map.of("100", 10, "50", 10, "20", 10, "10", 10, "5", 10, "1", 10),
          "MXN",
              Map.of(
                  "500", 30, "200", 10, "100", 10, "50", 10, "20", 10, "10", 10, "5", 10, "2", 10,
                  "1", 10));

  private static final String SALE_USD = "100x3 20x2 10x1";
  private static final String SALE_MXN = "500x12 200x2 100x1 10x1";
  private static final String PURCHASE_USD = "100x4 50x1 20x1 10x1 5x1";
  private static final String PURCHASE_MXN = "500x17 100x1 20x1 10x1 2x1 1x1";

  private static FxNativeTestSupport fineract;
  private static String root;
  private static LocalDate today;
  private static long tellerRole;
  private static long readerRole;
  private static long authorizerRole;
  private static long documentType;
  private static long secondDocumentType;
  private static long tellerCash;
  private static long tellerCashMapping;
  private static long usdPosition;
  private static long mxnPosition;
  private static Response withoutPolicy;

  /** A branch with a head cashier, one open drawer in both currencies and one customer. */
  private record Branch(
      long office,
      long window,
      long head,
      String authorizer,
      long cashier,
      String teller,
      long client,
      long identifier,
      String document,
      Long rate) {}

  @BeforeAll
  static void setup() throws Exception {
    fineract = new FxNativeTestSupport();
    root = fineract.baseUrl() + "/fineract-provider/api";
    ok("mifos", "PUT", "/v1/currencies", Map.of("currencies", List.of("USD", "MXN")));
    today =
        LocalDate.parse(
            object("mifos", "GET", RATES + "/context", null).get("businessDate").getAsString());
    for (var currency : FLOAT.entrySet())
      for (String value : currency.getValue().keySet())
        ok(
            "mifos",
            "POST",
            "/v2/base-teller/denominations",
            Map.of(
                "identifier",
                currency.getKey() + "-" + value,
                "currencyCode",
                currency.getKey(),
                "value",
                new BigDecimal(value),
                "denominationType",
                currency.getKey().equals("MXN") && new BigDecimal(value).intValue() < 20
                    ? "COIN"
                    : "BANKNOTE",
                "active",
                true));
    account("Synthetic vault cash", 101, 1);
    tellerCash = account("Synthetic teller cash", 102, 1);
    account("Synthetic opening balances", 300, 3);
    usdPosition = account("Synthetic USD position", null, 1);
    mxnPosition = account("Synthetic MXN position", null, 1);
    tellerCashMapping = mappingOf(tellerCash);
    long code = 0;
    for (var c : ok("mifos", "GET", "/v1/codes", null).getAsJsonArray())
      if (c.getAsJsonObject().get("name").getAsString().equals("Customer Identifier"))
        code = c.getAsJsonObject().get("id").getAsLong();
    documentType = documentType(code, "Synthetic FX ID", 1);
    secondDocumentType = documentType(code, "Synthetic second FX ID", 2);
    tellerRole =
        role(
            "READ_BASE_TELLER_FX",
            "CREATE_BASE_TELLER_FX_SALE",
            "CREATE_BASE_TELLER_FX_PURCHASE",
            "REPRINT_BASE_TELLER_FX",
            "READ_CLIENT",
            "READ_BASE_TELLER_TRANSACTION_HISTORY",
            "READ_BASE_TELLER_TRANSACTION_REVERSAL",
            "READ_BASE_TELLER_CASH_INVENTORY",
            "READ_BASE_TELLER_END_OF_DAY_CLOSING",
            "CREATE_BASE_TELLER_END_OF_DAY_CLOSING",
            "SETTLECASHFROMCASHIER_TELLER");
    readerRole = role("READ_BASE_TELLER_FX", "READ_CLIENT");
    authorizerRole = role("AUTHORIZE_BASE_TELLER_END_OF_DAY_CLOSING");
    var first = branch();
    withoutPolicy = call(first.teller(), "POST", FX + "/sales/quote", Map.of("usdAmount", 1));
    policy(0, usdPosition, mxnPosition);
  }

  @AfterAll
  static void cleanup() {
    if (fineract != null) fineract.close();
  }

  // ------------------------------------------------------------------------------- HTTP helpers

  private static Response call(String user, String method, String path, Object body) {
    return call(user, method, path, body, 0);
  }

  private static Response call(
      String user, String method, String path, Object body, int timeoutMillis) {
    var request =
        given()
            .relaxedHTTPSValidation()
            .header("Fineract-Platform-TenantId", "default")
            .contentType("application/json");
    if (timeoutMillis > 0)
      request.config(
          RestAssured.config()
              .httpClient(
                  HttpClientConfig.httpClientConfig()
                      .setParam("http.socket.timeout", timeoutMillis)));
    request.relaxedHTTPSValidation();
    if (user != null)
      request.auth().preemptive().basic(user, user.equals("mifos") ? "password" : SECRET);
    if (body != null) request.body(body instanceof String ? body : GSON.toJson(body));
    return request.request(method, root + path);
  }

  private static JsonElement ok(String user, String method, String path, Object body) {
    var r = call(user, method, path, body);
    assertEquals(200, r.statusCode(), () -> method + " " + path + ": " + r.asString());
    return JsonParser.parseString(r.asString());
  }

  private static JsonObject object(String user, String method, String path, Object body) {
    return ok(user, method, path, body).getAsJsonObject();
  }

  private static long create(String path, Object body) {
    return object("mifos", "POST", path, body).get("resourceId").getAsLong();
  }

  private static String code(Response r) {
    return r.jsonPath().getString("errors[0].userMessageGlobalisationCode");
  }

  private static void refused(String code, Response r) {
    assertEquals(403, r.statusCode(), r::asString);
    assertEquals(ERROR + code, code(r), r::asString);
  }

  /** Stopped by Fineract's permissions, before any rule of the operation. */
  private static void denied(Response r) {
    assertEquals(403, r.statusCode(), r::asString);
    assertFalse(r.asString().contains("error.msg.base.teller."), r::asString);
  }

  private static void amount(String expected, JsonElement actual) {
    assertNotNull(actual, () -> expected + " is missing");
    amount(expected, actual.getAsBigDecimal());
  }

  private static void amount(String expected, BigDecimal actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> expected + " != " + actual);
  }

  // ------------------------------------------------------------------------------ synthetic data

  private static Map<String, Object> dated(Object... pairs) {
    var body = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) body.put(pairs[i].toString(), pairs[i + 1]);
    body.put("dateFormat", "yyyy-MM-dd");
    body.put("locale", "en");
    return body;
  }

  private static long account(String name, Integer activity, int type) {
    long id =
        create(
            "/v1/glaccounts",
            Map.of(
                "name",
                name,
                "glCode",
                "FX" + SEQUENCE.incrementAndGet(),
                "type",
                type,
                "usage",
                1,
                "manualEntriesAllowed",
                true));
    if (activity != null)
      create(
          "/v1/financialactivityaccounts",
          Map.of("financialActivityId", activity, "glAccountId", id));
    return id;
  }

  private static long mappingOf(long account) {
    for (var m : ok("mifos", "GET", "/v1/financialactivityaccounts", null).getAsJsonArray())
      if (m.getAsJsonObject().getAsJsonObject("glAccountData").get("id").getAsLong() == account)
        return m.getAsJsonObject().get("id").getAsLong();
    return fail("No financial activity is mapped to account " + account);
  }

  private static JsonObject policy(long expectedVersion, long usdAccount, long mxnAccount) {
    return object(
        "mifos",
        "PUT",
        FX + "/execution-policy",
        policyBody(expectedVersion, usdAccount, mxnAccount));
  }

  private static Map<String, Object> policyBody(
      long expectedVersion, long usdAccount, long mxnAccount) {
    return Map.of(
        "quoteCurrency",
        "MXN",
        "expectedVersion",
        expectedVersion,
        "usdPositionAccountId",
        usdAccount,
        "quotePositionAccountId",
        mxnAccount,
        "maximumSaleUsd",
        1000,
        "maximumPurchaseUsd",
        1000,
        "previewValiditySeconds",
        600,
        "approvalReference",
        "Synthetic test approval");
  }

  private static long policyVersion() {
    return object("mifos", "GET", FX + "/execution-policy", null)
        .getAsJsonObject("policy")
        .get("version")
        .getAsLong();
  }

  private static long role(String... permissions) {
    long role =
        create(
            "/v1/roles",
            Map.of(
                "name", "FX trade " + SEQUENCE.incrementAndGet(), "description", "Synthetic role"));
    var granted = new HashMap<String, Boolean>();
    for (String permission : permissions) granted.put(permission, true);
    ok("mifos", "PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted));
    return role;
  }

  private static String user(String name, long office, Long staff, long role) {
    String username = name + SEQUENCE.incrementAndGet();
    var body =
        new HashMap<String, Object>(
            Map.ofEntries(
                Map.entry("username", username),
                Map.entry("firstname", "Synthetic"),
                Map.entry("lastname", name),
                Map.entry("email", username + "@example.invalid"),
                Map.entry("officeId", office),
                Map.entry("roles", List.of(role)),
                Map.entry("sendPasswordToEmail", false),
                Map.entry("password", SECRET),
                Map.entry("repeatPassword", SECRET),
                Map.entry("passwordNeverExpires", true)));
    if (staff != null) body.put("staffId", staff);
    create("/v1/users", body);
    return username;
  }

  private static long staff(long office, String name) {
    return create(
        "/v1/staff",
        dated(
            "officeId",
            office,
            "firstname",
            "Synthetic",
            "lastname",
            name + " " + SEQUENCE.incrementAndGet(),
            "isLoanOfficer",
            false,
            "isActive",
            true,
            "joiningDate",
            "2020-01-01"));
  }

  private static long cashier(long window, long staff) {
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + window + "/cashiers",
        dated(
            "staffId",
            staff,
            "description",
            "WEB-1863",
            "isFullDay",
            true,
            "startDate",
            today.minusDays(5).toString(),
            "endDate",
            today.plusDays(30).toString()));
    for (var c :
        object("mifos", "GET", "/v1/tellers/" + window + "/cashiers", null)
            .getAsJsonArray("cashiers"))
      if (c.getAsJsonObject().get("staffId").getAsLong() == staff)
        return c.getAsJsonObject().get("id").getAsLong();
    return fail("Cashier not found");
  }

  private static void allocate(
      String type, long office, String currency, int floats, Long from, Long to) {
    BigDecimal total = BigDecimal.ZERO;
    var lines = new ArrayList<Map<String, Object>>();
    for (var line : FLOAT.get(currency).entrySet()) {
      int quantity = line.getValue() * floats;
      BigDecimal value = new BigDecimal(line.getKey());
      total = total.add(value.multiply(BigDecimal.valueOf(quantity)));
      lines.add(
          Map.of(
              "denominationId",
              currency + "-" + line.getKey(),
              "value",
              value,
              "quantity",
              quantity));
    }
    var body = new HashMap<String, Object>();
    body.put("idempotencyKey", UUID.randomUUID().toString());
    body.put("operationType", type);
    body.put("officeId", office);
    body.put("businessDate", today.toString());
    body.put("currencyCode", currency);
    body.put("amount", total);
    body.put("denominations", lines);
    body.put("sourceCashierId", from);
    body.put("destinationCashierId", to);
    ok("mifos", "POST", "/v2/base-teller/cash-allocations", body);
  }

  private static long client(long office) {
    return create(
        "/v1/clients",
        dated(
            "officeId",
            office,
            "legalFormId",
            1,
            "firstname",
            "Synthetic",
            "lastname",
            "Customer " + SEQUENCE.incrementAndGet(),
            "active",
            true,
            "activationDate",
            today.toString()));
  }

  private static long documentType(long code, String name, int position) {
    return object(
            "mifos",
            "POST",
            "/v1/codes/" + code + "/codevalues",
            Map.of("name", name, "isActive", true, "position", position))
        .get("subResourceId")
        .getAsLong();
  }

  private static long identifier(long client, String document, LocalDate expiry) {
    return identifier(client, documentType, document, expiry);
  }

  /** Fineract keeps one active document of each type per customer. */
  private static long identifier(long client, long type, String document, LocalDate expiry) {
    var body = dated("documentTypeId", type, "documentKey", document, "status", "ACTIVE");
    if (expiry != null) body.put("expiryDate", expiry.toString());
    var created = object("mifos", "POST", "/v1/clients/" + client + "/identifiers", body);
    assertTrue(created.has("resourceId"), created::toString);
    return Long.parseLong(
        read("SELECT id FROM m_client_identifier WHERE document_key='" + document + "'"));
  }

  private static long office() {
    return create(
        "/v1/offices",
        dated(
            "parentId",
            1,
            "name",
            "Synthetic branch " + SEQUENCE.incrementAndGet(),
            "openingDate",
            "2020-01-01"));
  }

  private static Branch branch() {
    return branch(true, "USD", "MXN");
  }

  private static Branch branch(boolean priced, String... opened) {
    long office = office();
    long window =
        create(
            "/v1/tellers",
            dated(
                "officeId",
                office,
                "name",
                "Synthetic window " + SEQUENCE.incrementAndGet(),
                "description",
                "WEB-1863",
                "status",
                300,
                "startDate",
                "2020-01-01"));
    long headStaff = staff(office, "Head"), tellerStaff = staff(office, "Teller");
    long head = cashier(window, headStaff), cashier = cashier(window, tellerStaff);
    for (String currency : opened) {
      allocate("SAFE_VAULT_OPENING", office, currency, 4, null, null);
      allocate("HEAD_CASHIER_ALLOCATION", office, currency, 4, null, head);
      allocate("OPERATIONAL_TELLER_ALLOCATION", office, currency, 1, head, cashier);
    }
    long client = client(office);
    String document = "SYNTH-" + SEQUENCE.incrementAndGet() + "-0042";
    long identifier = identifier(client, document, today.plusYears(1));
    String teller = user("teller", office, tellerStaff, tellerRole);
    if (priced) publish(office, 0, "-0.4500", "0.3500");
    signIn(teller);
    return new Branch(
        office,
        window,
        head,
        user("head", office, headStaff, authorizerRole),
        cashier,
        teller,
        client,
        identifier,
        document,
        priced ? activeRate(teller) : null);
  }

  private static void publish(long office, long version, String buyPoints, String sellPoints) {
    var request =
        new LinkedHashMap<String, Object>(
            Map.of(
                "effectiveDate",
                today.toString(),
                "baseCurrency",
                "USD",
                "quoteCurrency",
                "MXN",
                "dailyBaseRate",
                new BigDecimal("18.2500"),
                "branches",
                List.of(
                    Map.of(
                        "officeId",
                        office,
                        "expectedVersion",
                        version,
                        "buyPoints",
                        new BigDecimal(buyPoints),
                        "sellPoints",
                        new BigDecimal(sellPoints)))));
    request.put(
        "previewToken",
        object("mifos", "POST", RATES + "/preview", request).get("previewToken").getAsString());
    assertEquals(
        "PUBLISHED",
        object("mifos", "POST", RATES + "/publish", request).get("status").getAsString());
  }

  /** The web app's login, which starts a teller session and pins the published rate to it. */
  private static void signIn(String user) {
    var r = call(null, "POST", "/v1/authentication", Map.of("username", user, "password", SECRET));
    assertEquals(200, r.statusCode(), r::asString);
  }

  private static JsonObject context(String teller) {
    return object(teller, "GET", FX + "/context", null);
  }

  private static long activeRate(String teller) {
    return context(teller)
        .getAsJsonObject("rateActivation")
        .getAsJsonObject("activatedRevision")
        .get("id")
        .getAsLong();
  }

  // ------------------------------------------------------------------------------------- trades

  private static List<Map<String, Object>> lines(String currency, String breakdown) {
    return Arrays.stream(breakdown.split(" "))
        .map(line -> line.split("x"))
        .map(
            line ->
                Map.<String, Object>of(
                    "denominationId", currency + "-" + line[0], "quantity", Long.valueOf(line[1])))
        .toList();
  }

  private static Map<String, Object> trade(Branch b, String usd, String usdCash, String mxnCash) {
    var request = new LinkedHashMap<String, Object>();
    request.put("clientId", b.client());
    request.put("quoteCurrency", "MXN");
    request.put("usdAmount", new BigDecimal(usd));
    request.put("rateId", b.rate());
    request.put("usdDenominations", lines("USD", usdCash));
    request.put("quoteDenominations", lines("MXN", mxnCash));
    return request;
  }

  /** The teller types the document for a purchase, as the screen asks for it. */
  private static Map<String, Object> identified(Branch b, Map<String, Object> request) {
    request.put("identificationTypeId", documentType);
    request.put("identificationReference", b.document());
    request.put("reference", "SYNTH-REF-" + SEQUENCE.incrementAndGet());
    return request;
  }

  private static Map<String, Object> sale(Branch b) {
    return trade(b, "350.00", SALE_USD, SALE_MXN);
  }

  private static Map<String, Object> purchase(Branch b) {
    return identified(b, trade(b, "485.00", PURCHASE_USD, PURCHASE_MXN));
  }

  private static Map<String, Object> with(Map<String, Object> request, Object... pairs) {
    var copy = new LinkedHashMap<>(request);
    for (int i = 0; i < pairs.length; i += 2)
      if (pairs[i + 1] == null) copy.remove(pairs[i].toString());
      else copy.put(pairs[i].toString(), pairs[i + 1]);
    return copy;
  }

  /** Reviews a trade and returns the request that confirms it with a new key. */
  private static Map<String, Object> reviewed(Branch b, String path, Map<String, Object> request) {
    var preview = object(b.teller(), "POST", FX + path + "/preview", request);
    return with(
        request,
        "previewToken",
        preview.get("previewToken").getAsString(),
        "idempotencyKey",
        UUID.randomUUID().toString());
  }

  private static JsonObject execute(Branch b, String path, Map<String, Object> request) {
    return object(b.teller(), "POST", FX + path, reviewed(b, path, request));
  }

  private static String read(String sql) {
    try {
      return fineract.read(sql);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static BigDecimal nativeBalance(long cashier, String currency) {
    return new BigDecimal(
        read(
            "SELECT COALESCE(SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount ELSE -txn_amount"
                + " END),0) FROM m_cashier_transactions WHERE cashier_id="
                + cashier
                + " AND currency_code='"
                + currency
                + "'"));
  }

  private static Map<String, Long> drawer(Branch b, String currency) {
    var held = new TreeMap<String, Long>();
    for (var d :
        ok(b.teller(), "GET", FX + "/denominations?currencyCode=" + currency, null)
            .getAsJsonArray())
      held.put(
          d.getAsJsonObject().get("id").getAsString().substring(4),
          d.getAsJsonObject().get("availableQuantity").getAsLong());
    return held;
  }

  private static Map<String, Long> opening(String currency, String... changes) {
    var held = new TreeMap<String, Long>();
    FLOAT.get(currency).forEach((value, quantity) -> held.put(value, quantity.longValue()));
    for (String change : changes)
      for (String line : change.substring(1).split(" ")) {
        var parts = line.split("x");
        held.merge(
            parts[0], (change.startsWith("-") ? -1 : 1) * Long.parseLong(parts[1]), Long::sum);
      }
    return held;
  }

  private static long trades(Branch b) {
    return Long.parseLong(
        read("SELECT COUNT(*) FROM m_fx_transaction WHERE cashier_id=" + b.cashier()));
  }

  /** Row counts of every table in the tenant, so an unexpected write anywhere is noticed. */
  private static Map<String, String> rowCounts() {
    var counts = new TreeMap<String, String>();
    for (String row :
        read("SELECT table_name||'='||(xpath('/row/c/text()',query_to_xml(format('SELECT"
                + " COUNT(*) AS c FROM %I',table_name),false,true,'')))[1]::text FROM"
                + " information_schema.tables WHERE table_schema='public' AND"
                + " table_type='BASE TABLE'")
            .split("\n")) {
      var parts = row.split("=");
      if (!SCHEDULER.matcher(parts[0]).matches()) counts.put(parts[0], parts[1]);
    }
    assertTrue(counts.containsKey("acc_gl_journal_entry"));
    assertTrue(counts.containsKey("m_cashier_transactions"));
    counts.put(
        "folios",
        read("SELECT string_agg(operation||last_number,',' ORDER BY operation) FROM m_fx_folio"));
    return counts;
  }

  private static Set<String> changed(Map<String, String> before, Map<String, String> after) {
    var changed = new TreeSet<String>();
    after.forEach(
        (table, rows) -> {
          if (!rows.equals(before.get(table))) changed.add(table);
        });
    return changed;
  }

  private static <T> List<T> together(List<Callable<T>> actions) throws Exception {
    try (var pool = Executors.newFixedThreadPool(actions.size())) {
      var results = new ArrayList<T>();
      for (var job : pool.invokeAll(actions)) results.add(job.get());
      return results;
    }
  }

  // --------------------------------------------------------------------------------------- tests

  @Test
  void aSaleAndAPurchaseMoveBothCurrenciesAndReconcileEverywhere() {
    var b = branch();
    var capabilities = context(b.teller()).getAsJsonObject("capabilities");
    assertTrue(capabilities.get("executionEnabled").getAsBoolean(), capabilities::toString);
    assertEquals(opening("USD"), drawer(b, "USD"));
    BigDecimal usdBefore = nativeBalance(b.cashier(), "USD");
    BigDecimal mxnBefore = nativeBalance(b.cashier(), "MXN");

    var sale = execute(b, "/sales", sale(b));
    assertEquals("COMPLETED", sale.get("status").getAsString());
    assertTrue(sale.get("folio").getAsString().matches("V-[0-9]{6}"), sale::toString);
    amount("18.6", sale.getAsJsonObject("rate").get("appliedRate"));
    amount("350.00", sale.get("usdAmount"));
    amount("6510.00", sale.get("quoteAmount"));
    assertEquals("OUTFLOW", sale.getAsJsonObject("usdCash").get("direction").getAsString());
    assertEquals("INFLOW", sale.getAsJsonObject("quoteCash").get("direction").getAsString());
    assertEquals(opening("USD", "-" + SALE_USD), drawer(b, "USD"));
    assertEquals(opening("MXN", "+" + SALE_MXN), drawer(b, "MXN"));
    journals(b, sale, "MXN", "6510.00", tellerCash, mxnPosition);
    journals(b, sale, "USD", "350.00", usdPosition, tellerCash);

    var purchase = execute(b, "/purchases", purchase(b));
    assertTrue(purchase.get("folio").getAsString().matches("C-[0-9]{6}"), purchase::toString);
    amount("17.8", purchase.getAsJsonObject("rate").get("appliedRate"));
    amount("485.00", purchase.get("usdAmount"));
    amount("8633.00", purchase.get("quoteAmount"));
    assertEquals("INFLOW", purchase.getAsJsonObject("usdCash").get("direction").getAsString());
    assertEquals("OUTFLOW", purchase.getAsJsonObject("quoteCash").get("direction").getAsString());
    journals(b, purchase, "USD", "485.00", tellerCash, usdPosition);
    journals(b, purchase, "MXN", "8633.00", mxnPosition, tellerCash);

    assertEquals(opening("USD", "-" + SALE_USD, "+" + PURCHASE_USD), drawer(b, "USD"));
    assertEquals(opening("MXN", "+" + SALE_MXN, "-" + PURCHASE_MXN), drawer(b, "MXN"));
    amount("135.00", nativeBalance(b.cashier(), "USD").subtract(usdBefore));
    amount("-2123.00", nativeBalance(b.cashier(), "MXN").subtract(mxnBefore));
    monitoring(b, "USD", "1860", "485", "350", "1995");
    monitoring(b, "MXN", "18880", "6510", "8633", "16757");
    // Fineract's own cashier summary agrees, so native settlement sees the same drawer.
    for (var expected : Map.of("USD", "1995", "MXN", "16757").entrySet())
      amount(
          expected.getValue(),
          object(
                  "mifos",
                  "GET",
                  "/v1/tellers/"
                      + b.window()
                      + "/cashiers/"
                      + b.cashier()
                      + "/summaryandtransactions?currencyCode="
                      + expected.getKey(),
                  null)
              .get("netCash"));
  }

  private static void journals(
      Branch b, JsonObject trade, String currency, String amount, long debit, long credit) {
    String id = null;
    for (var p : trade.getAsJsonArray("postings"))
      if (p.getAsJsonObject().get("currencyCode").getAsString().equals(currency))
        id = p.getAsJsonObject().get("accountingTransactionId").getAsString();
    assertEquals(
        "1:%1$d:%3$s,2:%2$d:%3$s".formatted(credit, debit, amount),
        read(
            "SELECT string_agg(type_enum||':'||account_id||':'||round(amount,2),',' ORDER BY"
                + " type_enum) FROM acc_gl_journal_entry WHERE transaction_id='"
                + id
                + "' AND currency_code='"
                + currency
                + "' AND office_id="
                + b.office()
                + " AND entry_date='"
                + today
                + "' AND ref_num='"
                + trade.get("folio").getAsString()
                + "'"));
  }

  private static void monitoring(
      Branch b, String currency, String initial, String in, String out, String balance) {
    var rows =
        ok(
                b.teller(),
                "GET",
                "/v2/base-teller/cash-inventory?custodianKey=TELLER:"
                    + b.cashier()
                    + "&transactionType=CASH&currencyCode="
                    + currency,
                null)
            .getAsJsonArray();
    assertEquals(1, rows.size());
    var row = rows.get(0).getAsJsonObject();
    amount(initial, row.get("initialBalance"));
    amount(in, row.get("accumulatedInflows"));
    amount(out, row.get("accumulatedOutflows"));
    amount(balance, row.get("balance"));
  }

  @Test
  void historyShowsOneTradePerOperationAndReprintsItsOriginalReceipt() {
    var b = branch();
    execute(b, "/sales", sale(b));
    var request = reviewed(b, "/purchases", purchase(b));
    var original = call(b.teller(), "POST", FX + "/purchases", request);
    assertEquals(200, original.statusCode(), original::asString);
    var purchase = JsonParser.parseString(original.asString()).getAsJsonObject();
    long id = purchase.get("id").getAsLong();

    var all = object(b.teller(), "GET", HISTORY + "?concept=FOREIGN_CURRENCY", null);
    assertEquals(2, all.get("totalFilteredRecords").getAsInt());
    // Dollars and pesos are never added together.
    for (var t : all.getAsJsonArray("totalsByCurrency")) {
      boolean usd = t.getAsJsonObject().get("currencyCode").getAsString().equals("USD");
      amount(usd ? "485" : "6510", t.getAsJsonObject().get("totalInflows"));
      amount(usd ? "350" : "8633", t.getAsJsonObject().get("totalOutflows"));
    }
    assertEquals(2, all.getAsJsonArray("totalsByCurrency").size());
    // The native movements behind a trade are not listed as transactions of their own.
    var everything = object(b.teller(), "GET", HISTORY + "?limit=100", null);
    for (var item : everything.getAsJsonArray("items"))
      assertFalse(
          item.getAsJsonObject().get("historyId").getAsString().startsWith("CASHIER_TRANSACTION:"),
          item::toString);

    for (String reference :
        List.of(purchase.get("folio").getAsString(), request.get("reference").toString())) {
      var found = object(b.teller(), "GET", HISTORY + "?reference=" + reference, null);
      assertEquals(1, found.get("totalFilteredRecords").getAsInt(), reference);
    }
    for (String currency : List.of("USD", "MXN"))
      assertEquals(
          2,
          object(
                  b.teller(),
                  "GET",
                  HISTORY + "?concept=FOREIGN_CURRENCY&currencyCode=" + currency,
                  null)
              .get("totalFilteredRecords")
              .getAsInt());
    var found = object(b.teller(), "GET", HISTORY + "?operation=FOREIGN_CURRENCY_PURCHASE", null);
    assertEquals(1, found.get("totalFilteredRecords").getAsInt());
    var item = found.getAsJsonArray("items").get(0).getAsJsonObject();
    assertEquals("FX_TRANSACTION:" + id, item.get("historyId").getAsString());
    var currencies = item.getAsJsonObject("foreignCurrency");
    amount("485", currencies.get("baseAmount"));
    assertEquals("INFLOW", currencies.get("baseDirection").getAsString());
    amount("8633", currencies.get("quoteAmount"));
    assertEquals("OUTFLOW", currencies.get("quoteDirection").getAsString());
    amount("17.8", currencies.get("appliedRate"));

    var detail = object(b.teller(), "GET", HISTORY + "/FX_TRANSACTION:" + id, null);
    assertEquals(b.client(), detail.getAsJsonObject("client").get("id").getAsLong());
    assertTrue(detail.get("receiptSupported").getAsBoolean());
    var cash =
        object(b.teller(), "GET", HISTORY + "/FX_TRANSACTION:" + id + "/denominations", null);
    assertEquals(5, cash.getAsJsonArray("receivedDenominations").size());
    assertEquals(6, cash.getAsJsonArray("deliveredDenominations").size());

    var before = rowCounts();
    String receipt =
        call(b.teller(), "GET", FX + "/transactions/" + id + "/receipt", null).asString();
    assertEquals(original.asString(), receipt);
    assertEquals(
        purchase,
        object(b.teller(), "GET", HISTORY + "/FX_TRANSACTION:" + id + "/receipt", null)
            .get("receipt"));
    assertEquals(purchase, object(b.teller(), "GET", FX + "/transactions/" + id, null));
    assertEquals(Set.of(), changed(before, rowCounts()));
    assertFalse(receipt.contains(b.document()), "The receipt shows the whole document number");
    assertEquals(
        "****0042",
        purchase.getAsJsonObject("identification").get("maskedReference").getAsString());
    for (String field :
        List.of("institution", "operatorName", "businessDate", "executedAt", "reference"))
      assertFalse(purchase.get(field).getAsString().isBlank(), field);

    var reversal =
        object(
            b.teller(), "GET", "/v2/base-teller/transaction-reversals/FX_TRANSACTION:" + id, null);
    assertTrue(
        reversal.toString().contains("Foreign currency trades cannot be reversed"),
        reversal::toString);
  }

  @Test
  void endOfDayClosesTheDrawerWithoutDifferencesAndStopsFurtherTrades() {
    var b = branch();
    var sale = reviewed(b, "/sales", sale(b));
    var original = call(b.teller(), "POST", FX + "/sales", sale);
    assertEquals(200, original.statusCode(), original::asString);
    execute(b, "/purchases", purchase(b));
    var pending = reviewed(b, "/sales", sale(b));

    var counted = new ArrayList<Map<String, Object>>();
    for (String currency : List.of("USD", "MXN")) {
      var lines = new ArrayList<Map<String, Object>>();
      drawer(b, currency)
          .forEach(
              (value, quantity) ->
                  lines.add(
                      Map.of("denominationId", currency + "-" + value, "quantity", quantity)));
      counted.add(
          Map.of(
              "currencyCode",
              currency,
              "denominations",
              lines,
              "vouchers",
              0,
              "checks",
              List.of()));
    }
    Map<String, Object> request =
        Map.of("cashierId", b.cashier(), "businessDate", today.toString(), "currencies", counted);
    balanced(object(b.teller(), "POST", CLOSING + "/preview", request), "expectedCash");
    balanced(
        object(
            b.teller(),
            "POST",
            CLOSING,
            with(
                request,
                "idempotencyKey",
                UUID.randomUUID().toString(),
                "authorization",
                Map.of("username", b.authorizer(), "credential", SECRET))),
        "settledCash");

    var before = rowCounts();
    refused("cashier.assignment", call(b.teller(), "POST", FX + "/sales", pending));
    refused("cashier.assignment", call(b.teller(), "POST", FX + "/sales/preview", sale(b)));
    // What already happened stays available after the drawer closes.
    var replay = call(b.teller(), "POST", FX + "/sales", sale);
    assertEquals(original.asString(), replay.asString());
    assertEquals(Set.of(), changed(before, rowCounts()));
  }

  private static void balanced(JsonObject closing, String cash) {
    var balances = closing.getAsJsonArray("balancesByCurrency");
    assertEquals(2, balances.size());
    for (var element : balances) {
      var balance = element.getAsJsonObject();
      amount("0", balance.get("shortage"));
      amount("0", balance.get("overage"));
      amount(
          balance.get("currencyCode").getAsString().equals("USD") ? "1995" : "16757",
          balance.get(cash));
    }
  }

  @Test
  void previewsAndQuotesPriceTheTradeWithoutMovingAnything() {
    var b = branch();
    var before = rowCounts();
    var quote = object(b.teller(), "POST", FX + "/sales/quote", Map.of("usdAmount", 350));
    amount("6510", quote.get("quoteAmount"));
    amount(
        "8633",
        object(b.teller(), "POST", FX + "/purchases/quote", Map.of("usdAmount", 485))
            .get("quoteAmount"));
    assertEquals(Set.of(), changed(before, rowCounts()));

    var preview = object(b.teller(), "POST", FX + "/purchases/preview", purchase(b));
    assertEquals("READY", preview.get("status").getAsString());
    assertTrue(preview.get("executable").getAsBoolean());
    assertTrue(preview.has("expiresAt"));
    assertEquals(Set.of("m_fx_trade_preview"), changed(before, rowCounts()));
    assertEquals(
        "0",
        read(
            "SELECT COUNT(*) FROM m_fx_trade_preview p WHERE to_jsonb(p)::text LIKE '%"
                + preview.get("previewToken").getAsString()
                + "%' OR to_jsonb(p)::text LIKE '%"
                + b.document()
                + "%'"));
    var movement = preview.getAsJsonArray("generalTransaction");
    assertEquals(2, movement.size());
    for (var m : movement)
      for (String field : List.of("checkInflow", "checkOutflow", "voucherInflow", "voucherOutflow"))
        amount("0", m.getAsJsonObject().get(field));
  }

  @Test
  void invalidTradesAreRefusedBeforeAnythingIsWritten() {
    var b = branch();
    var other = branch();
    long expired =
        identifier(
            b.client(), secondDocumentType, "SYNTH-EXPIRED-" + b.client(), today.minusDays(1));
    long pendingClient =
        create(
            "/v1/clients",
            dated(
                "officeId",
                b.office(),
                "legalFormId",
                1,
                "firstname",
                "Synthetic",
                "lastname",
                "Pending",
                "active",
                false,
                "submittedOnDate",
                today.toString()));
    var sale = sale(b);
    var purchase = purchase(b);
    var before = rowCounts();

    var short13 =
        call(
            b.teller(),
            "POST",
            FX + "/purchases/preview",
            with(purchase, "quoteDenominations", lines("MXN", "500x17 100x1 20x1")));
    refused("denominations.mismatch", short13);
    assertTrue(
        short13.asString().contains("add up to 8620.00 but 8633.00 is required: 13.00 is missing."),
        short13::asString);

    for (var c :
        List.<List<Object>>of(
            List.of("denominations.mismatch", "/purchases", with(purchase, "usdAmount", 484)),
            List.of("denominations.mismatch", "/sales", with(purchase, "rateId", b.rate())),
            List.of("denominations.mismatch", "/purchases", identified(b, sale(b))),
            List.of("rate.stale", "/sales", with(sale, "rateId", other.rate())),
            List.of("currency.pair", "/sales", with(sale, "quoteCurrency", "EUR")),
            List.of("amount.limit", "/sales", with(sale, "usdAmount", 1000.01)),
            List.of("amount.precision", "/sales", with(sale, "usdAmount", 350.001)),
            List.of("decimal.invalid", "/sales", with(sale, "usdAmount", 0)),
            List.of("decimal.invalid", "/sales", with(sale, "usdAmount", -350)),
            List.of("request.malformed", "/sales", with(sale, "quoteAmount", 6510)),
            List.of("request.malformed", "/sales", with(sale, "cashierId", other.cashier())),
            List.of("customer.not.found", "/sales", with(sale, "clientId", other.client())),
            List.of("customer.inactive", "/sales", with(sale, "clientId", pendingClient)),
            List.of(
                "identification.required",
                "/purchases",
                with(purchase, "identificationTypeId", null, "identificationReference", null)),
            List.of("reference.required", "/purchases", with(purchase, "reference", null)),
            List.of(
                "identification.invalid",
                "/purchases",
                with(purchase, "identificationReference", "SYNTH-UNKNOWN")),
            List.of(
                "identification.invalid",
                "/purchases",
                with(
                    purchase,
                    "identificationTypeId",
                    null,
                    "identificationReference",
                    null,
                    "identifierId",
                    expired)),
            List.of(
                "identification.invalid",
                "/purchases",
                with(
                    purchase,
                    "identificationTypeId",
                    null,
                    "identificationReference",
                    null,
                    "identifierId",
                    other.identifier())),
            List.of(
                "inventory.insufficient", "/sales", trade(b, "1000.00", "100x11", "500x37 100x1")),
            List.of(
                "inventory.insufficient",
                "/purchases",
                identified(b, trade(b, "1000.00", "100x10", "500x31 200x10"))),
            List.of(
                "denomination.unsupported",
                "/sales",
                with(sale, "usdDenominations", lines("MXN", SALE_MXN))),
            List.of(
                "denomination.invalid",
                "/sales",
                with(sale, "usdDenominations", lines("USD", "100x1 100x2 50x1"))),
            List.of(
                "quantity.invalid",
                "/sales",
                with(sale, "usdDenominations", lines("USD", "100x-3"))))) {
      refused((String) c.get(0), call(b.teller(), "POST", FX + c.get(1) + "/preview", c.get(2)));
      // An execution without a review is refused as well, whatever else is wrong with it.
      assertEquals(
          403,
          call(
                  b.teller(),
                  "POST",
                  FX + c.get(1),
                  with(
                      GSON.fromJson(GSON.toJson(c.get(2)), Map.class),
                      "previewToken",
                      "0".repeat(64),
                      "idempotencyKey",
                      UUID.randomUUID().toString()))
              .statusCode());
    }
    assertEquals(Set.of(), changed(before, rowCounts()));
  }

  @Test
  void aPreviewConfirmsOnlyTheTradeThatWasReviewedOnceAndInTime() {
    var b = branch();
    var reviewed = reviewed(b, "/sales", sale(b));
    var before = rowCounts();
    refused(
        "preview.unknown",
        call(b.teller(), "POST", FX + "/sales", with(reviewed, "previewToken", "0".repeat(64))));
    for (var modified :
        List.of(
            with(reviewed, "usdAmount", 349),
            with(reviewed, "clientId", b.client() + 1),
            with(reviewed, "reference", "Added later"),
            with(reviewed, "quoteDenominations", lines("MXN", "500x13 10x1"))))
      refused("preview.mismatch", call(b.teller(), "POST", FX + "/sales", modified));
    refused(
        "preview.mismatch",
        call(b.teller(), "POST", FX + "/purchases", identified(b, new LinkedHashMap<>(reviewed))));
    assertEquals(Set.of(), changed(before, rowCounts()));

    // Ages the review. Nothing else may be written through SQL.
    read(
        "UPDATE m_fx_trade_preview SET created_at=created_at-interval '1 hour',"
            + "expires_at=expires_at-interval '1 hour' WHERE cashier_id="
            + b.cashier());
    refused("preview.expired", call(b.teller(), "POST", FX + "/sales", reviewed));
    assertEquals(Set.of(), changed(before, rowCounts()));

    var second = reviewed(b, "/sales", sale(b));
    object(b.teller(), "POST", FX + "/sales", second);
    refused(
        "preview.used",
        call(
            b.teller(),
            "POST",
            FX + "/sales",
            with(second, "idempotencyKey", UUID.randomUUID().toString())));
    assertEquals(1, trades(b));
  }

  @Test
  void anInjectedFailureAtAnyStepLeavesNoTraceAndTheSameRequestCanBeRetried() {
    var b = branch();
    var request = reviewed(b, "/sales", sale(b));
    var before = rowCounts();
    BigDecimal usd = nativeBalance(b.cashier(), "USD"), mxn = nativeBalance(b.cashier(), "MXN");
    read(
        "CREATE FUNCTION fx_injected() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'injected';"
            + " END; $$ LANGUAGE plpgsql;"
            + "CREATE FUNCTION fx_dropped() RETURNS trigger AS $$ BEGIN RETURN NULL; END; $$"
            + " LANGUAGE plpgsql");
    var steps = new LinkedHashMap<String, String>();
    steps.put(
        "first cash movement",
        "INSERT ON m_cashier_transactions FOR EACH ROW WHEN (NEW.txn_type=103) EXECUTE FUNCTION"
            + " fx_injected()");
    steps.put(
        "first journal",
        "INSERT ON acc_gl_journal_entry FOR EACH ROW WHEN (NEW.currency_code='MXN') EXECUTE"
            + " FUNCTION fx_injected()");
    steps.put(
        "denominations of the first currency",
        "INSERT ON m_fx_transaction_denomination FOR EACH ROW WHEN (NEW.denomination_value=10)"
            + " EXECUTE FUNCTION fx_injected()");
    steps.put(
        "second cash movement, after the first currency is complete",
        "INSERT ON m_cashier_transactions FOR EACH ROW WHEN (NEW.txn_type=104) EXECUTE FUNCTION"
            + " fx_injected()");
    steps.put(
        "second journal",
        "INSERT ON acc_gl_journal_entry FOR EACH ROW WHEN (NEW.currency_code='USD') EXECUTE"
            + " FUNCTION fx_injected()");
    steps.put(
        "second currency's record",
        "INSERT ON m_fx_transaction_leg FOR EACH ROW WHEN (NEW.direction='OUTFLOW') EXECUTE"
            + " FUNCTION fx_injected()");
    steps.put("receipt", "UPDATE ON m_fx_transaction FOR EACH ROW EXECUTE FUNCTION fx_injected()");
    steps.put(
        "one side of a journal lost without an error",
        "INSERT ON acc_gl_journal_entry FOR EACH ROW WHEN (NEW.type_enum=1) EXECUTE FUNCTION"
            + " fx_dropped()");
    for (var step : steps.entrySet()) {
      String table = step.getValue().split(" ")[2];
      read("CREATE TRIGGER aaa_fx_injected BEFORE " + step.getValue());
      try {
        var r = call(b.teller(), "POST", FX + "/sales", request);
        assertTrue(r.statusCode() >= 400, () -> step.getKey() + ": " + r.asString());
        assertFalse(r.asString().contains("\"status\":\"COMPLETED\""), step.getKey());
      } finally {
        read("DROP TRIGGER aaa_fx_injected ON " + table);
      }
      assertEquals(Set.of(), changed(before, rowCounts()), step.getKey());
      assertEquals(opening("USD"), drawer(b, "USD"), step.getKey());
      assertEquals(opening("MXN"), drawer(b, "MXN"), step.getKey());
      amount(usd.toPlainString(), nativeBalance(b.cashier(), "USD"));
      amount(mxn.toPlainString(), nativeBalance(b.cashier(), "MXN"));
      assertEquals(
          404,
          call(
                  b.teller(),
                  "GET",
                  FX + "/transactions?idempotencyKey=" + request.get("idempotencyKey"),
                  null)
              .statusCode());
    }
    read("DROP FUNCTION fx_injected(); DROP FUNCTION fx_dropped()");
    var trade = object(b.teller(), "POST", FX + "/sales", request);
    assertEquals("COMPLETED", trade.get("status").getAsString());
    assertEquals(opening("USD", "-" + SALE_USD), drawer(b, "USD"));
    assertEquals(
        Set.of(
            "acc_gl_journal_entry",
            "folios",
            "m_cashier_transactions",
            "m_fx_transaction",
            "m_fx_transaction_denomination",
            "m_fx_transaction_leg"),
        changed(before, rowCounts()));
  }

  @Test
  void concurrentConfirmationsOfOneReviewCompleteOneTrade() throws Exception {
    var b = branch();
    var request = reviewed(b, "/sales", sale(b));
    Callable<Response> confirm = () -> call(b.teller(), "POST", FX + "/sales", request);
    var bodies = new HashSet<String>();
    for (var r : together(List.of(confirm, confirm, confirm, confirm, confirm))) {
      assertEquals(200, r.statusCode(), r::asString);
      bodies.add(r.asString());
    }
    assertEquals(1, bodies.size());
    assertEquals(1, trades(b));
    assertEquals(opening("USD", "-" + SALE_USD), drawer(b, "USD"));

    var before = rowCounts();
    for (var other :
        List.of(
            with(request, "usdAmount", 349),
            with(request, "reference", "Other"),
            with(request, "quoteDenominations", lines("MXN", "500x13 10x1"))))
      refused("idempotency.conflict", call(b.teller(), "POST", FX + "/sales", other));
    refused(
        "idempotency.conflict",
        call(b.teller(), "POST", FX + "/purchases", identified(b, new LinkedHashMap<>(request))));
    assertEquals(Set.of(), changed(before, rowCounts()));
  }

  @Test
  void competingTradesCannotSpendTheSameDollars() throws Exception {
    var b = branch();
    // Each takes seven of the ten hundred-dollar notes: 700.00 x 18.6000 = 13,020.00.
    var first = reviewed(b, "/sales", trade(b, "700.00", "100x7", "500x26 20x1"));
    var second = reviewed(b, "/sales", trade(b, "700.00", "100x7", "500x26 20x1"));
    var results =
        together(
            List.<Callable<Response>>of(
                () -> call(b.teller(), "POST", FX + "/sales", first),
                () -> call(b.teller(), "POST", FX + "/sales", second)));
    assertEquals(1, results.stream().filter(r -> r.statusCode() == 200).count(), results::toString);
    for (var r : results) if (r.statusCode() != 200) refused("inventory.insufficient", r);
    assertEquals(1, trades(b));
    assertEquals(3L, drawer(b, "USD").get("100"));
    amount("1160", nativeBalance(b.cashier(), "USD"));
  }

  @Test
  void aResponseLostAfterTheCommitIsResolvedWithoutASecondTrade() throws Exception {
    var b = branch();
    var request = reviewed(b, "/purchases", purchase(b));
    String lookup = FX + "/transactions?idempotencyKey=" + request.get("idempotencyKey");
    assertEquals(404, call(b.teller(), "GET", lookup, null).statusCode());
    JsonObject found;
    try (var pool = Executors.newSingleThreadExecutor()) {
      // Another custody operation holds the shared lock while the client gives up waiting.
      var holder =
          pool.submit(
              () ->
                  read(
                      "SELECT id FROM m_cash_exchange_mutex WHERE id=1 FOR UPDATE; SELECT"
                          + " pg_sleep(6)"));
      Thread.sleep(1500);
      assertThrows(
          Exception.class, () -> call(b.teller(), "POST", FX + "/purchases", request, 1500));
      assertEquals(0, trades(b));
      // The lookup waits behind the trade in progress instead of reporting it as not found.
      found = object(b.teller(), "GET", lookup, null);
      holder.get();
    }
    assertEquals("COMPLETED", found.get("status").getAsString());
    var before = rowCounts();
    assertEquals(found, object(b.teller(), "POST", FX + "/purchases", request));
    assertEquals(1, trades(b));
    assertEquals(Set.of(), changed(before, rowCounts()));
  }

  @Test
  void onlyTheRateActivatedForTheSessionPricesATrade() {
    var unpriced = branch(false, "USD", "MXN");
    refused(
        "rate.not.published",
        call(unpriced.teller(), "POST", FX + "/sales/quote", Map.of("usdAmount", 1)));
    publish(unpriced.office(), 0, "-0.4500", "0.3500");
    refused(
        "rate.not.activated",
        call(unpriced.teller(), "POST", FX + "/sales/quote", Map.of("usdAmount", 1)));
    assertTrue(
        context(unpriced.teller())
            .getAsJsonObject("capabilities")
            .getAsJsonArray("blockers")
            .toString()
            .contains("FX_RATE_NOT_ACTIVATED"));

    var b = branch();
    var reviewed = reviewed(b, "/sales", sale(b));
    publish(b.office(), 1, "-0.4000", "0.4000");
    // A newer publication is announced, but this session keeps the rate it was activated with.
    assertEquals(
        "RESTART_REQUIRED",
        context(b.teller()).getAsJsonObject("rateActivation").get("status").getAsString());
    amount(
        "18.6",
        object(b.teller(), "POST", FX + "/sales", reviewed)
            .getAsJsonObject("rate")
            .get("appliedRate"));
    var old = reviewed(b, "/sales", trade(b, "50.00", "50x1", "500x1 200x2 20x1 10x1"));
    signIn(b.teller());
    refused("rate.stale", call(b.teller(), "POST", FX + "/sales", old));
    amount(
        "932.50",
        object(b.teller(), "POST", FX + "/sales/quote", Map.of("usdAmount", 50))
            .get("quoteAmount"));
  }

  @Test
  void permissionsDrawersAndBranchesSeparateOperators() {
    var b = branch();
    var other = branch();
    var request = reviewed(b, "/sales", sale(b));
    String reader = user("reader", b.office(), null, readerRole);
    String unassigned = user("unassigned", b.office(), null, tellerRole);
    for (String path : List.of("/sales", "/purchases")) {
      var body = path.equals("/sales") ? sale(b) : purchase(b);
      denied(call(reader, "POST", FX + path + "/quote", Map.of("usdAmount", 1)));
      denied(call(reader, "POST", FX + path + "/preview", body));
      denied(
          call(
              reader,
              "POST",
              FX + path,
              with(body, "previewToken", "0".repeat(64), "idempotencyKey", "denied")));
      refused("cashier.required", call(unassigned, "POST", FX + path + "/preview", body));
    }
    denied(call(b.teller(), "PUT", FX + "/execution-policy", policyBody(1, 1, 2)));
    assertEquals(401, call(null, "POST", FX + "/sales", request).statusCode());
    // A token belongs to the operator who reviewed it, and to that operator's drawer.
    assertEquals(403, call(other.teller(), "POST", FX + "/sales", request).statusCode());
    assertEquals(0, trades(b) + trades(other));

    var trade = object(b.teller(), "POST", FX + "/sales", request);
    String path = FX + "/transactions/" + trade.get("id").getAsLong();
    denied(call(reader, "GET", path + "/receipt", null));
    assertEquals(404, call(reader, "GET", path, null).statusCode());
    for (String suffix : List.of("", "/receipt"))
      assertEquals(404, call(other.teller(), "GET", path + suffix, null).statusCode());
    assertEquals(
        404,
        call(
                other.teller(),
                "GET",
                FX + "/transactions?idempotencyKey=" + request.get("idempotencyKey"),
                null)
            .statusCode());
    refused("idempotency.conflict", call(other.teller(), "POST", FX + "/sales", request));
    assertEquals(
        0,
        object(
                other.teller(),
                "GET",
                HISTORY + "?reference=" + trade.get("folio").getAsString(),
                null)
            .get("totalFilteredRecords")
            .getAsInt());
    assertEquals(trade, object("mifos", "GET", path + "/receipt", null));
    var foreign =
        given()
            .relaxedHTTPSValidation()
            .header("Fineract-Platform-TenantId", "another-tenant")
            .auth()
            .preemptive()
            .basic(b.teller(), SECRET)
            .get(root + path);
    assertTrue(foreign.statusCode() >= 400, foreign::asString);
    assertFalse(foreign.asString().contains(trade.get("folio").getAsString()));
  }

  @Test
  void missingPolicyOrAccountingStopsTradesWithAnActionableError() {
    refused("policy.required", withoutPolicy);
    var b = branch();
    var request = reviewed(b, "/sales", sale(b));
    long version = policyVersion();
    var before = rowCounts();
    ok("mifos", "DELETE", "/v1/financialactivityaccounts/" + tellerCashMapping, null);
    try {
      refused("accounting.cash.account", call(b.teller(), "POST", FX + "/sales", request));
      refused("accounting.cash.account", call(b.teller(), "POST", FX + "/sales/preview", sale(b)));
      assertTrue(
          context(b.teller())
              .getAsJsonObject("capabilities")
              .toString()
              .contains("FX_ACCOUNTING_NOT_CONFIGURED"));
    } finally {
      tellerCashMapping =
          create(
              "/v1/financialactivityaccounts",
              Map.of("financialActivityId", 102, "glAccountId", tellerCash));
    }
    assertEquals(0, trades(b));
    refused(
        "policy.version.conflict",
        call(
            "mifos",
            "PUT",
            FX + "/execution-policy",
            policyBody(version - 1, usdPosition, mxnPosition)));
    refused(
        "accounting.position.account",
        call(
            "mifos",
            "PUT",
            FX + "/execution-policy",
            policyBody(version, tellerCash, mxnPosition)));
    refused(
        "accounting.account.unusable",
        call(
            "mifos",
            "PUT",
            FX + "/execution-policy",
            policyBody(version, usdPosition, 999_999_999L)));
    var changes = changed(before, rowCounts());
    for (String table :
        List.of(
            "acc_gl_journal_entry",
            "m_cashier_transactions",
            "m_fx_execution_policy",
            "m_fx_transaction",
            "m_fx_trade_preview",
            "folios")) assertFalse(changes.contains(table), table);

    // A position account that is closed after its approval stops trades until it is replaced.
    long closing = account("Synthetic position to close", null, 1);
    policy(version, closing, mxnPosition);
    ok("mifos", "PUT", "/v1/glaccounts/" + closing, Map.of("disabled", true));
    try {
      refused("accounting.account.unusable", call(b.teller(), "POST", FX + "/sales", request));
    } finally {
      policy(version + 1, usdPosition, mxnPosition);
    }
    assertEquals(
        version + 2,
        object(b.teller(), "POST", FX + "/sales", request).get("policyVersion").getAsLong());
  }

  @Test
  void drawersWithoutARecordedCompositionOrOpeningCannotTrade() {
    var dollarsOnly = branch(true, "USD");
    refused(
        "drawer.currency.not.opened",
        call(dollarsOnly.teller(), "POST", FX + "/sales/preview", sale(dollarsOnly)));
    assertTrue(
        context(dollarsOnly.teller())
            .getAsJsonObject("capabilities")
            .toString()
            .contains("FX_DRAWER_NOT_OPENED"));

    var b = branch();
    var reviewed = reviewed(b, "/sales", sale(b));
    // Cash added in native Fineract carries no denominations, so the drawer's content is unknown.
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + b.window() + "/cashiers/" + b.cashier() + "/allocate",
        dated(
            "txnDate",
            today.toString(),
            "currencyCode",
            "USD",
            "txnAmount",
            100,
            "txnNote",
            "Synthetic native allocation"));
    var before = rowCounts();
    for (var r :
        List.of(
            call(b.teller(), "POST", FX + "/sales", reviewed),
            call(b.teller(), "POST", FX + "/sales/preview", sale(b)))) {
      assertEquals(403, r.statusCode(), r::asString);
      assertTrue(code(r).endsWith("inventory.unknown"), r::asString);
    }
    assertEquals(Set.of(), changed(before, rowCounts()));
  }

  @Test
  void databaseKeepsCompletedTradesUnchanged() {
    var b = branch();
    long id = execute(b, "/sales", sale(b)).get("id").getAsLong();
    for (String sql :
        List.of(
            "UPDATE m_fx_transaction SET quote_amount=1 WHERE id=" + id,
            "UPDATE m_fx_transaction SET receipt='{}' WHERE id=" + id,
            "DELETE FROM m_fx_transaction_denomination WHERE leg_id IN (SELECT id FROM"
                + " m_fx_transaction_leg WHERE transaction_id="
                + id
                + ")",
            "DELETE FROM m_fx_transaction_leg WHERE transaction_id=" + id,
            "DELETE FROM m_fx_transaction WHERE id=" + id,
            "UPDATE m_fx_execution_policy SET maximum_sale_amount=1")) {
      var e = assertThrows(IllegalStateException.class, () -> read(sql), sql);
      assertTrue(e.getMessage().contains("immutable"), e::getMessage);
    }
  }
}
