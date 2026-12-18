/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CashAllocationsApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";

  private static final String PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/cash-allocations";
  private static final String CLOSINGS = API + "/v2/base-teller/closings";
  private static final String AUTHORIZED_USERNAME = "web1221-read-allocation";
  private static final String RESTRICTED_USERNAME = "web1221-no-allocation";
  private static final String CATALOG =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/denominations";
  private static String currency;
  private static String denominationIdentifier;

  @BeforeAll
  static void seedDenominationAndRestrictedUser() {
    currency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_organisation_currency ORDER BY code LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('web1221-unit',%s,1,'COIN',true)
        ON CONFLICT (currency_code,value) DO UPDATE SET active=true;

        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1221 allocation reader','Cash allocation read role',false),
               ('WEB-1221 no allocation','Cash allocation permission denial role',false)
        ON CONFLICT (name) DO NOTHING;

        INSERT INTO m_appuser (
          office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT 1,%s,'WEB','Reader',password,'web1221-reader@example.test',false,
                 true,true,true,true,CURRENT_DATE,true
          FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO UPDATE SET office_id=EXCLUDED.office_id;

        INSERT INTO m_appuser (
          office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT 1,%s,'WEB','Restricted',password,'web1221-restricted@example.test',false,
                 true,true,true,true,CURRENT_DATE,true
          FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO UPDATE SET office_id=EXCLUDED.office_id;

        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE r.name='WEB-1221 allocation reader'
          AND p.code IN ('READ_BASE_TELLER_CASH_ALLOCATION',
                         'CREATE_BASE_TELLER_CASH_ALLOCATION',
                         'REPRINT_BASE_TELLER_CASH_ALLOCATION',
                         'CREATE_JOURNALENTRY',
                         'ALLOCATECASHTOCASHIER_TELLER',
                         'SETTLECASHFROMCASHIER_TELLER')
        ON CONFLICT DO NOTHING;

        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username=%s AND r.name='WEB-1221 allocation reader'
        ON CONFLICT DO NOTHING;

        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username=%s AND r.name='WEB-1221 no allocation'
        ON CONFLICT DO NOTHING;

        INSERT INTO acc_gl_account
          (name,gl_code,disabled,manual_journal_entries_allowed,account_usage,classification_enum)
        VALUES ('WEB-1221 Main Vault','WEB1221-VAULT',false,true,2,1),
               ('WEB-1221 Teller Cash','WEB1221-TELLER',false,true,2,1),
               ('WEB-1221 Opening Contra','WEB1221-CONTRA',false,true,2,4)
        ON CONFLICT (gl_code) DO NOTHING;

        INSERT INTO acc_gl_financial_activity_account (gl_account_id,financial_activity_type)
        SELECT id,101 FROM acc_gl_account WHERE gl_code='WEB1221-VAULT'
        ON CONFLICT (financial_activity_type) DO UPDATE SET gl_account_id=EXCLUDED.gl_account_id;

        INSERT INTO acc_gl_financial_activity_account (gl_account_id,financial_activity_type)
        SELECT id,102 FROM acc_gl_account WHERE gl_code='WEB1221-TELLER'
        ON CONFLICT (financial_activity_type) DO UPDATE SET gl_account_id=EXCLUDED.gl_account_id;

        INSERT INTO acc_gl_financial_activity_account (gl_account_id,financial_activity_type)
        SELECT id,300 FROM acc_gl_account WHERE gl_code='WEB1221-CONTRA'
        ON CONFLICT (financial_activity_type) DO UPDATE SET gl_account_id=EXCLUDED.gl_account_id;

        INSERT INTO m_staff (is_loan_officer,office_id,firstname,lastname,display_name,is_active)
        VALUES (false,1,'WEB1221','Head','WEB-1221 Head Cashier',true),
               (false,1,'WEB1221','Teller','WEB-1221 Operational Teller',true);

        INSERT INTO m_tellers (office_id,name,description,state)
        VALUES (1,'WEB-1221 Head Window','Head cashier window',300),
               (1,'WEB-1221 Teller Window','Operational teller window',300);

        INSERT INTO m_cashiers (staff_id,teller_id,description,full_day)
        SELECT s.id,t.id,'WEB-1221 assignment',true
        FROM m_staff s,m_tellers t
        WHERE ((s.display_name='WEB-1221 Head Cashier' AND t.name='WEB-1221 Head Window')
           OR (s.display_name='WEB-1221 Operational Teller' AND t.name='WEB-1221 Teller Window'))
        AND NOT EXISTS (
          SELECT 1 FROM m_cashiers c WHERE c.staff_id=s.id AND c.teller_id=t.id
        );
        """,
        currency,
        AUTHORIZED_USERNAME,
        RESTRICTED_USERNAME,
        AUTHORIZED_USERNAME,
        RESTRICTED_USERNAME);
    // Other HTTP suites share this tenant and may already have configured the unit value.
    // Resolve that denomination's real identifier instead of renaming or duplicating its row.
    denominationIdentifier =
        querySingleValueInDefaultTenant(
            "SELECT identifier FROM m_service_payment_denomination WHERE currency_code='"
                + currency
                + "' AND value=1 AND active=true");
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_appuser u"
                + " JOIN m_appuser_role ur ON ur.appuser_id=u.id"
                + " JOIN m_role_permission rp ON rp.role_id=ur.role_id"
                + " JOIN m_permission p ON p.id=rp.permission_id"
                + " WHERE u.username='web1221-read-allocation'"
                + " AND p.code='READ_BASE_TELLER_CASH_ALLOCATION'"));
  }

  @Test
  void pluginLoadsMigrationAndExposesAuthoritativeContextOverHttp() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .queryParam("officeId", 1)
        .when()
        .get(PATH + "/context")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("businessDate", notNullValue())
        .body("officeId", equalTo(1))
        .body("currencies[0].code", equalTo(currency))
        .body("currencies[0].denominations.identifier", hasItem(denominationIdentifier));
  }

  @Test
  void userWithoutCashAllocationReadPermissionIsForbidden() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), RESTRICTED_USERNAME, "password"))
        .queryParam("officeId", 1)
        .queryParam("currencyCode", currency)
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(403);
  }

  @Test
  void nativeCashMustBeSettledBeforeTheBranchCanBeDisabled() {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String date = businessDate(admin);
    var drawer = createDrawer(admin, date);
    moveNativeCash(admin, drawer, date, "allocate", 10);
    disable(admin, drawer.officeId(), date, 403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.open.teller.sessions"));
    moveNativeCash(admin, drawer, date, "settle", 10);
    disable(admin, drawer.officeId(), date, 200);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 4, 10})
  void overdueClosingSettlesOnlyTheCashStillOwedForItsDay(int alreadyReturned) {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String date = businessDate(admin);
    var drawer = createDrawer(admin, date);
    provisionDrawer(admin, drawer, date);
    int remaining = 10 - alreadyReturned;
    String nextDay = LocalDate.parse(date).plusDays(1).toString();
    withBusinessDateEnabled(
        admin,
        () -> {
          setBusinessDate(admin, nextDay);
          assertEquals(nextDay, businessDate(admin));
          if (alreadyReturned > 0) {
            moveNativeCash(admin, drawer, nextDay, "settle", alreadyReturned);
            moveNativeCash(admin, drawer, nextDay, "allocate", 20);
          }
          disable(admin, drawer.officeId(), nextDay, 403)
              .body(
                  "userMessageGlobalisationCode", equalTo("error.msg.office.open.teller.sessions"));
          String closings = API + "/v2/base-teller/closings";
          var position =
              given(admin)
                  .queryParam("cashierId", drawer.cashierId())
                  .queryParam("currencyCode", currency)
                  .queryParam("businessDate", date)
                  .get(closings + "/context")
                  .then()
                  .log()
                  .ifValidationFails()
                  .statusCode(200)
                  .body("registerStatus", equalTo("OPEN"))
                  .extract()
                  .jsonPath();
          assertEquals((double) remaining, position.getDouble("expectedAmount"));
          int counted = alreadyReturned == 0 ? 9 : remaining;
          var closing = closingRequest(drawer, date, counted);
          for (int attempt = 0; attempt < 2; attempt++) {
            given(admin)
                .body(closing)
                .post(closings)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(200)
                .body("status", equalTo("COMPLETED"))
                .body("businessDate", equalTo(date))
                .body("differenceType", equalTo(alreadyReturned == 0 ? "SHORTAGE" : "BALANCED"));
          }
          assertEquals(
              String.valueOf(counted),
              querySingleValueInDefaultTenant(
                  "SELECT TRIM_SCALE(settled_cash_total) FROM m_cashier_reconciliation WHERE"
                      + " cashier_id="
                      + drawer.cashierId()));
          assertEquals(
              counted == 0 ? "0" : "1",
              querySingleValueInDefaultTenant(
                  "SELECT COUNT(*) FROM m_cashier_reconciliation r JOIN m_cashier_transactions ct"
                      + " ON ct.id=r.cashier_transaction_id WHERE r.cashier_id="
                      + drawer.cashierId()
                      + " AND ct.txn_date=r.business_date AND ct.txn_amount="
                      + counted));
          if (alreadyReturned == 0) {
            setBusinessDate(admin, date);
            double vaultInflows =
                given(admin)
                    .queryParam("custodianKey", "VAULT:" + drawer.officeId())
                    .queryParam("currencyCode", currency)
                    .queryParam("transactionType", "CASH")
                    .get(API + "/v2/base-teller/cash-inventory")
                    .then()
                    .statusCode(200)
                    .extract()
                    .jsonPath()
                    .getDouble("[0].accumulatedInflows");
            assertEquals((double) counted, vaultInflows);
            setBusinessDate(admin, nextDay);
          }
          if (alreadyReturned > 0) {
            assertEquals(
                "20",
                querySingleValueInDefaultTenant(
                    "SELECT TRIM_SCALE(SUM(CASE WHEN txn_type=101 THEN txn_amount ELSE -txn_amount"
                        + " END)) FROM m_cashier_transactions WHERE txn_type IN (101,102) AND"
                        + " cashier_id="
                        + drawer.cashierId()));
            disable(admin, drawer.officeId(), nextDay, 403);
            moveNativeCash(admin, drawer, nextDay, "settle", 20);
          }
          disable(admin, drawer.officeId(), nextDay, 200);
        });
  }

  @Test
  void settledNativeAllocationDoesNotBlockClosureAfterACompletedPluginClosing() {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String date = businessDate(admin);
    var drawer = createDrawer(admin, date);
    moveNativeCash(admin, drawer, date, "allocate", 10);
    moveNativeCash(admin, drawer, date, "settle", 10);
    provisionDrawer(admin, drawer, date);
    given(admin)
        .body(closingRequest(drawer, date, 9))
        .post(API + "/v2/base-teller/closings")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("status", equalTo("COMPLETED"))
        .body("differenceType", equalTo("SHORTAGE"));
    disable(admin, drawer.officeId(), date, 200);
  }

  @Test
  void backdatedNativeReturnLeavesOnlyUnreturnedCashForOverdueClosing() {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String firstDay = businessDate(admin);
    String secondDay = LocalDate.parse(firstDay).plusDays(1).toString();
    String thirdDay = LocalDate.parse(secondDay).plusDays(1).toString();
    var drawer = createDrawer(admin, firstDay);
    provisionDrawer(admin, drawer, firstDay);
    withBusinessDateEnabled(
        admin,
        () -> {
          setBusinessDate(admin, secondDay);
          provisionDrawer(admin, drawer, secondDay);
          // This $15 return uses $10 from day one and $5 from day two.
          moveNativeCash(admin, drawer, firstDay, "settle", 15);
          setBusinessDate(admin, thirdDay);
          moveNativeCash(admin, drawer, thirdDay, "allocate", 20);

          assertClosingPosition(admin, drawer, secondDay, 5, 5);
          given(admin)
              .body(closingRequest(drawer, secondDay, 5))
              .post(CLOSINGS)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("differenceType", equalTo("BALANCED"));
          assertEquals(
              "5",
              querySingleValueInDefaultTenant(
                  "SELECT TRIM_SCALE(ct.txn_amount) FROM m_cashier_reconciliation r JOIN"
                      + " m_cashier_transactions ct ON ct.id=r.cashier_transaction_id WHERE"
                      + " ct.txn_date=r.business_date AND r.cashier_id="
                      + drawer.cashierId()));
          assertClosingPosition(admin, drawer, thirdDay, 20, 0);
        });
  }

  @Test
  void nativeReturnOfEarlierCashDoesNotReduceCurrentDayClosingBalance() {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String firstDay = businessDate(admin);
    String secondDay = LocalDate.parse(firstDay).plusDays(1).toString();
    var drawer = createDrawer(admin, firstDay);
    provisionDrawer(admin, drawer, firstDay);
    withBusinessDateEnabled(
        admin,
        () -> {
          setBusinessDate(admin, secondDay);
          provisionDrawer(admin, drawer, secondDay);
          moveNativeCash(admin, drawer, secondDay, "settle", 10);

          assertClosingPosition(admin, drawer, firstDay, 0, 10);
          assertClosingPosition(admin, drawer, secondDay, 10, 0);
          assertEndOfDayPreviewIsBalanced(admin, drawer, secondDay);
          given(admin)
              .body(closingRequest(drawer, secondDay, 10))
              .post(CLOSINGS)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("differenceType", equalTo("BALANCED"));
          assertClosingPosition(admin, drawer, secondDay, 0, 10);
        });
  }

  @Test
  void currentDateOverageLeavesPriorDateCashUnsettled() {
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String firstDay = businessDate(admin);
    String secondDay = LocalDate.parse(firstDay).plusDays(1).toString();
    var drawer = createDrawer(admin, firstDay);
    provisionDrawer(admin, drawer, firstDay);
    withBusinessDateEnabled(
        admin,
        () -> {
          setBusinessDate(admin, secondDay);
          provisionDrawer(admin, drawer, secondDay);
          given(admin)
              .body(closingRequest(drawer, secondDay, 15))
              .post(CLOSINGS)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("differenceType", equalTo("OVERAGE"));
          assertClosingPosition(admin, drawer, firstDay, 10, 0);
          assertClosingPosition(admin, drawer, secondDay, 0, 10);
          assertEquals(
              "10",
              querySingleValueInDefaultTenant(
                  "SELECT TRIM_SCALE(settled_cash_total) FROM m_cashier_reconciliation WHERE"
                      + " cashier_id="
                      + drawer.cashierId()));
        });
  }

  private static void assertEndOfDayPreviewIsBalanced(
      RequestSpecification admin, Drawer drawer, String date) {
    String endOfDay = API + "/v2/base-teller/end-of-day-closing";
    List<String> currencies =
        given(admin)
            .get(endOfDay + "/context")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("currencies.currencyCode");
    var declarations =
        currencies.stream()
            .map(
                code ->
                    Map.of(
                        "currencyCode",
                        code,
                        "vouchers",
                        0,
                        "checks",
                        List.of(),
                        "denominations",
                        code.equals(currency)
                            ? List.of(
                                Map.of("denominationId", denominationIdentifier, "quantity", 10))
                            : List.of()))
            .toList();
    var response =
        given(admin)
            .body(
                Map.of(
                    "cashierId",
                    drawer.cashierId(),
                    "businessDate",
                    date,
                    "idempotencyKey",
                    "mx743-eod-" + drawer.cashierId(),
                    "currencies",
                    declarations))
            .post(endOfDay + "/preview")
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .jsonPath();
    String drawerCurrency = "balancesByCurrency.find { it.currencyCode == '" + currency + "' }";
    assertEquals(10.0, response.getDouble(drawerCurrency + ".expectedCash"));
    assertEquals("BALANCED", response.getString(drawerCurrency + ".reconciliationStatus"));
  }

  private static void assertClosingPosition(
      RequestSpecification admin, Drawer drawer, String date, int expected, int settled) {
    var position =
        given(admin)
            .queryParam("cashierId", drawer.cashierId())
            .queryParam("currencyCode", currency)
            .queryParam("businessDate", date)
            .get(CLOSINGS + "/context")
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .jsonPath();
    assertEquals((double) expected, position.getDouble("expectedAmount"));
    assertEquals((double) settled, position.getDouble("previousSettlements"));
  }

  private interface TestCleanup extends AutoCloseable {
    @Override
    void close();
  }

  private static void withBusinessDateEnabled(RequestSpecification admin, Runnable scenario) {
    String configuration =
        API
            + "/v1/configurations/"
            + querySingleValueInDefaultTenant(
                "SELECT id FROM c_configuration WHERE name='enable-business-date'");
    Boolean enabled =
        given(admin).get(configuration).then().statusCode(200).extract().path("enabled");
    String storedDates =
        querySingleValueInDefaultTenant(
            """
            SELECT COALESCE(json_agg(d), '[]'::json) FROM m_business_date d
            WHERE type IN ('BUSINESS_DATE', 'COB_DATE')
            """);
    try (TestCleanup restoreFlag =
            () ->
                given(admin)
                    .body(Map.of("enabled", enabled))
                    .put(configuration)
                    .then()
                    .statusCode(200);
        TestCleanup restoreDates =
            () ->
                executeSqlInDefaultTenant(
                    """
                    DELETE FROM m_business_date WHERE type IN ('BUSINESS_DATE', 'COB_DATE');
                    INSERT INTO m_business_date
                    SELECT * FROM json_populate_recordset(NULL::m_business_date, %s::json);
                    """,
                    storedDates)) {
      given(admin).body(Map.of("enabled", true)).put(configuration).then().statusCode(200);
      scenario.run();
    }
  }

  private static void moveNativeCash(
      RequestSpecification admin, Drawer drawer, String date, String command, int amount) {
    var movement =
        Map.of(
            "txnAmount",
            amount,
            "txnNote",
            "MX743 native " + command,
            "currencyCode",
            currency,
            "txnDate",
            date,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en");
    given(admin)
        .body(movement)
        .post(
            API
                + "/v1/tellers/"
                + drawer.tellerId()
                + "/cashiers/"
                + drawer.cashierId()
                + "/"
                + command)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);
  }

  private static Map<String, Object> closingRequest(Drawer drawer, String date, int cash) {
    return Map.of(
        "idempotencyKey",
        "mx743-close-" + drawer.officeId(),
        "cashierId",
        drawer.cashierId(),
        "currencyCode",
        currency,
        "businessDate",
        date,
        "denominations",
        cash == 0
            ? List.of()
            : List.of(
                Map.of("denominationId", denominationIdentifier, "value", 1, "quantity", cash)),
        "checkIds",
        List.of());
  }

  private static void provisionDrawer(RequestSpecification admin, Drawer drawer, String date) {
    for (String operation : List.of("SAFE_VAULT_OPENING", "HEAD_CASHIER_ALLOCATION")) {
      var body =
          new java.util.HashMap<String, Object>(
              Map.of(
                  "idempotencyKey",
                  "mx743-" + UUID.randomUUID(),
                  "operationType",
                  operation,
                  "officeId",
                  drawer.officeId(),
                  "businessDate",
                  date,
                  "currencyCode",
                  currency,
                  "amount",
                  10,
                  "denominations",
                  List.of(Map.of("denominationId", denominationIdentifier, "quantity", 10))));
      if (operation.equals("HEAD_CASHIER_ALLOCATION")) {
        body.put("destinationCashierId", drawer.cashierId());
      }
      given(admin).body(body).post(PATH).then().log().ifValidationFails().statusCode(200);
    }
  }

  private static String businessDate(RequestSpecification admin) {
    return given(admin)
        .queryParam("officeId", 1)
        .get(PATH + "/context")
        .then()
        .statusCode(200)
        .extract()
        .path("businessDate");
  }

  private static void setBusinessDate(RequestSpecification admin, String date) {
    given(admin)
        .body(
            Map.of(
                "type", "BUSINESS_DATE", "date", date, "dateFormat", "yyyy-MM-dd", "locale", "en"))
        .post(API + "/v1/businessdate")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);
  }

  private static io.restassured.response.ValidatableResponse disable(
      RequestSpecification admin, long office, String date, int status) {
    return given(admin)
        .queryParam("command", "disable")
        .body(
            Map.of(
                "reason",
                "Seasonal closure",
                "effectiveFrom",
                date,
                "locale",
                "en",
                "dateFormat",
                "yyyy-MM-dd"))
        .post(API + "/v2/offices/" + office)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(status);
  }

  private record Drawer(long officeId, long tellerId, long cashierId) {}

  private static Drawer createDrawer(RequestSpecification admin, String date) {
    String name = "MX743 " + UUID.randomUUID();
    Number id =
        given(admin)
            .body(
                Map.of(
                    "name",
                    name,
                    "parentId",
                    1,
                    "openingDate",
                    "2020-01-01",
                    "dateFormat",
                    "yyyy-MM-dd",
                    "locale",
                    "en"))
            .post(API + "/v1/offices")
            .then()
            .statusCode(200)
            .extract()
            .path("resourceId");
    long office = id.longValue();
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_staff(is_loan_officer,office_id,firstname,lastname,display_name,is_active)
        VALUES(false,%s,'MX743','Cashier',%s,true);
        INSERT INTO m_tellers(office_id,name,description,state)
        VALUES(%s,%s,'MX743 cash drawer',300);
        INSERT INTO m_cashiers(staff_id,teller_id,description,full_day,start_date,end_date)
        SELECT s.id,t.id,'MX743 cashier',true,%s,%s
        FROM m_staff s JOIN m_tellers t ON t.office_id=s.office_id WHERE t.office_id=%s;
        """,
        office,
        name,
        office,
        name,
        LocalDate.parse(date).minusDays(30),
        LocalDate.parse(date).plusDays(30),
        office);
    long teller =
        Long.parseLong(
            querySingleValueInDefaultTenant("SELECT id FROM m_tellers WHERE office_id=" + office));
    long cashier =
        Long.parseLong(
            querySingleValueInDefaultTenant("SELECT id FROM m_cashiers WHERE teller_id=" + teller));
    return new Drawer(office, teller, cashier);
  }

  @Test
  void disabledBranchRejectsNewCashAllocationAndStillServesReceipts() {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_office(id,parent_id,hierarchy,name,opening_date)
        VALUES(90743,1,'.1.90743.','MX-743 Allocations Branch',DATE '2020-01-01');
        INSERT INTO m_staff(is_loan_officer,office_id,firstname,lastname,display_name,is_active)
        VALUES(false,90743,'MX-743','Cashier','MX-743 Cashier',true);
        INSERT INTO m_tellers(office_id,name,description,state)
        VALUES(90743,'MX-743 Window','Cash inventory fixture',300);
        INSERT INTO m_cashiers(staff_id,teller_id,description,full_day)
        SELECT s.id,t.id,'MX-743 cashier',true FROM m_staff s,m_tellers t
        WHERE s.display_name='MX-743 Cashier' AND t.name='MX-743 Window';
        """);
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String date =
        given(admin)
            .queryParam("officeId", 90743)
            .get(PATH + "/context")
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .path("businessDate");
    String allocationBody =
        """
        {"idempotencyKey":"%s","operationType":"SAFE_VAULT_OPENING",
         "officeId":90743,"businessDate":"%s","currencyCode":"%s","amount":1,
         "denominations":[{"denominationId":"%s","quantity":1}]}
        """;
    Number existingId =
        given(admin)
            .body(
                allocationBody.formatted(
                    "mx743-active-allocation", date, currency, denominationIdentifier))
            .post(PATH)
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .path("id");
    given(admin)
        .queryParam("command", "disable")
        .body(
            """
            {"reason":"Seasonal closure","effectiveFrom":"%s","locale":"en","dateFormat":"yyyy-MM-dd"}
            """
                .formatted(date))
        .post(SavingsTestUtils.CONTEXT_PATH + "/api/v2/offices/90743")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);

    given(admin)
        .body(
            allocationBody.formatted(
                "mx743-disabled-allocation", date, currency, denominationIdentifier))
        .post(PATH)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.disabled"));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_cash_allocation WHERE"
                + " idempotency_key='mx743-disabled-allocation'"));
    given(admin)
        .get(PATH + "/" + existingId)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("id", equalTo(existingId.intValue()));
    String cashierId =
        querySingleValueInDefaultTenant(
            "SELECT c.id FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id WHERE"
                + " t.office_id=90743");
    String tellerId =
        querySingleValueInDefaultTenant("SELECT id FROM m_tellers WHERE office_id=90743");
    String nativeDrawer =
        SavingsTestUtils.CONTEXT_PATH + "/api/v1/tellers/" + tellerId + "/cashiers/" + cashierId;
    String journalBefore =
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM acc_gl_journal_entry WHERE office_id=90743");
    for (String command : java.util.List.of("allocate", "settle")) {
      given(admin)
          .body(
              """
              {"txnAmount":1,"txnNote":"MX743 native movement","currencyCode":"%s",
               "txnDate":"%s","dateFormat":"yyyy-MM-dd","locale":"en"}
              """
                  .formatted(currency, date))
          .post(nativeDrawer + "/" + command)
          .then()
          .log()
          .ifValidationFails()
          .statusCode(403)
          .body("userMessageGlobalisationCode", equalTo("error.msg.office.disabled"));
    }
    assertEquals(
        journalBefore,
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM acc_gl_journal_entry WHERE office_id=90743"));
    given(admin)
        .body(
            """
            {"idempotencyKey":"mx743-disabled-drawer","operationType":"HEAD_CASHIER_ALLOCATION",
             "officeId":90743,"destinationCashierId":%s,"businessDate":"%s","currencyCode":"%s",
             "amount":1,"denominations":[{"denominationId":"%s","quantity":1}]}
            """
                .formatted(cashierId, date, currency, denominationIdentifier))
        .post(PATH)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.disabled"));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_cashier_transactions WHERE cashier_id=" + cashierId));
    given(admin)
        .body(
            """
            {"idempotencyKey":"mx743-disabled-exchange","cashierId":%s,"currencyCode":"%s",
             "receivedDenominations":[{"denominationId":"%s","quantity":1}],
             "deliveredDenominations":[{"denominationId":"%s","quantity":1}]}
            """
                .formatted(cashierId, currency, denominationIdentifier, denominationIdentifier))
        .post(SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/cash-exchanges")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.disabled"));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_cash_exchange WHERE"
                + " idempotency_key='mx743-disabled-exchange'"));
    String reference =
        querySingleValueInDefaultTenant(
            "SELECT receipt_number FROM m_cash_allocation WHERE id=" + existingId);
    given(admin)
        .queryParam("custodianKey", "VAULT:90743")
        .queryParam("currencyCode", currency)
        .queryParam("transactionType", "CASH")
        .get(SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/cash-inventory")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("[0].custodianKey", equalTo("VAULT:90743"));
    given(admin)
        .queryParam("reference", reference)
        .queryParam("fromDate", date)
        .queryParam("toDate", date)
        .get(SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/transaction-history")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("items[0].reference", equalTo(reference));
  }

  @Test
  void safeOpeningPostsAccountingOnceAndReturnsImmutableReceipt() {
    final String businessDate =
        given(
                SavingsTestUtils.requestSpecWithAuth(
                    getFineractPort(), AUTHORIZED_USERNAME, "password"))
            .queryParam("officeId", 1)
            .queryParam("currencyCode", currency)
            .when()
            .get(PATH + "/context")
            .then()
            .statusCode(200)
            .extract()
            .path("businessDate");
    final String body =
        """
        {
          "idempotencyKey":"web1221-safe-opening",
          "operationType":"SAFE_VAULT_OPENING",
          "officeId":1,
          "businessDate":"%s",
          "currencyCode":"%s",
          "amount":20,
          "denominations":[{"denominationId":"%s","quantity":20}]
        }
        """
            .formatted(businessDate, currency, denominationIdentifier);

    final Number allocationId =
        given(
                SavingsTestUtils.requestSpecWithAuth(
                    getFineractPort(), AUTHORIZED_USERNAME, "password"))
            .contentType(ContentType.JSON)
            .body(body)
            .when()
            .post(PATH)
            .then()
            .statusCode(200)
            .body("operationType", equalTo("SAFE_VAULT_OPENING"))
            .body("status", equalTo("COMPLETED"))
            .body("totalAmount", equalTo(20.0F))
            .body("accountingTransactionId", notNullValue())
            .body("denominations[0].subtotal", equalTo(20.0F))
            .extract()
            .path("id");

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post(PATH)
        .then()
        .statusCode(200)
        .body("id", equalTo(allocationId.intValue()));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .when()
        .get(PATH + "/" + allocationId + "/receipt")
        .then()
        .statusCode(200)
        .body("id", equalTo(allocationId.intValue()))
        .body("completedOn", notNullValue());

    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(DISTINCT accounting_transaction_id) FROM m_cash_allocation"
                + " WHERE idempotency_key='web1221-safe-opening'"));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM acc_gl_journal_entry j"
                + " JOIN m_cash_allocation a ON a.accounting_transaction_id=j.transaction_id"
                + " WHERE a.idempotency_key='web1221-safe-opening'"));

    final String headCashierId =
        querySingleValueInDefaultTenant(
            "SELECT c.id FROM m_cashiers c JOIN m_staff s ON s.id=c.staff_id"
                + " WHERE s.display_name='WEB-1221 Head Cashier'");
    final String operationalCashierId =
        querySingleValueInDefaultTenant(
            "SELECT c.id FROM m_cashiers c JOIN m_staff s ON s.id=c.staff_id"
                + " WHERE s.display_name='WEB-1221 Operational Teller'");
    final String headBody =
        allocationBody(
            "web1221-head-opening",
            "HEAD_CASHIER_ALLOCATION",
            null,
            headCashierId,
            businessDate,
            "12",
            12);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(headBody)
        .when()
        .post(PATH)
        .then()
        .statusCode(200)
        .body("sourceBalanceBefore", equalTo(20.0F))
        .body("sourceBalanceAfter", equalTo(8.0F))
        .body("destinationBalanceAfter", equalTo(12.0F))
        .body("destinationCashierTransactionId", notNullValue());

    final String tellerBody =
        allocationBody(
            "web1221-teller-opening",
            "OPERATIONAL_TELLER_ALLOCATION",
            headCashierId,
            operationalCashierId,
            businessDate,
            "5",
            5);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(tellerBody)
        .when()
        .post(PATH)
        .then()
        .statusCode(200)
        .body("sourceBalanceBefore", equalTo(12.0F))
        .body("sourceBalanceAfter", equalTo(7.0F))
        .body("destinationBalanceAfter", equalTo(5.0F))
        .body("sourceCashierTransactionId", notNullValue())
        .body("destinationCashierTransactionId", notNullValue());

    assertEquals(
        "7.000000",
        querySingleValueInDefaultTenant(
            "SELECT (SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount"
                + " WHEN txn_type IN (102,104) THEN -txn_amount ELSE 0 END))::decimal(19,6)"
                + " FROM m_cashier_transactions WHERE currency_code="
                + sqlLiteral(currency)
                + " AND cashier_id="
                + headCashierId));
    assertEquals(
        "5.000000",
        querySingleValueInDefaultTenant(
            "SELECT (SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount"
                + " WHEN txn_type IN (102,104) THEN -txn_amount ELSE 0 END))::decimal(19,6)"
                + " FROM m_cashier_transactions WHERE currency_code="
                + sqlLiteral(currency)
                + " AND cashier_id="
                + operationalCashierId));
  }

  /**
   * WEB-1511: an enabled currency with an empty catalog cannot be opened; once an administrator
   * registers approved denominations through the catalog API, the unchanged allocation workflow
   * opens the vault and provisions both drawers with them.
   */
  @Test
  void catalogRegisteredDenominationsEnableOpeningAndProvisioning() {
    final String code =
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
        code);
    try {
      final String businessDate =
          given(authorized())
              .queryParam("officeId", 1)
              .queryParam("currencyCode", code)
              .when()
              .get(PATH + "/context")
              .then()
              .statusCode(200)
              .body("currencies[0].code", equalTo(code))
              .body("currencies[0].denominations", empty())
              .extract()
              .path("businessDate");
      final String opening =
          multiDenominationBody(
              "web1511-safe-opening",
              "SAFE_VAULT_OPENING",
              null,
              null,
              businessDate,
              code,
              "200.50",
              "WEB1511-B100",
              2,
              "WEB1511-C010",
              5);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(opening)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.denomination.unsupported"));
      // A teller who can open drawers still cannot configure the catalog.
      given(authorized())
          .contentType(ContentType.JSON)
          .body(denomination("WEB1511-B100", code, "100", "BANKNOTE"))
          .when()
          .post(CATALOG)
          .then()
          .statusCode(403);

      given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
          .contentType(ContentType.JSON)
          .body(denomination("WEB1511-B100", code, "100", "BANKNOTE"))
          .when()
          .post(CATALOG)
          .then()
          .statusCode(200);
      given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
          .contentType(ContentType.JSON)
          .body(denomination("WEB1511-C010", code, "0.10", "COIN"))
          .when()
          .post(CATALOG)
          .then()
          .statusCode(200);

      given(authorized())
          .queryParam("officeId", 1)
          .queryParam("currencyCode", code)
          .when()
          .get(PATH + "/context")
          .then()
          .statusCode(200)
          .body("currencies[0].denominations.identifier", contains("WEB1511-B100", "WEB1511-C010"))
          .body("currencies[0].denominations.type", contains("BANKNOTE", "COIN"));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(opening)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(200)
          .body("authoritativeTotal", equalTo(200.5F))
          .body("denominations.subtotal", contains(200.0F, 0.5F));

      final Number safeId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(opening)
              .when()
              .post(PATH)
              .then()
              .statusCode(200)
              .body("status", equalTo("COMPLETED"))
              .body("totalAmount", equalTo(200.5F))
              .body("accountingTransactionId", notNullValue())
              .extract()
              .path("id");

      final String headCashierId = cashierId("WEB-1221 Head Cashier");
      final String tellerCashierId = cashierId("WEB-1221 Operational Teller");
      given(authorized())
          .contentType(ContentType.JSON)
          .body(
              multiDenominationBody(
                  "web1511-head-opening",
                  "HEAD_CASHIER_ALLOCATION",
                  null,
                  headCashierId,
                  businessDate,
                  code,
                  "100.50",
                  "WEB1511-B100",
                  1,
                  "WEB1511-C010",
                  5))
          .when()
          .post(PATH)
          .then()
          .statusCode(200)
          .body("sourceBalanceBefore", equalTo(200.5F))
          .body("sourceBalanceAfter", equalTo(100.0F))
          .body("destinationBalanceAfter", equalTo(100.5F));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(
              multiDenominationBody(
                  "web1511-teller-opening",
                  "OPERATIONAL_TELLER_ALLOCATION",
                  headCashierId,
                  tellerCashierId,
                  businessDate,
                  code,
                  "0.30",
                  "WEB1511-B100",
                  0,
                  "WEB1511-C010",
                  3))
          .when()
          .post(PATH)
          .then()
          .statusCode(200)
          .body("sourceBalanceAfter", equalTo(100.2F))
          .body("destinationBalanceAfter", equalTo(0.3F));

      // The receipt keeps its own denomination snapshot of the registered catalog values.
      given(authorized())
          .when()
          .get(PATH + "/" + safeId + "/receipt")
          .then()
          .statusCode(200)
          .body("currencyCode", equalTo(code))
          .body("denominations.identifier", contains("WEB1511-B100", "WEB1511-C010"))
          .body("denominations.quantity", contains(2, 5))
          .body("denominations.subtotal", contains(200.0F, 0.5F));
      assertEquals(
          "0.300000",
          querySingleValueInDefaultTenant(
              "SELECT (SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount"
                  + " WHEN txn_type IN (102,104) THEN -txn_amount ELSE 0 END))::decimal(19,6)"
                  + " FROM m_cashier_transactions WHERE currency_code="
                  + sqlLiteral(code)
                  + " AND cashier_id="
                  + tellerCashierId));
    } finally {
      executeSqlInDefaultTenant("DELETE FROM m_organisation_currency WHERE code=%s;", code);
    }
  }

  private static RequestSpecification authorized() {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password");
  }

  private static String cashierId(final String staffName) {
    return querySingleValueInDefaultTenant(
        "SELECT c.id FROM m_cashiers c JOIN m_staff s ON s.id=c.staff_id WHERE s.display_name="
            + sqlLiteral(staffName));
  }

  private static String denomination(
      final String identifier, final String code, final String value, final String type) {
    return "{\"identifier\":\"%s\",\"currencyCode\":\"%s\",\"value\":%s,\"denominationType\":\"%s\"}"
        .formatted(identifier, code, value, type);
  }

  private static String multiDenominationBody(
      final String key,
      final String operation,
      final String sourceCashierId,
      final String destinationCashierId,
      final String businessDate,
      final String code,
      final String amount,
      final String firstIdentifier,
      final long firstQuantity,
      final String secondIdentifier,
      final long secondQuantity) {
    return ("{\"idempotencyKey\":\"%s\",\"operationType\":\"%s\",\"officeId\":1%s%s,"
            + "\"businessDate\":\"%s\",\"currencyCode\":\"%s\",\"amount\":%s,\"denominations\":["
            + "{\"denominationId\":\"%s\",\"quantity\":%d},"
            + "{\"denominationId\":\"%s\",\"quantity\":%d}]}")
        .formatted(
            key,
            operation,
            sourceCashierId == null ? "" : ",\"sourceCashierId\":" + sourceCashierId,
            destinationCashierId == null ? "" : ",\"destinationCashierId\":" + destinationCashierId,
            businessDate,
            code,
            amount,
            firstIdentifier,
            firstQuantity,
            secondIdentifier,
            secondQuantity);
  }

  private static String allocationBody(
      final String key,
      final String operation,
      final String sourceCashierId,
      final String destinationCashierId,
      final String businessDate,
      final String amount,
      final long quantity) {
    final String source = sourceCashierId == null ? "" : ",\"sourceCashierId\":" + sourceCashierId;
    return "{\"idempotencyKey\":\""
        + key
        + "\",\"operationType\":\""
        + operation
        + "\",\"officeId\":1"
        + source
        + ",\"destinationCashierId\":"
        + destinationCashierId
        + ",\"businessDate\":\""
        + businessDate
        + "\",\"currencyCode\":\""
        + currency
        + "\",\"amount\":"
        + amount
        + ",\"denominations\":[{\"denominationId\":\""
        + denominationIdentifier
        + "\",\"quantity\":"
        + quantity
        + "}]}";
  }
}
