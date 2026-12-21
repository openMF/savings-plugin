/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import io.restassured.path.json.JsonPath;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/**
 * WEB-1566 against real Fineract commands, accounting and PostgreSQL. Financial state is created
 * only through HTTP APIs; SQL reads evidence and seeds the denomination catalog, which has no API.
 */
class MultiDepositSessionsApiHttpIntegrationTest extends MultiDepositNativeTestSupport {
  private static final Gson GSON = new Gson();
  private static final JsonPathConfig DECIMALS =
      JsonPathConfig.jsonPathConfig().numberReturnType(JsonPathConfig.NumberReturnType.BIG_DECIMAL);
  private static final String ROOT = "/v2/base-teller/multi-deposit-sessions";
  private static final String CLOSINGS = "/v2/base-teller/closings";
  private static final String END_OF_DAY = "/v2/base-teller/end-of-day-closing";
  private static final String SECRET = "MultiDeposit-test-29!";
  private static final String MXN = "MXN";
  private static final String LEGACY_OVERLAPPING_DRAWERS = "legacy-overlapping-drawers";
  private static final Map<String, Integer> CATALOG = new LinkedHashMap<>();

  static {
    CATALOG.put("MXN-500", 500);
    CATALOG.put("MXN-200", 200);
    CATALOG.put("MXN-100", 100);
    CATALOG.put("MXN-50", 50);
    CATALOG.put("MXN-10", 10);
  }

  private static String date, endDate;
  private static long tellerRole, clearingRole, readerRole, product, cashType, checkType;
  private static long cashGl, controlGl;
  private String suffix, tellerA, tellerB, reader;
  private long office, teller, cashierA, cashierB, client, otherClient, corporate;
  private long headStaff, head;
  private long account, secondAccount, othersAccount, pendingAccount;

  // ------------------------------------------------------------------ HTTP helpers

  private static Response call(
      final String user, final String method, final String path, final Object body) {
    final var spec =
        given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), user, "mifos".equals(user) ? "password" : SECRET));
    if (body != null) {
      spec.body(body instanceof String ? body : GSON.toJson(body));
    }
    return spec.request(method, SavingsTestUtils.CONTEXT_PATH + "/api" + path);
  }

  private static JsonPath ok(
      final String user, final String method, final String path, final Object body) {
    final Response r = call(user, method, path, body);
    assertEquals(200, r.statusCode(), () -> method + " " + path + ": " + r.asString());
    return r.jsonPath(DECIMALS);
  }

  private static void refused(
      final String code,
      final String user,
      final String method,
      final String path,
      final Object body) {
    final Response r = call(user, method, path, body);
    assertTrue(r.statusCode() >= 400 && r.statusCode() < 500, () -> path + ": " + r.asString());
    if (code != null) {
      assertTrue(r.asString().contains(code), () -> code + " expected, got " + r.asString());
    }
  }

  private static long post(final String path, final Object body) {
    return ok("mifos", "POST", path, body).getLong("resourceId");
  }

  private static BigDecimal dec(final JsonPath json, final String path) {
    return new BigDecimal(json.getString(path));
  }

  private static void assertAmount(final String expected, final BigDecimal actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> expected + " <> " + actual);
  }

  // ------------------------------------------------------------------ fixtures

  @BeforeAll
  static void configuration() {
    tellerRole = role("WEB1566 teller", sessionPermissions(true));
    clearingRole = role("WEB1566 clearing", List.of("AUTHORIZE_BASE_TELLER_CHECK_CLEARING"));
    readerRole = role("WEB1566 reader", sessionPermissions(false));
    ok("mifos", "PUT", "/v1/currencies", Map.of("currencies", List.of(MXN)));
    date =
        ok("mifos", "GET", "/v2/base-teller/cash-allocations/context?officeId=1", null)
            .getString("businessDate");
    endDate = LocalDate.parse(date).plusDays(30).toString();
    cashType =
        post(
            "/v1/paymenttypes",
            Map.of("name", "WEB1566 cash", "isCashPayment", true, "position", 1));
    checkType =
        post(
            "/v1/paymenttypes",
            Map.of("name", "WEB1566 check", "isCashPayment", false, "position", 2));
    // The denomination catalog has no management API: configuration only, never balances.
    final List<String> rows = new ArrayList<>();
    CATALOG.forEach(
        (id, value) ->
            rows.add(
                "('"
                    + id
                    + "','MXN',"
                    + value
                    + ",'"
                    + (value < 20 ? "COIN" : "BANKNOTE")
                    + "',true)"));
    executeSqlInDefaultTenant(
        "INSERT INTO m_service_payment_denomination(identifier,currency_code,value,"
            + "denomination_type,active) VALUES "
            + String.join(",", rows));
    for (int activity : List.of(101, 102, 300)) {
      post(
          "/v1/financialactivityaccounts",
          Map.of(
              "financialActivityId",
              activity,
              "glAccountId",
              gl("WEB1566 activity " + activity, activity == 300 ? 3 : 1)));
    }
    cashGl = gl("WEB1566 cash", 1);
    controlGl = gl("WEB1566 savings control", 2);
    final long interest = gl("WEB1566 interest", 5);
    final long income = gl("WEB1566 income", 4);
    final long suspense = gl("WEB1566 suspense", 2);
    final var body = new LinkedHashMap<String, Object>();
    body.put("name", "WEB1566 savings");
    body.put("shortName", "W156");
    body.put("description", "Multi-deposit native acceptance");
    body.put("currencyCode", MXN);
    body.put("digitsAfterDecimal", 2);
    body.put("nominalAnnualInterestRate", 0);
    body.put("interestCompoundingPeriodType", 1);
    body.put("interestPostingPeriodType", 4);
    body.put("interestCalculationType", 1);
    body.put("interestCalculationDaysInYearType", 365);
    body.put("accountingRule", 2);
    body.put("savingsReferenceAccountId", cashGl);
    body.put("savingsControlAccountId", controlGl);
    body.put("interestOnSavingsAccountId", interest);
    body.put("incomeFromFeeAccountId", income);
    body.put("incomeFromPenaltyAccountId", income);
    body.put("transfersInSuspenseAccountId", suspense);
    body.put("overdraftPortfolioControlId", cashGl);
    body.put("incomeFromInterestId", income);
    body.put("writeOffAccountId", interest);
    body.put("locale", "en");
    product = post("/v1/savingsproducts", body);
  }

  private static List<String> sessionPermissions(final boolean teller) {
    final List<String> permissions =
        new ArrayList<>(
            List.of("READ_BASE_TELLER_DEPOSIT_SESSION", "READ_CLIENT", "READ_SAVINGSACCOUNT"));
    if (teller) {
      permissions.addAll(
          List.of(
              "CREATE_BASE_TELLER_DEPOSIT_SESSION",
              "ADDCASH_BASE_TELLER_DEPOSIT_SESSION",
              "DELIVERCHANGE_BASE_TELLER_DEPOSIT_SESSION",
              "COMPLETE_BASE_TELLER_DEPOSIT_SESSION",
              "CANCEL_BASE_TELLER_DEPOSIT_SESSION",
              "RECONCILE_BASE_TELLER_DEPOSIT_SESSION",
              "CREATE_BASE_TELLER_DEPOSIT",
              "READ_BASE_TELLER_DEPOSIT",
              "DEPOSIT_SAVINGSACCOUNT",
              // The existing check deposit workflow, which session checks reuse, requires it.
              "CREATE_SAVINGSACCOUNT",
              // The existing customer position also lists loans.
              "READ_LOAN",
              "READ_BASE_TELLER_WITHDRAWAL"));
    }
    return permissions;
  }

  private static long role(final String name, final List<String> permissions) {
    final long id = post("/v1/roles", Map.of("name", name, "description", name));
    final var granted = new HashMap<String, Boolean>();
    permissions.forEach(p -> granted.put(p, true));
    ok("mifos", "PUT", "/v1/roles/" + id + "/permissions", Map.of("permissions", granted));
    return id;
  }

  private static long gl(final String name, final int type) {
    return post(
        "/v1/glaccounts",
        Map.of(
            "name",
            name,
            "glCode",
            UUID.randomUUID().toString().substring(0, 12),
            "type",
            type,
            "usage",
            1,
            "manualEntriesAllowed",
            true));
  }

  @BeforeEach
  void drawers(TestInfo test) {
    drawers(!test.getTags().contains(LEGACY_OVERLAPPING_DRAWERS));
  }

  private void drawers(boolean provision) {
    suffix = UUID.randomUUID().toString().substring(0, 8);
    office =
        post(
            "/v1/offices",
            Map.of(
                "parentId",
                1,
                "name",
                "WEB1566 " + suffix,
                "openingDate",
                date,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"));
    teller =
        post(
            "/v1/tellers",
            Map.of(
                "officeId",
                office,
                "name",
                "WEB1566 " + suffix,
                "startDate",
                date,
                "endDate",
                endDate,
                "status",
                300,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"));
    headStaff = staff("Head");
    head = cashier(headStaff);
    final long staffA = staff("A");
    final long staffB = staff("B");
    cashierA = cashier(staffA);
    cashierB = cashier(staffB);
    tellerA = "mds-a-" + suffix;
    tellerB = "mds-b-" + suffix;
    reader = "mds-r-" + suffix;
    user(tellerA, staffA, List.of(tellerRole));
    user(tellerB, staffB, List.of(tellerRole, clearingRole));
    user(reader, null, List.of(readerRole));
    if (provision) {
      provisionDrawers();
    }
    client = person("Ledger", suffix + " Person");
    otherClient = person("Other", suffix);
    corporate =
        post(
            "/v1/clients",
            Map.of(
                "officeId",
                office,
                "legalFormId",
                2,
                "fullname",
                "Ledger " + suffix + " Holdings",
                "active",
                true,
                "activationDate",
                date,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"));
    account = account(client, true);
    secondAccount = account(client, true);
    othersAccount = account(otherClient, true);
    pendingAccount = account(client, false);
  }

  private long staff(final String name) {
    return post(
        "/v1/staff",
        Map.of(
            "officeId",
            office,
            "firstname",
            "WEB1566",
            "lastname",
            name + suffix,
            "isLoanOfficer",
            false,
            "isActive",
            true));
  }

  private long cashier(final long staff) {
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + teller + "/cashiers",
        Map.of(
            "staffId",
            staff,
            "startDate",
            date,
            "endDate",
            endDate,
            "isFullDay",
            true,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"));
    return ok("mifos", "GET", "/v1/tellers/" + teller + "/cashiers", null)
        .getLong("cashiers.find { it.staffId == " + staff + " }.id");
  }

  private void user(final String name, final Long staff, final List<Long> roles) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("username", name);
    body.put("firstname", "WEB1566");
    body.put("lastname", "Teller");
    body.put("email", name + "@example.invalid");
    body.put("officeId", office);
    if (staff != null) {
      body.put("staffId", staff);
    }
    body.put("roles", roles);
    body.put("sendPasswordToEmail", false);
    body.put("password", SECRET);
    body.put("repeatPassword", SECRET);
    body.put("passwordNeverExpires", true);
    post("/v1/users", body);
  }

  private void provisionDrawers() {
    allocate("SAFE_VAULT_OPENING", 20, null, null);
    allocate("HEAD_CASHIER_ALLOCATION", 20, null, head);
    allocate("OPERATIONAL_TELLER_ALLOCATION", 5, head, cashierA);
    allocate("OPERATIONAL_TELLER_ALLOCATION", 5, head, cashierB);
  }

  private void allocate(final String type, final int each, final Long from, final Long to) {
    final var body = new HashMap<String, Object>();
    body.put("idempotencyKey", UUID.randomUUID().toString());
    body.put("operationType", type);
    body.put("officeId", office);
    body.put("businessDate", date);
    body.put("currencyCode", MXN);
    final List<Map<String, Object>> lines = new ArrayList<>();
    int total = 0;
    for (var entry : CATALOG.entrySet()) {
      lines.add(
          Map.of("denominationId", entry.getKey(), "value", entry.getValue(), "quantity", each));
      total += entry.getValue() * each;
    }
    body.put("amount", total);
    body.put("denominations", lines);
    body.put("sourceCashierId", from);
    body.put("destinationCashierId", to);
    ok("mifos", "POST", "/v2/base-teller/cash-allocations", body);
  }

  private long person(final String first, final String last) {
    return post(
        "/v1/clients",
        Map.of(
            "officeId",
            office,
            "legalFormId",
            1,
            "firstname",
            first,
            "lastname",
            last,
            "active",
            true,
            "activationDate",
            date,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"));
  }

  private long account(final long owner, final boolean active) {
    final long id =
        post(
            "/v1/savingsaccounts",
            Map.of(
                "clientId", owner,
                "productId", product,
                "submittedOnDate", date,
                "dateFormat", "yyyy-MM-dd",
                "locale", "en"));
    if (active) {
      for (String command : List.of("approve", "activate")) {
        ok(
            "mifos",
            "POST",
            "/v1/savingsaccounts/" + id + "?command=" + command,
            Map.of(command + "dOnDate", date, "dateFormat", "yyyy-MM-dd", "locale", "en"));
      }
    }
    return id;
  }

  // ------------------------------------------------------------------ session requests

  private static List<Map<String, Object>> cash(final Object... pairs) {
    final List<Map<String, Object>> lines = new ArrayList<>();
    for (int i = 0; i < pairs.length; i += 2) {
      lines.add(Map.of("denominationId", pairs[i], "quantity", pairs[i + 1]));
    }
    return lines;
  }

  private Map<String, Object> openBody(
      final String key, final long owner, final String amount, final List<?> cash) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key + suffix);
    body.put("clientId", owner);
    body.put("currencyCode", MXN);
    body.put("paymentTypeId", cashType);
    body.put("amount", new BigDecimal(amount));
    body.put("denominations", cash);
    return body;
  }

  private JsonPath open(
      final String user, final String key, final String amount, final List<?> cash) {
    return ok(user, "POST", ROOT, openBody(key, client, amount, cash));
  }

  private Map<String, Object> cashDeposit(
      final String key, final long version, final long target, final String amount) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key + suffix);
    body.put("expectedVersion", version);
    body.put("savingsAccountId", target);
    body.put("fundingType", "CASH");
    body.put("amount", new BigDecimal(amount));
    return body;
  }

  private Map<String, Object> checkDeposit(
      final String key, final long version, final List<Map<String, Object>> checks) {
    BigDecimal total = BigDecimal.ZERO;
    for (var check : checks) {
      total = total.add((BigDecimal) check.get("amount"));
    }
    final var body = cashDeposit(key, version, account, total.toPlainString());
    body.put("fundingType", "CHECK");
    body.put("paymentTypeId", checkType);
    body.put("checks", checks);
    return body;
  }

  private Map<String, Object> check(final String number, final String amount, final String status) {
    final var check = new LinkedHashMap<String, Object>();
    check.put("checkType", "OWN_BANK");
    check.put("bank", "Synthetic Bank");
    check.put("checkNumber", number + suffix);
    check.put("amount", new BigDecimal(amount));
    check.put("clearingStatus", status);
    return check;
  }

  private Map<String, Object> closing(final String key, final long version) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key + suffix);
    body.put("expectedVersion", version);
    body.put("confirmed", true);
    return body;
  }

  private Map<String, Object> change(
      final String key, final long version, final String amount, final List<?> cash) {
    final var body = closing(key, version);
    body.put("amount", new BigDecimal(amount));
    body.put("denominations", cash);
    return body;
  }

  private Map<String, Object> tender(
      final String key, final long version, final String amount, final List<?> cash) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key + suffix);
    body.put("expectedVersion", version);
    body.put("amount", new BigDecimal(amount));
    body.put("denominations", cash);
    return body;
  }

  // ------------------------------------------------------------------ native evidence

  private BigDecimal netCash(final long cashier) {
    return dec(
        ok(
            "mifos",
            "GET",
            "/v1/tellers/"
                + teller
                + "/cashiers/"
                + cashier
                + "/summaryandtransactions?currencyCode=MXN",
            null),
        "netCash");
  }

  /**
   * Real drawer composition from the fail-closed inventory, read through the withdrawal context.
   */
  private Map<String, Long> drawer(final String user) {
    final JsonPath context = ok(user, "GET", "/v2/base-teller/withdrawals/context", null);
    final Map<String, Long> quantities = new HashMap<>();
    for (String id : CATALOG.keySet()) {
      quantities.put(
          id,
          context.getLong(
              "denominations.find { it.denominationId == '" + id + "' }.availableQuantity"));
    }
    return quantities;
  }

  private static Map<String, Long> drawerWith(final Object... changes) {
    final Map<String, Long> expected = new HashMap<>();
    CATALOG.keySet().forEach(id -> expected.put(id, 5L));
    for (int i = 0; i < changes.length; i += 2) {
      expected.merge((String) changes[i], ((Integer) changes[i + 1]).longValue(), Long::sum);
    }
    return expected;
  }

  private static BigDecimal balance(final long savings) {
    return new BigDecimal(
        querySingleValueInDefaultTenant(
            "SELECT COALESCE(account_balance_derived,0) FROM m_savings_account WHERE id="
                + savings));
  }

  private static int transactions(final long savings) {
    return Integer.parseInt(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_savings_account_transaction WHERE savings_account_id="
                + savings));
  }

  private static void assertJournal(final long transactionId, final String amount) {
    final String sql =
        "SELECT COALESCE(SUM(amount),0) FROM acc_gl_journal_entry WHERE reversed=false AND"
            + " savings_transaction_id="
            + transactionId;
    assertAmount(
        amount,
        new BigDecimal(
            querySingleValueInDefaultTenant(sql + " AND type_enum=2 AND account_id=" + cashGl)));
    assertAmount(
        amount,
        new BigDecimal(
            querySingleValueInDefaultTenant(sql + " AND type_enum=1 AND account_id=" + controlGl)));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM acc_gl_journal_entry WHERE savings_transaction_id="
                + transactionId));
  }

  // ------------------------------------------------------------------ scenarios

  @Test
  void completedCashDepositBlocksBranchDisableUntilTheDrawerCashIsReturned() {
    drawers(false);
    assertAmount("0", netCash(cashierA));
    completeCashDeposit("unprovisioned", "500", "MXN-500");
    assertAmount("500", netCash(cashierA));

    String disable = "/v2/offices/" + office + "?command=disable";
    var rejected = call("mifos", "POST", disable, disableRequest());
    assertEquals(403, rejected.statusCode(), rejected::asString);
    assertEquals(
        "error.msg.office.open.teller.sessions",
        rejected.jsonPath().getString("userMessageGlobalisationCode"));
    assertTrue(rejected.asString().contains(Long.toString(cashierA)));
    assertEquals(
        "ACTIVE",
        ok("mifos", "GET", "/v2/offices/" + office + "/operational-profile", null)
            .getString("status"));

    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + teller + "/cashiers/" + cashierA + "/settle",
        Map.of(
            "txnAmount",
            500,
            "txnNote",
            "Return the customer's deposited cash to the vault",
            "currencyCode",
            MXN,
            "txnDate",
            date,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"));
    assertAmount("0", netCash(cashierA));
    ok("mifos", "POST", disable, disableRequest());
    assertEquals(
        "DISABLED",
        ok("mifos", "GET", "/v2/offices/" + office + "/operational-profile", null)
            .getString("status"));
    assertEquals(1, transactions(account));
    assertAmount("500", balance(account));
  }

  @Test
  @Tag(LEGACY_OVERLAPPING_DRAWERS)
  void endOfDayClosingSettlesTodaysDepositAndLeavesTheEarlierDrawerCashForItsOwnClosing() {
    String authorizer = "mds-head-" + suffix;
    user(
        authorizer,
        headStaff,
        List.of(role("MX743 dated closing", List.of("AUTHORIZE_BASE_TELLER_END_OF_DAY_CLOSING"))));
    String firstDay = date;
    String secondDay = LocalDate.parse(firstDay).plusDays(1).toString();
    String priorContext =
        CLOSINGS
            + "/context?cashierId="
            + cashierA
            + "&currencyCode="
            + MXN
            + "&businessDate="
            + firstDay;

    String configuration =
        "/v1/configurations/"
            + querySingleValueInDefaultTenant(
                "SELECT id FROM c_configuration WHERE name='enable-business-date'");
    boolean previouslyEnabled = ok("mifos", "GET", configuration, null).getBoolean("enabled");
    ok("mifos", "PUT", configuration, Map.of("enabled", true));
    try {
      // Recreate a legacy overlapping drawer while retaining real native postings for both dates.
      date = secondDay;
      setBusinessDate(date);
      allocate("SAFE_VAULT_OPENING", 5, null, null);
      allocate("HEAD_CASHIER_ALLOCATION", 5, null, head);
      allocate("OPERATIONAL_TELLER_ALLOCATION", 5, head, cashierA);

      date = firstDay;
      setBusinessDate(date);
      provisionDrawers();
      completeCashDeposit("first", "500", "MXN-500");
      assertAmount("4800", dec(ok("mifos", "GET", priorContext, null), "expectedAmount"));

      date = secondDay;
      setBusinessDate(date);
      assertAmount("9100", netCash(cashierA));
      completeCashDeposit("second", "200", "MXN-200");
      assertAmount("9300", netCash(cashierA));

      var declaration =
          Map.of(
              "cashierId",
              cashierA,
              "businessDate",
              date,
              "idempotencyKey",
              "dated-eod-" + suffix,
              "currencies",
              List.of(
                  Map.of(
                      "currencyCode",
                      MXN,
                      "denominations",
                      cash("MXN-500", 5, "MXN-200", 6, "MXN-100", 5, "MXN-50", 5, "MXN-10", 5),
                      "vouchers",
                      0,
                      "checks",
                      List.of())),
              "authorization",
              Map.of("username", authorizer, "credential", SECRET));
      var completed = ok("mifos", "POST", END_OF_DAY, declaration);
      assertEquals("COMPLETED", completed.getString("status"));
      assertEquals("BALANCED", completed.getString("balancesByCurrency[0].reconciliationStatus"));
      assertAmount("4500", dec(completed, "balancesByCurrency[0].expectedCash"));
      assertAmount("4500", dec(completed, "balancesByCurrency[0].settledCash"));
      assertAmount("4800", netCash(cashierA));

      var priorPosition = ok("mifos", "GET", priorContext, null);
      assertEquals("OPEN", priorPosition.getString("registerStatus"));
      assertAmount("4800", dec(priorPosition, "expectedAmount"));

      var priorDenominations = new ArrayList<Map<String, Object>>();
      CATALOG.forEach(
          (id, value) ->
              priorDenominations.add(
                  Map.of(
                      "denominationId",
                      id,
                      "value",
                      value,
                      "quantity",
                      id.equals("MXN-500") ? 6 : 5)));
      var priorClosing =
          ok(
              "mifos",
              "POST",
              CLOSINGS,
              Map.of(
                  "cashierId",
                  cashierA,
                  "currencyCode",
                  MXN,
                  "businessDate",
                  firstDay,
                  "idempotencyKey",
                  "prior-closing-" + suffix,
                  "denominations",
                  priorDenominations,
                  "checkIds",
                  List.of()));
      assertEquals("BALANCED", priorClosing.getString("differenceType"));
      assertAmount("0", netCash(cashierA));
      assertAmount("700", balance(account));
    } finally {
      date = firstDay;
      try {
        setBusinessDate(firstDay);
      } finally {
        ok("mifos", "PUT", configuration, Map.of("enabled", previouslyEnabled));
      }
    }
  }

  private void completeCashDeposit(String key, String amount, String denomination) {
    long id = open(tellerA, key + "-open", amount, cash(denomination, 1)).getLong("id");
    var posting =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/deposits",
            cashDeposit(key + "-post", 1, account, amount));
    assertEquals("POSTED", posting.getString("outcome"));
    var complete =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/complete",
            closing(key + "-complete", posting.getLong("session.version")));
    assertEquals("COMPLETED", complete.getString("status"));
  }

  private static void setBusinessDate(String value) {
    ok(
        "mifos",
        "POST",
        "/v1/businessdate",
        Map.of("type", "BUSINESS_DATE", "date", value, "dateFormat", "yyyy-MM-dd", "locale", "en"));
  }

  @Test
  void disabledBranchRejectsMultiDepositOpeningWithoutAcceptingTender() {
    drawers(false);
    ok("mifos", "POST", "/v2/offices/" + office + "?command=disable", disableRequest());
    var rejected =
        call(tellerA, "POST", ROOT, openBody("disabled", client, "500", cash("MXN-500", 1)));
    assertEquals(403, rejected.statusCode(), rejected::asString);
    assertEquals(
        "error.msg.office.disabled", rejected.jsonPath().getString("userMessageGlobalisationCode"));
    assertTrue(ok(tellerA, "GET", ROOT + "/active", null).getList("id").isEmpty());
    assertEquals(0, transactions(account));
  }

  @Test
  void branchCannotBeDisabledUntilMultiDepositTenderIsReturned() {
    drawers(false);
    var opened = open(tellerA, "open", "500", cash("MXN-500", 1));
    long id = opened.getLong("id");
    String disable = "/v2/offices/" + office + "?command=disable";
    var rejected = call("mifos", "POST", disable, disableRequest());
    assertEquals(403, rejected.statusCode(), rejected::asString);
    assertEquals(
        "error.msg.office.open.teller.sessions",
        rejected.jsonPath().getString("userMessageGlobalisationCode"));
    ok(
        tellerA,
        "POST",
        ROOT + "/" + id + "/cancel",
        Map.of(
            "idempotencyKey",
            "cancel" + suffix,
            "expectedVersion",
            1,
            "confirmed",
            true,
            "reason",
            "Return unused tender"));
    ok("mifos", "POST", disable, disableRequest());
    assertEquals(0, transactions(account));
  }

  private static Map<String, Object> disableRequest() {
    return Map.of(
        "reason",
        "Seasonal closure",
        "effectiveFrom",
        date,
        "locale",
        "en",
        "dateFormat",
        "yyyy-MM-dd");
  }

  @Test
  void oneTenderFundsSeveralNativeDepositsAndExactChangeReconcilesWithTheDrawer() {
    final BigDecimal netCashBefore = netCash(cashierA);
    assertEquals(drawerWith(), drawer(tellerA));

    final JsonPath opened = open(tellerA, "open", "1200", cash("MXN-500", 2, "MXN-200", 1));
    final long id = opened.getLong("id");
    assertEquals("OPEN", opened.getString("status"));
    assertEquals(1L, opened.getLong("version"));
    assertAmount("1200", dec(opened, "balance.remaining"));
    assertEquals(cashierA, opened.getLong("cashier.cashierId"));
    // The open session holds customer cash: other drawer operations fail closed.
    refused(
        "multi.deposit.session.active",
        tellerA,
        "GET",
        "/v2/base-teller/withdrawals/context",
        null);
    assertEquals(List.of(id), ok(tellerA, "GET", ROOT + "/active", null).getList("id", Long.class));

    final JsonPath first =
        ok(tellerA, "POST", ROOT + "/" + id + "/deposits", cashDeposit("d1", 1, account, "700"));
    assertEquals("POSTED", first.getString("outcome"), first::prettify);
    final long firstTransaction = first.getLong("deposit.savingsTransactionId");
    assertJournal(firstTransaction, "700");
    assertAmount("500", dec(first, "session.balance.remaining"));

    // A retried request with the same key and the old version replays: one native posting.
    final JsonPath replay =
        ok(tellerA, "POST", ROOT + "/" + id + "/deposits", cashDeposit("d1", 1, account, "700"));
    assertEquals(firstTransaction, replay.getLong("deposit.savingsTransactionId"));
    assertEquals(1, transactions(account));
    refused(
        "idempotency.conflict",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("d1", 1, account, "701"));
    refused(
        "version.conflict",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("d-stale", 1, secondAccount, "10"));

    final long v2 = first.getLong("session.version");
    final JsonPath second =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/deposits",
            cashDeposit("d2", v2, secondAccount, "350"));
    assertEquals("POSTED", second.getString("outcome"), second::prettify);
    assertJournal(second.getLong("deposit.savingsTransactionId"), "350");
    assertAmount("150", dec(second, "session.balance.remaining"));
    assertAmount("1050", dec(second, "session.balance.allocated"));
    assertTrue(
        second
            .getList("session.availableActions", String.class)
            .contains("FINISH_AND_DELIVER_CHANGE"));
    assertAmount("700", balance(account));
    assertAmount("350", balance(secondAccount));
    // Native Fineract derives the cashier cash-in from the deposits: no cashier rows are added.
    assertAmount(netCashBefore.add(new BigDecimal("1050")).toPlainString(), netCash(cashierA));

    final long v3 = second.getLong("session.version");
    refused(
        "change.amount.mismatch",
        tellerA,
        "POST",
        ROOT + "/" + id + "/change-delivery",
        change("chg", v3, "100", cash("MXN-100", 1)));
    final JsonPath done =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/change-delivery",
            change("chg", v3, "150", cash("MXN-100", 1, "MXN-50", 1)));
    assertEquals("COMPLETED", done.getString("status"));
    assertAmount("0", dec(done, "balance.remaining"));
    assertAmount("150", dec(done, "balance.changeDelivered"));
    // Every peso reconciles: drawer = allocation + tender - change; cash-in = deposits only.
    assertEquals(
        drawerWith("MXN-500", 2, "MXN-200", 1, "MXN-100", -1, "MXN-50", -1), drawer(tellerA));
    assertAmount(netCashBefore.add(new BigDecimal("1050")).toPlainString(), netCash(cashierA));
    assertTrue(ok(tellerA, "GET", ROOT + "/active", null).getList("id").isEmpty());

    final JsonPath reconciliation = ok(tellerA, "GET", ROOT + "/" + id + "/reconciliation", null);
    assertEquals(
        "RECONCILED", reconciliation.getString("reconciliationStatus"), reconciliation.prettify());
    assertTrue(reconciliation.getList("blockers").isEmpty());
    assertAmount("1050", dec(reconciliation, "summary.nativeCashierInflows"));
    assertAmount("0", dec(reconciliation, "summary.nativeDifference"));
    assertAmount("1050", dec(reconciliation, "summary.bankCashPosition"));
    assertTrue(
        reconciliation.getList("evidence.consistent", Boolean.class).stream().allMatch(b -> b));

    final int before = transactions(account) + transactions(secondAccount);
    final JsonPath receipt = ok(tellerA, "GET", ROOT + "/" + id + "/receipt", null);
    assertEquals(
        receipt.prettify(), ok(tellerA, "GET", ROOT + "/" + id + "/receipt", null).prettify());
    assertEquals("COMPLETED", receipt.getString("receiptStatus"));
    assertFalse(receipt.getBoolean("partial"));
    assertEquals(2, receipt.getList("deposits").size());
    assertEquals(before, transactions(account) + transactions(secondAccount));
    // Session deposits keep their individual receipts on the existing endpoint.
    final String individual = first.getString("deposit.receiptNumber");
    assertEquals(
        individual,
        ok(tellerA, "GET", "/v2/base-teller/deposits/" + individual, null)
            .getString("receiptNumber"));

    // The completed session is immutable.
    refused(
        "closed",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("d3", done.getLong("version"), account, "10"));
  }

  @Test
  void shortfallNeverPostsAndAdditionalCashCoversTheSameDeposit() {
    final BigDecimal netCashBefore = netCash(cashierA);
    final JsonPath opened = open(tellerA, "open", "500", cash("MXN-500", 1));
    final long id = opened.getLong("id");

    final JsonPath shortfall =
        ok(tellerA, "POST", ROOT + "/" + id + "/deposits", cashDeposit("d1", 1, account, "800"));
    assertEquals("SHORTFALL", shortfall.getString("outcome"), shortfall::prettify);
    assertAmount("300", dec(shortfall, "shortfall.requiredAdditionalCash"));
    assertEquals("AWAITING_ADDITIONAL_CASH", shortfall.getString("session.status"));
    assertEquals(0, transactions(account));

    final JsonPath covered =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/cash-tenders",
            tender(
                "add",
                shortfall.getLong("session.version"),
                "300",
                cash("MXN-200", 1, "MXN-100", 1)));
    assertEquals("OPEN", covered.getString("status"));
    assertAmount("800", dec(covered, "balance.cashReceived"));

    final JsonPath posted =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/deposits",
            cashDeposit("d1", covered.getLong("version"), account, "800"));
    assertEquals("POSTED", posted.getString("outcome"), posted::prettify);
    assertAmount("0", dec(posted, "session.balance.remaining"));
    assertEquals(1, transactions(account));

    final JsonPath completed =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/complete",
            closing("done", posted.getLong("session.version")));
    assertEquals("COMPLETED", completed.getString("status"));
    assertEquals(drawerWith("MXN-500", 1, "MXN-200", 1, "MXN-100", 1), drawer(tellerA));
    assertAmount(netCashBefore.add(new BigDecimal("800")).toPlainString(), netCash(cashierA));
  }

  @Test
  void concurrentRequestsCannotSpendTheSameCashTwice() throws Exception {
    final long id = open(tellerA, "open", "1000", cash("MXN-500", 2)).getLong("id");
    final List<Response> distinct =
        concurrently(
            () ->
                call(
                    tellerA,
                    "POST",
                    ROOT + "/" + id + "/deposits",
                    cashDeposit("a", 1, account, "700")),
            () ->
                call(
                    tellerA,
                    "POST",
                    ROOT + "/" + id + "/deposits",
                    cashDeposit("b", 1, account, "700")));
    assertEquals(1, distinct.stream().filter(r -> r.statusCode() == 200).count());
    assertEquals(1, transactions(account));

    final long version = ok(tellerA, "GET", ROOT + "/" + id, null).getLong("version");
    final List<Response> sameKey =
        concurrently(
            () ->
                call(
                    tellerA,
                    "POST",
                    ROOT + "/" + id + "/deposits",
                    cashDeposit("c", version, secondAccount, "300")),
            () ->
                call(
                    tellerA,
                    "POST",
                    ROOT + "/" + id + "/deposits",
                    cashDeposit("c", version, secondAccount, "300")));
    assertTrue(sameKey.stream().allMatch(r -> r.statusCode() == 200), sameKey.get(0)::asString);
    assertEquals(
        sameKey.get(0).jsonPath().getLong("deposit.savingsTransactionId"),
        sameKey.get(1).jsonPath().getLong("deposit.savingsTransactionId"));
    assertEquals(1, transactions(secondAccount));
    final JsonPath session = ok(tellerA, "GET", ROOT + "/" + id, null);
    assertAmount("1000", dec(session, "balance.allocated"));
    assertAmount("0", dec(session, "balance.remaining"));
  }

  @Test
  void checksKeepTheirClearingRulesAndNeverFundSessionCash() {
    final long id = open(tellerA, "open", "500", cash("MXN-500", 1)).getLong("id");
    final JsonPath pending =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/deposits",
            checkDeposit(
                "chk1",
                1,
                List.of(
                    check("A1", "300", "SUBJECT_TO_COLLECTION"),
                    check("A2", "200", "SUBJECT_TO_COLLECTION"))));
    assertEquals("PENDING_COLLECTION", pending.getString("outcome"), pending::prettify);
    assertAmount("500", dec(pending, "session.balance.available"));
    assertAmount("0", balance(account));
    final long v = pending.getLong("session.version");
    refused(
        "check.clearing.mixed",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        checkDeposit(
            "chk2",
            v,
            List.of(check("B1", "100", "CLEARED"), check("B2", "100", "SUBJECT_TO_COLLECTION"))));
    // Teller A lacks AUTHORIZE_BASE_TELLER_CHECK_CLEARING.
    refused(
        null,
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        checkDeposit("chk3", v, List.of(check("C1", "100", "CLEARED"))));
    assertAmount("0", balance(account));

    final long other =
        ok(tellerB, "POST", ROOT, openBody("open-b", client, "100", cash("MXN-100", 1)))
            .getLong("id");
    final BigDecimal netCashB = netCash(cashierB);
    final JsonPath cleared =
        ok(
            tellerB,
            "POST",
            ROOT + "/" + other + "/deposits",
            checkDeposit("chk4", 1, List.of(check("D1", "250", "CLEARED"))));
    assertEquals("POSTED", cleared.getString("outcome"), cleared::prettify);
    assertAmount("250", balance(account));
    assertAmount("100", dec(cleared, "session.balance.available"));
    // A check is not cash: the cashier cash position does not move.
    assertAmount(netCashB.toPlainString(), netCash(cashierB));
    final JsonPath summary = ok(tellerB, "GET", ROOT + "/" + other + "/reconciliation", null);
    assertAmount("250", dec(summary, "summary.postedCheckDeposits"));
    assertAmount("0", dec(summary, "summary.cashDeposits"));
  }

  @Test
  void ownershipScopeEligibilityAndPermissionsAreEnforced() {
    final long id = open(tellerA, "open", "1000", cash("MXN-500", 2)).getLong("id");
    refused(
        "owner.required",
        tellerB,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("b1", 1, account, "100"));
    refused(
        "account.owner",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("a1", 1, othersAccount, "100"));
    refused(
        "account.inactive",
        tellerA,
        "POST",
        ROOT + "/" + id + "/deposits",
        cashDeposit("a2", 1, pendingAccount, "100"));
    refused(
        null, reader, "POST", ROOT + "/" + id + "/deposits", cashDeposit("r1", 1, account, "100"));
    assertEquals(id, ok(reader, "GET", ROOT + "/" + id, null).getLong("id"));
    final long firstOfficeClient = client;
    final long firstOfficeAccount = account;
    // A teller of a sibling office can neither see the session nor serve its customer.
    drawers(true);
    refused("not.found", tellerA, "GET", ROOT + "/" + id, null);
    refused(
        "customer.not.found",
        tellerA,
        "POST",
        ROOT,
        openBody("x", firstOfficeClient, "500", cash("MXN-500", 1)));
    assertEquals(0, transactions(firstOfficeAccount));
  }

  @Test
  void cancellationAndNativeReversalNeverLeaveFundsUnresolved() {
    final BigDecimal netCashBefore = netCash(cashierA);
    final JsonPath cancelled =
        ok(
            tellerA,
            "POST",
            ROOT
                + "/"
                + open(tellerA, "open1", "500", cash("MXN-500", 1)).getLong("id")
                + "/cancel",
            closing("cancel1", 1));
    assertEquals("CANCELLED", cancelled.getString("status"));
    assertEquals(drawerWith(), drawer(tellerA));

    final long id = open(tellerA, "open2", "1000", cash("MXN-500", 2)).getLong("id");
    final JsonPath posted =
        ok(tellerA, "POST", ROOT + "/" + id + "/deposits", cashDeposit("d1", 1, account, "400"));
    final long version = posted.getLong("session.version");
    refused(
        "cancel.deposits.exist",
        tellerA,
        "POST",
        ROOT + "/" + id + "/cancel",
        closing("cancel2", version));

    // A supervisor undoes the deposit natively, outside the session.
    ok(
        "mifos",
        "POST",
        "/v1/savingsaccounts/"
            + account
            + "/transactions/"
            + posted.getLong("deposit.savingsTransactionId")
            + "?command=undo",
        Map.of());
    final JsonPath detected = ok(tellerA, "GET", ROOT + "/" + id + "/reconciliation", null);
    assertEquals("RECONCILIATION_REQUIRED", detected.getString("reconciliationStatus"));
    refused(
        null,
        tellerA,
        "POST",
        ROOT + "/" + id + "/change-delivery",
        change("chg", version, "600", cash("MXN-500", 1, "MXN-100", 1)));
    ok(tellerA, "POST", ROOT + "/" + id + "/reconciliation", closing("rec", version));
    final JsonPath resolved = ok(tellerA, "GET", ROOT + "/" + id, null);
    assertEquals("REVERSED", resolved.getString("deposits[0].status"));
    assertAmount("1000", dec(resolved, "balance.remaining"));
    final JsonPath done =
        ok(
            tellerA,
            "POST",
            ROOT + "/" + id + "/change-delivery",
            change("chg2", resolved.getLong("version"), "1000", cash("MXN-500", 2)));
    assertEquals("COMPLETED", done.getString("status"));
    assertEquals(drawerWith(), drawer(tellerA));
    assertAmount(netCashBefore.toPlainString(), netCash(cashierA));
  }

  @Test
  void existingDepositEndpointsKeepTheirContractsAndGainSafeEligibility() {
    final JsonPath position =
        ok(tellerA, "GET", "/v2/base-teller/deposits/customers/" + client + "/position", null);
    assertTrue(
        position.getBoolean(
            "savingsAccounts.find { it.accountId == " + account + " }.depositEligible"));
    assertEquals(
        "SAVINGS",
        position.getString("savingsAccounts.find { it.accountId == " + account + " }.accountType"));
    assertFalse(
        position.getBoolean(
            "savingsAccounts.find { it.accountId == " + pendingAccount + " }.depositEligible"));
    assertTrue(
        position
            .getList(
                "savingsAccounts.find { it.accountId == "
                    + pendingAccount
                    + " }.depositRestrictions",
                String.class)
            .contains("ACCOUNT_INACTIVE"));

    final String name = "Ledger " + suffix;
    final List<Long> everyone = search(name);
    assertTrue(everyone.containsAll(List.of(client, corporate)), everyone::toString);
    assertEquals(List.of(corporate), search("*" + name));
    // LIKE wildcards in user text are literal: they never widen the search.
    assertTrue(search("%").isEmpty());
    assertTrue(search("Ledger_" + suffix).isEmpty());

    final BigDecimal netCashBefore = netCash(cashierA);
    final String receipt =
        ok(
                tellerA,
                "POST",
                "/v2/base-teller/deposits",
                Map.of(
                    "idempotencyKey",
                    "single-" + suffix,
                    "clientId",
                    client,
                    "savingsAccountId",
                    account,
                    "transactionDate",
                    date,
                    "dateFormat",
                    "yyyy-MM-dd",
                    "locale",
                    "en",
                    "funding",
                    Map.of(
                        "type",
                        "CASH",
                        "amount",
                        100,
                        "currencyCode",
                        MXN,
                        "paymentTypeId",
                        cashType,
                        "denominations",
                        List.of(Map.of("denominationId", "MXN-100", "value", 100, "quantity", 1)))))
            .getString("receiptNumber");
    assertNotNull(receipt);
    assertEquals(
        receipt,
        ok(tellerA, "GET", "/v2/base-teller/deposits/" + receipt, null).getString("receiptNumber"));
    assertAmount("100", balance(account));
    assertAmount(netCashBefore.add(new BigDecimal("100")).toPlainString(), netCash(cashierA));
    assertEquals(drawerWith("MXN-100", 1), drawer(tellerA));
  }

  private List<Long> search(final String query) {
    final Response r =
        given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), tellerA, SECRET))
            .queryParam("q", query)
            .get(SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/deposits/customers");
    assertEquals(200, r.statusCode(), r::asString);
    return r.jsonPath(DECIMALS).getList("clientId", Long.class);
  }

  @SafeVarargs
  private static List<Response> concurrently(final Callable<Response>... calls) throws Exception {
    final var pool = Executors.newFixedThreadPool(calls.length);
    try {
      final List<Future<Response>> futures = new ArrayList<>();
      for (Callable<Response> c : calls) {
        futures.add(pool.submit(c));
      }
      final List<Response> responses = new ArrayList<>();
      for (Future<Response> f : futures) {
        responses.add(f.get());
      }
      return responses;
    } finally {
      pool.shutdownNow();
    }
  }
}
