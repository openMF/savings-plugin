package org.apache.fineract.baseteller.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * WEB-1502: Cash Drawer Pickup readiness on real Fineract. Reproduces the reported state (active
 * tellers, empty source and destination selections) and the configuration that makes the pickup
 * usable. All drawers, users, denominations and cash are created through the product APIs; only the
 * currency enablement for this suite is a SQL fixture, as in the other shared-tenant suites.
 */
class CashDrawerPickupsApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final Gson GSON = new Gson();
  private static final String ROOT = "/v2/base-teller/cash-drawer-pickups";
  private static final String SECRET = "Pickup-test-1502!";
  private static String currency, note, coin, date, endDate;
  private static long tellerRole, headRole;
  private long office, ventanilla, boveda, cajero, tellerStaff, headStaff;
  private String tellerUser, headUser;

  private static Response call(String user, String method, String path, Object body) {
    var spec =
        given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), user, user.equals("mifos") ? "password" : SECRET));
    if (body != null) spec.body(body instanceof String ? body : GSON.toJson(body));
    return spec.request(method, SavingsTestUtils.CONTEXT_PATH + "/api" + path);
  }

  private static Response ok(String user, String method, String path, Object body) {
    Response r = call(user, method, path, body);
    assertEquals(200, r.statusCode(), () -> method + " " + path + ": " + r.asString());
    return r;
  }

  private static long post(String path, Object body) {
    return ok("mifos", "POST", path, body).jsonPath().getLong("resourceId");
  }

  private static long role(String name, List<String> codes) {
    long id = post("/v1/roles", Map.of("name", name, "description", "WEB-1502 acceptance"));
    var permissions = new HashMap<String, Boolean>();
    codes.forEach(code -> permissions.put(code, true));
    ok("mifos", "PUT", "/v1/roles/" + id + "/permissions", Map.of("permissions", permissions));
    return id;
  }

  @BeforeAll
  static void configuration() {
    currency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE decimal_places=2 AND code NOT IN (SELECT code FROM"
                + " m_organisation_currency) AND code NOT IN (SELECT currency_code FROM"
                + " m_service_payment_denomination) ORDER BY code DESC LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_organisation_currency
          (code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code)
        SELECT code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code
        FROM m_currency WHERE code=%s;
        """,
        currency);
    // WEB-1511 prerequisite: approved denominations registered through the catalog API.
    note = currency + "-WEB1502-B100";
    coin = currency + "-WEB1502-C1";
    for (var d : List.of(List.of(note, "100", "BANKNOTE"), List.of(coin, "1", "COIN")))
      ok(
          "mifos",
          "POST",
          "/v2/base-teller/denominations",
          Map.of(
              "identifier",
              d.get(0),
              "currencyCode",
              currency,
              "value",
              new BigDecimal(d.get(1)),
              "denominationType",
              d.get(2)));
    // Existing vault/teller accounting mappings are kept; only missing ones are configured.
    for (int activity : List.of(101, 102, 300)) {
      if (!"0"
          .equals(
              querySingleValueInDefaultTenant(
                  "SELECT COUNT(*) FROM acc_gl_financial_activity_account WHERE"
                      + " financial_activity_type="
                      + activity))) continue;
      long gl =
          post(
              "/v1/glaccounts",
              Map.of(
                  "name",
                  "WEB-1502 activity " + activity,
                  "glCode",
                  "WEB1502-" + activity,
                  "type",
                  activity == 300 ? 3 : 1,
                  "usage",
                  1,
                  "manualEntriesAllowed",
                  true));
      post(
          "/v1/financialactivityaccounts",
          Map.of("financialActivityId", activity, "glAccountId", gl));
    }
    tellerRole =
        role(
            "WEB-1502 Operational Teller",
            List.of(
                "READ_BASE_TELLER_CASH_DRAWER_PICKUP",
                "CREATE_BASE_TELLER_CASH_DRAWER_PICKUP",
                "REPRINT_BASE_TELLER_CASH_DRAWER_PICKUP",
                "ALLOCATECASHTOCASHIER_TELLER",
                "SETTLECASHFROMCASHIER_TELLER",
                "READ_BASE_TELLER_END_OF_DAY_CLOSING",
                "CREATE_BASE_TELLER_END_OF_DAY_CLOSING"));
    headRole =
        role(
            "WEB-1502 Head Teller",
            List.of(
                "READ_BASE_TELLER_CASH_DRAWER_PICKUP",
                "AUTHORIZE_BASE_TELLER_CASH_DRAWER_PICKUP",
                "READ_BASE_TELLER_END_OF_DAY_CLOSING",
                "CREATE_BASE_TELLER_END_OF_DAY_CLOSING"));
    date = ok("mifos", "GET", ROOT + "/context", null).jsonPath().getString("businessDate");
    endDate = LocalDate.parse(date).plusDays(30).toString();
  }

  @AfterAll
  static void cleanup() {
    // Only removes the suite's currency from the enabled list; its records stay for auditing.
    executeSqlInDefaultTenant("DELETE FROM m_organisation_currency WHERE code=%s;", currency);
  }

  /** The reported branch: three active tellers and two users, but no cashier assignments yet. */
  @BeforeEach
  void branchWithActiveTellers() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    office =
        post(
            "/v1/offices",
            Map.of(
                "parentId",
                1,
                "name",
                "WEB1502 Insurgentes " + suffix,
                "openingDate",
                date,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"));
    ventanilla = teller("VENTANILLA " + suffix, date);
    boveda = teller("Boveda Principal " + suffix, date);
    cajero = teller("CAJERO PRINCIPAL " + suffix, date);
    tellerStaff = staff("Teller" + suffix);
    headStaff = staff("Head" + suffix);
    tellerUser = "web1502t" + suffix;
    headUser = "web1502h" + suffix;
    user(tellerUser, tellerStaff, tellerRole);
    user(headUser, headStaff, headRole);
  }

  private long teller(String name, String start) {
    return post(
        "/v1/tellers",
        Map.of(
            "officeId",
            office,
            "name",
            name,
            "startDate",
            start,
            "endDate",
            endDate,
            "status",
            300,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"));
  }

  private long staff(String name) {
    return post(
        "/v1/staff",
        Map.of(
            "officeId",
            office,
            "firstname",
            "WEB1502",
            "lastname",
            name,
            "isLoanOfficer",
            false,
            "isActive",
            true));
  }

  private void user(String name, long staff, long role) {
    post(
        "/v1/users",
        Map.ofEntries(
            Map.entry("username", name),
            Map.entry("firstname", "WEB1502"),
            Map.entry("lastname", "User"),
            Map.entry("email", name + "@example.invalid"),
            Map.entry("officeId", office),
            Map.entry("staffId", staff),
            Map.entry("roles", List.of(role)),
            Map.entry("sendPasswordToEmail", false),
            Map.entry("password", SECRET),
            Map.entry("repeatPassword", SECRET),
            Map.entry("passwordNeverExpires", true)));
  }

  private long assign(long teller, long staff, String start, String end) {
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + teller + "/cashiers",
        Map.of(
            "staffId",
            staff,
            "startDate",
            start,
            "endDate",
            end,
            "isFullDay",
            true,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"));
    return ok("mifos", "GET", "/v1/tellers/" + teller + "/cashiers", null)
        .jsonPath()
        .getLong("cashiers.find { it.staffId == " + staff + " }.id");
  }

  private void allocate(String type, int quantity, Long from, Long to) {
    var body = new HashMap<String, Object>();
    body.put("idempotencyKey", UUID.randomUUID().toString());
    body.put("operationType", type);
    body.put("officeId", office);
    body.put("businessDate", date);
    body.put("currencyCode", currency);
    body.put("amount", quantity * 101);
    body.put(
        "denominations",
        List.of(
            Map.of("denominationId", note, "value", 100, "quantity", quantity),
            Map.of("denominationId", coin, "value", 1, "quantity", quantity)));
    body.put("sourceCashierId", from);
    body.put("destinationCashierId", to);
    ok("mifos", "POST", "/v2/base-teller/cash-allocations", body);
  }

  private static JsonPath context(String user) {
    return ok(user, "GET", ROOT + "/context", null).jsonPath();
  }

  private static List<Long> ids(JsonPath context, String list) {
    return context.getList(list + ".cashierId", Long.class);
  }

  private static Map<String, Long> inventory(JsonPath context, long cashier) {
    var result = new HashMap<String, Long>();
    for (Map<?, ?> row : context.getList("sourceInventory", Map.class))
      if (((Number) row.get("cashierId")).longValue() == cashier
          && currency.equals(row.get("currencyCode")))
        for (Object line : (List<?>) row.get("denominations"))
          result.put(
              (String) ((Map<?, ?>) line).get("denominationId"),
              ((Number) ((Map<?, ?>) line).get("availableQuantity")).longValue());
    return result;
  }

  private static BigDecimal nativeBalance(long cashier) {
    return new BigDecimal(
        querySingleValueInDefaultTenant(
            "SELECT COALESCE(SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount ELSE -txn_amount"
                + " END),0) FROM m_cashier_transactions WHERE cashier_id="
                + cashier
                + " AND currency_code="
                + sqlLiteral(currency)));
  }

  private String financialState() {
    return querySingleValueInDefaultTenant(
            "SELECT COALESCE(string_agg(CONCAT(ct.id,':',ct.cashier_id,':',ct.txn_type,':',"
                + "ct.txn_amount),',' ORDER BY ct.id),'') FROM m_cashier_transactions ct JOIN"
                + " m_cashiers c ON c.id=ct.cashier_id JOIN m_tellers t ON t.id=c.teller_id WHERE"
                + " t.office_id="
                + office)
        + "|"
        + querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_cash_drawer_pickup WHERE office_id=" + office)
        + "|"
        + querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM acc_gl_journal_entry WHERE office_id=" + office);
  }

  private Map<String, Object> pickup(long source, long destination, long notes, long coins) {
    return new HashMap<>(
        Map.of(
            "cashierId",
            source,
            "destinationCashierId",
            destination,
            "idempotencyKey",
            UUID.randomUUID().toString(),
            "currencies",
            List.of(
                Map.of(
                    "currencyCode",
                    currency,
                    "cashDenominations",
                    List.of(
                        Map.of("denominationId", note, "quantity", notes),
                        Map.of("denominationId", coin, "quantity", coins)),
                    "checks",
                    List.of()))));
  }

  private static Map<String, Object> authorized(
      Map<String, Object> request, String user, String credential) {
    var body = new HashMap<>(request);
    body.put("authorizationUsername", user);
    body.put("authorizationCredential", credential);
    return body;
  }

  private void assertRejected(String user, Map<String, Object> body, String code) {
    Response r = call(user, "POST", ROOT, body);
    assertNotEquals(200, r.statusCode(), r::asString);
    assertTrue(r.asString().contains(code), r::asString);
    assertFalse(r.asString().contains(SECRET), "Credentials never appear in errors.");
  }

  /** Closing preview expected cash for the counted drawer must equal native Fineract balance. */
  private void assertClosingMatchesNative(String user, long cashier, Map<String, Long> counted) {
    // Closing declares every enabled tenant currency; this drawer only holds the suite currency.
    var declarations =
        context(user).getList("currencies.currencyCode", String.class).stream()
            .map(
                code ->
                    Map.of(
                        "currencyCode",
                        code,
                        "denominations",
                        code.equals(currency)
                            ? counted.entrySet().stream()
                                .map(
                                    e ->
                                        Map.of(
                                            "denominationId", e.getKey(), "quantity", e.getValue()))
                                .toList()
                            : List.of(),
                        "vouchers",
                        0,
                        "checks",
                        List.of()))
            .toList();
    var closing =
        ok(
                user,
                "POST",
                "/v2/base-teller/end-of-day-closing/preview",
                Map.of("cashierId", cashier, "businessDate", date, "currencies", declarations))
            .jsonPath();
    var balance =
        closing.getList("balancesByCurrency", Map.class).stream()
            .filter(b -> currency.equals(b.get("currencyCode")))
            .findFirst()
            .orElseThrow();
    assertEquals(0, new BigDecimal(balance.get("shortage").toString()).signum());
    assertEquals(0, new BigDecimal(balance.get("overage").toString()).signum());
    assertEquals(
        0,
        new BigDecimal(balance.get("expectedCash").toString()).compareTo(nativeBalance(cashier)));
  }

  @Test
  void activeTellersWithoutLinkedStaffAssignmentsOfferNoDrawers() {
    String before = financialState();
    var tellers =
        ok("mifos", "GET", "/v1/tellers?officeId=" + office, null)
            .jsonPath()
            .getList("", Map.class)
            .stream()
            .filter(t -> ((Number) t.get("officeId")).longValue() == office)
            .toList();
    assertEquals(3, tellers.size(), "Fineract ignores officeId here; filter the tenant list.");
    assertTrue(tellers.stream().allMatch(t -> "ACTIVE".equals(t.get("status"))), tellers::toString);

    // The administrator in the report has no staff record, so no drawer is "theirs".
    assertEquals(
        "",
        querySingleValueInDefaultTenant(
            "SELECT COALESCE(staff_id::text,'') FROM m_appuser WHERE username='mifos'"));
    var admin = context("mifos");
    assertEquals(List.of(), ids(admin, "sourceCashiers"));
    assertEquals(List.of(), ids(admin, "destinations"));
    assertEquals(
        2,
        admin
            .getList("currencies.find { it.currencyCode == '" + currency + "' }.denominations")
            .size(),
        "Currency sections are listed even when no drawer is eligible.");

    // A staff-linked teller sees nothing until a cashier assignment covers the business date.
    var teller = context(tellerUser);
    assertEquals(List.of(), ids(teller, "sourceCashiers"));
    assertEquals(List.of(), ids(teller, "destinations"));
    assertEquals(List.of(), teller.getList("sourceInventory"));
    assertEquals(before, financialState(), "Reading readiness never posts.");
  }

  @Test
  void assignmentsStartingAfterTheBusinessDateAreNotOffered() {
    String tomorrow = LocalDate.parse(date).plusDays(1).toString();
    assign(ventanilla, tellerStaff, tomorrow, endDate);
    assertEquals(List.of(), ids(context(tellerUser), "sourceCashiers"));
    // A teller whose start date is after the business date is not yet open either.
    long later = teller("VENTANILLA 2 " + UUID.randomUUID().toString().substring(0, 4), tomorrow);
    long otherStaff = staff("Later" + UUID.randomUUID().toString().substring(0, 4));
    String laterUser = "web1502l" + UUID.randomUUID().toString().substring(0, 8);
    user(laterUser, otherStaff, tellerRole);
    assign(later, otherStaff, tomorrow, endDate);
    assertEquals(List.of(), ids(context(laterUser), "sourceCashiers"));
  }

  @Test
  void configuredFundedDrawersEnableAnAuthorizedPartialPickup() {
    long source = assign(ventanilla, tellerStaff, date, endDate);
    var assigned = context(tellerUser);
    assertEquals(List.of(source), ids(assigned, "sourceCashiers"));
    assertEquals(List.of(), ids(assigned, "destinations"), "No head cashier is assigned yet.");

    long head = assign(cajero, headStaff, date, endDate);
    assertEquals(
        List.of(), ids(context(tellerUser), "destinations"), "Active head teller is not funded.");

    allocate("SAFE_VAULT_OPENING", 10, null, null);
    allocate("HEAD_CASHIER_ALLOCATION", 10, null, head);
    allocate("OPERATIONAL_TELLER_ALLOCATION", 5, head, source);

    var ready = context(tellerUser);
    assertEquals(List.of(source), ids(ready, "sourceCashiers"));
    assertEquals(List.of(head), ids(ready, "destinations"));
    assertEquals(office, ready.getLong("destinations[0].officeId"));
    assertEquals(Map.of(note, 5L, coin, 5L), inventory(ready, source));
    assertEquals(
        List.of(),
        ok(tellerUser, "GET", ROOT + "/checks?cashierId=" + source, null).jsonPath().getList(""));

    String before = financialState();
    BigDecimal sourceBefore = nativeBalance(source), headBefore = nativeBalance(head);
    var request = pickup(source, head, 2, 3);
    var preview = ok(tellerUser, "POST", ROOT + "/preview", request).jsonPath();
    assertEquals("PREVIEW", preview.getString("status"));
    assertEquals(
        0,
        new BigDecimal("203")
            .compareTo(new BigDecimal(preview.getString("currencies[0].totalToCollect"))));
    assertEquals(before, financialState(), "Preview never posts.");

    assertRejected(tellerUser, request, "authorization.invalid");
    assertRejected(tellerUser, authorized(request, tellerUser, SECRET), "authorization.invalid");
    assertRejected(
        tellerUser, authorized(request, headUser, SECRET + "x"), "authorization.invalid");
    assertRejected(
        tellerUser,
        authorized(pickup(source, head, 6, 0), headUser, SECRET),
        "inventory.insufficient");
    assertEquals(before, financialState(), "Rejected pickups leave custody unchanged.");

    var body = authorized(request, headUser, SECRET);
    Response created = ok(tellerUser, "POST", ROOT, body);
    var receipt = created.jsonPath();
    assertEquals("COMPLETED", receipt.getString("status"));
    assertEquals(headUser, receipt.getString("authorizedByUsername"));
    assertFalse(created.asString().contains(SECRET));
    assertEquals(
        created.asString(), ok(tellerUser, "POST", ROOT, body).asString(), "Idempotent replay.");
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_cash_drawer_pickup WHERE office_id=" + office));
    assertEquals(0, sourceBefore.subtract(new BigDecimal("203")).compareTo(nativeBalance(source)));
    assertEquals(0, headBefore.add(new BigDecimal("203")).compareTo(nativeBalance(head)));

    long id = receipt.getLong("id");
    assertEquals(created.asString(), ok(tellerUser, "GET", ROOT + "/" + id, null).asString());
    assertEquals(
        created.asString(), ok(tellerUser, "GET", ROOT + "/" + id + "/receipt", null).asString());

    var after = context(tellerUser);
    assertEquals(Map.of(note, 3L, coin, 2L), inventory(after, source));
    assertEquals(Map.of(note, 7L, coin, 8L), inventory(context(headUser), head));
    assertClosingMatchesNative(tellerUser, source, Map.of(note, 3L, coin, 2L));
    assertClosingMatchesNative(headUser, head, Map.of(note, 7L, coin, 8L));
  }
}
