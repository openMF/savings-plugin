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
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CashAllocationsApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/cash-allocations";
  private static final String REQUESTS = PATH + "/signature-requests";
  private static final String AUTHORIZED_USERNAME = "web1221-read-allocation";
  private static final String RESTRICTED_USERNAME = "web1221-no-allocation";
  private static final String CATALOG =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/denominations";
  private static final String VAULT_LIMITS =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/vault-limits";
  private static final String STANDARD_FUNDS =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/vault-standard-funds";
  private static final String FUNDING_SOURCES =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/vault-funding-sources";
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
        .body("opening", equalTo(true))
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

    // WEB-1747: a supplied drawer can be topped up the same day; the vault opens only once.
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(
            allocationBody(
                "web1747-head-top-up",
                "HEAD_CASHIER_ALLOCATION",
                null,
                headCashierId,
                businessDate,
                "3",
                3))
        .when()
        .post(PATH)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("opening", equalTo(false))
        .body("sourceBalanceBefore", equalTo(8.0F))
        .body("sourceBalanceAfter", equalTo(5.0F))
        .body("destinationBalanceBefore", equalTo(7.0F))
        .body("destinationBalanceAfter", equalTo(10.0F));
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(
            allocationBody(
                "web1747-teller-top-up",
                "OPERATIONAL_TELLER_ALLOCATION",
                headCashierId,
                operationalCashierId,
                businessDate,
                "1",
                1))
        .when()
        .post(PATH)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("opening", equalTo(false))
        .body("sourceBalanceAfter", equalTo(9.0F))
        .body("destinationBalanceAfter", equalTo(6.0F));
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .contentType(ContentType.JSON)
        .body(body.replace("web1221-safe-opening", "web1747-second-safe-opening"))
        .when()
        .post(PATH)
        .then()
        .statusCode(403)
        .body(
            "errors[0].userMessageGlobalisationCode",
            equalTo("error.msg.base.teller.cash.allocation.drawer.already.opened"));

    // WEB-1747: the context reports the day state the redesigned screen shows.
    final String head = "cashiers.find { it.cashierId == " + headCashierId + " }.";
    final String operational = "cashiers.find { it.cashierId == " + operationalCashierId + " }.";
    final String vaultPieces =
        "vaultHoldings.find { it.denominationId == '" + denominationIdentifier + "' }.quantity";
    final String headPieces =
        head + "holdings.find { it.denominationId == '" + denominationIdentifier + "' }.quantity";
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), AUTHORIZED_USERNAME, "password"))
        .queryParam("officeId", 1)
        .queryParam("currencyCode", currency)
        .when()
        .get(PATH + "/context")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200)
        .body("vaultOpenedToday", equalTo(true))
        .body(vaultPieces, equalTo(5))
        .body("unassignedTellers", notNullValue())
        .body(head + "headCashierSource", equalTo(true))
        .body(head + "dayStatus", equalTo("SUPPLIED"))
        .body(head + "suppliedAmount", equalTo(15.0F))
        .body(headPieces, equalTo(9))
        .body(operational + "headCashierSource", equalTo(false))
        .body(operational + "dayStatus", equalTo("SUPPLIED"))
        .body(operational + "suppliedAmount", equalTo(6.0F))
        .body(operational + "holdings", nullValue());

    assertEquals(
        "9.000000",
        querySingleValueInDefaultTenant(
            "SELECT (SUM(CASE WHEN txn_type IN (101,103) THEN txn_amount"
                + " WHEN txn_type IN (102,104) THEN -txn_amount ELSE 0 END))::decimal(19,6)"
                + " FROM m_cashier_transactions WHERE currency_code="
                + sqlLiteral(currency)
                + " AND cashier_id="
                + headCashierId));
    assertEquals(
        "6.000000",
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

  /**
   * WEB-1747: an administrator sets the vault limit of an office and currency, tellers see it in
   * the context, an opening above it is rejected, one within it records the limit on its receipt,
   * and removing the limit lifts it. Tellers cannot read or change limits.
   */
  @Test
  void vaultLimitIsSetByAdministratorsAndCheckedOnOpening() {
    final String code =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE decimal_places=2 AND code NOT IN (SELECT code FROM"
                + " m_organisation_currency) AND code NOT IN (SELECT currency_code FROM"
                + " m_service_payment_denomination) ORDER BY code LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_organisation_currency
          (code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code)
        SELECT code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code
        FROM m_currency WHERE code=%s;
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('WEB1747-C1',%s,1,'COIN',true);
        """,
        code,
        code);
    final String limitPath = VAULT_LIMITS + "/1/" + code;
    try {
      given(authorized())
          .contentType(ContentType.JSON)
          .body("{\"limitAmount\":50}")
          .when()
          .put(limitPath)
          .then()
          .statusCode(403);
      given(authorized()).queryParam("officeId", 1).when().get(VAULT_LIMITS).then().statusCode(403);

      final List<String> invalid =
          given(admin())
              .contentType(ContentType.JSON)
              .body("{\"limitAmount\":0.001}")
              .when()
              .put(limitPath)
              .then()
              .statusCode(400)
              .extract()
              .jsonPath()
              .getList("errors.userMessageGlobalisationCode", String.class);
      assertEquals(List.of("validation.msg.baseTeller.vaultLimit.limitAmount.precision.invalid"), invalid);
      given(admin())
          .contentType(ContentType.JSON)
          .body("{\"limitAmount\":50}")
          .when()
          .put(VAULT_LIMITS + "/999999/" + code)
          .then()
          .statusCode(404);

      given(admin())
          .contentType(ContentType.JSON)
          .body("{\"limitAmount\":40}")
          .when()
          .put(limitPath)
          .then()
          .statusCode(200);
      given(admin())
          .contentType(ContentType.JSON)
          .body("{\"limitAmount\":50}")
          .when()
          .put(limitPath)
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200)
          .body("officeId", equalTo(1))
          .body("currencyCode", equalTo(code))
          .body("limitAmount", equalTo(50.0F))
          .body("updatedOnUtc", notNullValue());
      given(admin())
          .queryParam("officeId", 1)
          .queryParam("currencyCode", code)
          .when()
          .get(VAULT_LIMITS)
          .then()
          .statusCode(200)
          .body("limitAmount", contains(50.0F));

      final String businessDate =
          given(authorized())
              .queryParam("officeId", 1)
              .queryParam("currencyCode", code)
              .when()
              .get(PATH + "/context")
              .then()
              .statusCode(200)
              .body("vaultLimit", equalTo(50.0F))
              .extract()
              .path("businessDate");
      final String overLimit =
          openingBody("web1747-limit-over", businessDate, code, "WEB1747-C1", 60);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(overLimit)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.vault.limit.exceeded"));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(overLimit)
          .when()
          .post(PATH)
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.vault.limit.exceeded"));

      final String withinLimit =
          openingBody("web1747-limit-within", businessDate, code, "WEB1747-C1", 50);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(withinLimit)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(200)
          .body("vaultLimit", equalTo(50.0F));
      final Number openingId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(withinLimit)
              .when()
              .post(PATH)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("vaultLimit", equalTo(50.0F))
              .body("opening", equalTo(true))
              .extract()
              .path("id");

      // A later change applies to later openings: today's receipt keeps the limit it was checked
      // against.
      given(admin()).when().delete(limitPath).then().statusCode(204);
      given(admin()).when().delete(limitPath).then().statusCode(404);
      given(authorized())
          .when()
          .get(PATH + "/" + openingId + "/receipt")
          .then()
          .statusCode(200)
          .body("vaultLimit", equalTo(50.0F));
      given(authorized())
          .queryParam("officeId", 1)
          .queryParam("currencyCode", code)
          .when()
          .get(PATH + "/context")
          .then()
          .statusCode(200)
          .body("vaultLimit", nullValue());
    } finally {
      executeSqlInDefaultTenant(
          "DELETE FROM m_cash_allocation_vault_limit WHERE currency_code=%s;"
              + " DELETE FROM m_organisation_currency WHERE code=%s;",
          code,
          code);
    }
  }

  /**
   * WEB-1747: an administrator sets the standard fund and a funding source; tellers get both in the
   * context, and a vault opening funded from the source credits the source's GL account instead of
   * the opening balances contra. Tellers cannot change either setting, and only an opening may name
   * a source.
   */
  @Test
  void standardFundAndFundingSourceShapeTheVaultOpening() {
    final String code =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE decimal_places=2 AND code NOT IN (SELECT code FROM"
                + " m_organisation_currency) AND code NOT IN (SELECT currency_code FROM"
                + " m_service_payment_denomination) ORDER BY code LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_organisation_currency
          (code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code)
        SELECT code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code
        FROM m_currency WHERE code=%s;
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('WEB1747-F100',%s,100,'BANKNOTE',true),('WEB1747-F1',%s,1,'COIN',true);
        INSERT INTO acc_gl_account
          (name,gl_code,disabled,manual_journal_entries_allowed,account_usage,classification_enum)
        VALUES ('WEB-1747 Bank Funding','WEB1747-BANK',false,true,1,1)
        ON CONFLICT (gl_code) DO NOTHING;
        """,
        code,
        code,
        code);
    final String bankAccount =
        querySingleValueInDefaultTenant(
            "SELECT id FROM acc_gl_account WHERE gl_code='WEB1747-BANK'");
    final String fundPath = STANDARD_FUNDS + "/1/" + code;
    final String fund =
        "{\"denominations\":[{\"denominationId\":\"WEB1747-F100\",\"quantity\":2},"
            + "{\"denominationId\":\"WEB1747-F1\",\"quantity\":5}]}";
    final String source =
        "{\"name\":\"WEB-1747 Fondeo inicial del banco\",\"glAccountId\":" + bankAccount + "}";
    try {
      given(authorized()).contentType(ContentType.JSON).body(fund).when().put(fundPath).then().statusCode(403);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(source)
          .when()
          .post(FUNDING_SOURCES)
          .then()
          .statusCode(403);
      given(authorized()).when().get(FUNDING_SOURCES).then().statusCode(403);

      given(admin())
          .contentType(ContentType.JSON)
          .body(fund)
          .when()
          .put(fundPath)
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200)
          .body("amount", equalTo(205.0F))
          .body("usable", equalTo(true));
      final Number sourceId =
          given(admin())
              .contentType(ContentType.JSON)
              .body(source)
              .when()
              .post(FUNDING_SOURCES)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("glCode", equalTo("WEB1747-BANK"))
              .body("active", equalTo(true))
              .extract()
              .path("id");

      final String businessDate =
          given(authorized())
              .queryParam("officeId", 1)
              .queryParam("currencyCode", code)
              .when()
              .get(PATH + "/context")
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("standardFund.amount", equalTo(205.0F))
              .body("standardFund.denominations.denominationId", contains("WEB1747-F100", "WEB1747-F1"))
              .body("standardFund.denominations.quantity", contains(2, 5))
              .body("fundingSources.id", hasItem(sourceId.intValue()))
              .extract()
              .path("businessDate");

      final String funded =
          openingBody("web1747-funded-opening", businessDate, code, "WEB1747-F1", 205)
              .replace("}]}", "}],\"fundingSourceId\":" + sourceId + "}");
      given(authorized())
          .contentType(ContentType.JSON)
          .body(funded.replace("\"fundingSourceId\":" + sourceId, "\"fundingSourceId\":999999"))
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.funding.source.invalid"));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(
              funded
                  .replace("SAFE_VAULT_OPENING", "HEAD_CASHIER_ALLOCATION")
                  .replace("\"officeId\":1", "\"officeId\":1,\"destinationCashierId\":1"))
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.funding.source.not.allowed"));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(funded)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(200)
          .body("source", equalTo("WEB-1747 Fondeo inicial del banco"))
          .body("fundingSourceId", equalTo(sourceId.intValue()));
      final String transactionId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(funded)
              .when()
              .post(PATH)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("source", equalTo("WEB-1747 Fondeo inicial del banco"))
              .body("fundingSourceId", equalTo(sourceId.intValue()))
              .body("fundingGlAccountId", equalTo(Integer.parseInt(bankAccount)))
              .extract()
              .path("accountingTransactionId");
      // Fineract journal entry types: 1 credit, 2 debit.
      assertEquals(
          bankAccount,
          querySingleValueInDefaultTenant(
              "SELECT account_id FROM acc_gl_journal_entry WHERE type_enum=1 AND transaction_id="
                  + sqlLiteral(transactionId)));
      assertEquals(
          "205.000000",
          querySingleValueInDefaultTenant(
              "SELECT amount::decimal(19,6) FROM acc_gl_journal_entry WHERE type_enum=1"
                  + " AND transaction_id="
                  + sqlLiteral(transactionId)));

      // Deactivating the source stops offering it; the opening keeps what it used.
      given(admin())
          .contentType(ContentType.JSON)
          .body("{\"active\":false}")
          .when()
          .put(FUNDING_SOURCES + "/" + sourceId)
          .then()
          .statusCode(200)
          .body("active", equalTo(false));
      given(authorized())
          .queryParam("officeId", 1)
          .queryParam("currencyCode", code)
          .when()
          .get(PATH + "/context")
          .then()
          .statusCode(200)
          .body("fundingSources.id", not(hasItem(sourceId.intValue())));
    } finally {
      executeSqlInDefaultTenant(
          "DELETE FROM m_cash_allocation_standard_fund_denomination WHERE standard_fund_id IN"
              + " (SELECT id FROM m_cash_allocation_standard_fund WHERE currency_code=%s);"
              + " DELETE FROM m_cash_allocation_standard_fund WHERE currency_code=%s;"
              + " DELETE FROM m_organisation_currency WHERE code=%s;",
          code,
          code,
          code);
    }
  }

  /**
   * WEB-1747: with dual control enabled, a vault opening needs the second custodian's signature and
   * a head cashier supply the receiving cashier's. Each signs from their own session, the signature
   * covers only the exact request, and the receipt names both people.
   */
  @Test
  void dualControlRequiresTheSecondPersonsSignature() {
    final String code =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE decimal_places=2 AND code NOT IN (SELECT code FROM"
                + " m_organisation_currency) AND code NOT IN (SELECT currency_code FROM"
                + " m_service_payment_denomination) ORDER BY code LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_organisation_currency
          (code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code)
        SELECT code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code
        FROM m_currency WHERE code=%s;
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('WEB1747-S1',%s,1,'COIN',true);

        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1747 cash signer','Cash allocation signature role',false)
        ON CONFLICT (name) DO NOTHING;
        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE r.name='WEB-1747 cash signer'
          AND p.code IN ('SIGN_BASE_TELLER_CASH_ALLOCATION','READ_BASE_TELLER_CASH_ALLOCATION')
        ON CONFLICT DO NOTHING;
        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT 1,NULL,'web1747-custodian','WEB','Custodian',password,
                 'web1747-custodian@example.test',false,true,true,true,true,CURRENT_DATE,true
          FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO NOTHING;
        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT 1,(SELECT id FROM m_staff WHERE display_name='WEB-1221 Head Cashier'),
                 'web1747-receiver','WEB','Receiver',password,'web1747-receiver@example.test',
                 false,true,true,true,true,CURRENT_DATE,true
          FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO NOTHING;
        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username IN ('web1747-custodian','web1747-receiver')
          AND r.name='WEB-1747 cash signer'
        ON CONFLICT DO NOTHING;

        UPDATE c_configuration SET enabled=true
        WHERE name='base-teller-cash-allocation-dual-control';
        """,
        code,
        code);
    final int initiatorId = Integer.parseInt(userId(AUTHORIZED_USERNAME));
    final int custodianId = Integer.parseInt(userId("web1747-custodian"));
    final int receiverId = Integer.parseInt(userId("web1747-receiver"));
    final RequestSpecification custodian =
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "web1747-custodian", "password");
    final RequestSpecification receiver =
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "web1747-receiver", "password");
    try {
      final String businessDate =
          given(authorized())
              .queryParam("officeId", 1)
              .queryParam("currencyCode", code)
              .when()
              .get(PATH + "/context")
              .then()
              .statusCode(200)
              .body("signatureRequired", equalTo(true))
              .body("custodians.userId", hasItem(custodianId))
              .body("custodians.userId", not(hasItem(initiatorId)))
              .extract()
              .path("businessDate");

      final String opening = openingBody("web1747-dual-opening", businessDate, code, "WEB1747-S1", 20);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(opening)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(200)
          .body("signatureRequired", equalTo(true))
          .body("signatureRole", equalTo("CUSTODIAN"))
          .body("cosigner", nullValue());
      given(authorized())
          .contentType(ContentType.JSON)
          .body(opening)
          .when()
          .post(PATH)
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.signature.required"));

      // The initiator holds no sign permission, and cannot sign their own allocation anyway.
      given(authorized())
          .contentType(ContentType.JSON)
          .body(signing(opening, initiatorId))
          .when()
          .post(PATH + "/signatures")
          .then()
          .statusCode(403);
      final String openingNumber =
          given(custodian)
              .contentType(ContentType.JSON)
              .body(signing(opening, initiatorId))
              .when()
              .post(PATH + "/signatures")
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("role", equalTo("CUSTODIAN"))
              .body("signerId", equalTo(custodianId))
              .body("signerName", equalTo("WEB Custodian"))
              .body("expiresOnUtc", notNullValue())
              .extract()
              .path("signatureNumber");

      final String tampered =
          signed(
              openingBody("web1747-dual-tampered", businessDate, code, "WEB1747-S1", 25),
              openingNumber);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(tampered)
          .when()
          .post(PATH)
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.signature.invalid"));

      final String signedOpening = signed(opening, openingNumber);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(signedOpening)
          .when()
          .post(PATH + "/preview")
          .then()
          .statusCode(200)
          .body("cosigner.userId", equalTo(custodianId))
          .body("cosigner.role", equalTo("CUSTODIAN"));
      final Number openingId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(signedOpening)
              .when()
              .post(PATH)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("signatures.role", contains("CUSTODIAN", "CUSTODIAN"))
              .body("signatures.userId", contains(initiatorId, custodianId))
              .extract()
              .path("id");
      assertEquals(
          String.valueOf(custodianId),
          querySingleValueInDefaultTenant(
              "SELECT cosigned_by FROM m_cash_allocation WHERE id=" + openingId));

      final String headCashierId = cashierId("WEB-1221 Head Cashier");
      final String supply =
          ("{\"idempotencyKey\":\"web1747-dual-supply\",\"operationType\":\"HEAD_CASHIER_ALLOCATION\","
                  + "\"officeId\":1,\"destinationCashierId\":%s,\"businessDate\":\"%s\","
                  + "\"currencyCode\":\"%s\",\"amount\":5,"
                  + "\"denominations\":[{\"denominationId\":\"WEB1747-S1\",\"quantity\":5}]}")
              .formatted(headCashierId, businessDate, code);
      given(custodian)
          .contentType(ContentType.JSON)
          .body(signing(supply, initiatorId))
          .when()
          .post(PATH + "/signatures")
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.signature.receiver.invalid"));
      final String supplyNumber =
          given(receiver)
              .contentType(ContentType.JSON)
              .body(signing(supply, initiatorId))
              .when()
              .post(PATH + "/signatures")
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("role", equalTo("RECEIVER"))
              .body("signerName", equalTo("WEB-1221 Head Cashier"))
              .extract()
              .path("signatureNumber");
      given(authorized())
          .contentType(ContentType.JSON)
          .body(signed(supply, supplyNumber))
          .when()
          .post(PATH)
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200)
          .body("signatures.role", contains("DELIVERER", "RECEIVER"))
          .body("signatures.userId", contains(initiatorId, receiverId));

      // The same, asked and approved from the receiver's own session instead of a typed number.
      // A supply names no signer: its receiving cashier is asked.
      final String requestedSupply = supply.replace("web1747-dual-supply", "web1747-dual-request");
      final Number requestId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(requestedSupply)
              .when()
              .post(REQUESTS)
              .then()
              .log()
              .ifValidationFails()
              .statusCode(200)
              .body("status", equalTo("PENDING"))
              .body("signerRole", equalTo("RECEIVER"))
              .body("signerId", equalTo(receiverId))
              .body("signerName", equalTo("WEB-1221 Head Cashier"))
              .body("denominations.denominationId", contains("WEB1747-S1"))
              .extract()
              .path("id");
      given(authorized())
          .contentType(ContentType.JSON)
          .body(byRequest(requestedSupply, requestId))
          .when()
          .post(PATH)
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.signature.invalid"));
      given(authorized()).when().get(REQUESTS).then().statusCode(403);
      given(custodian).when().get(REQUESTS + "/" + requestId).then().statusCode(404);
      given(custodian).when().post(REQUESTS + "/" + requestId + "/approve").then().statusCode(404);
      given(receiver)
          .when()
          .get(REQUESTS)
          .then()
          .statusCode(200)
          .body("id", contains(requestId.intValue()));
      given(receiver)
          .when()
          .post(REQUESTS + "/" + requestId + "/approve")
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200)
          .body("status", equalTo("APPROVED"));
      // A preview runs read-only: it checks the approved request without holding it.
      given(authorized())
          .contentType(ContentType.JSON)
          .body(byRequest(requestedSupply, requestId))
          .when()
          .post(PATH + "/preview")
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200);
      given(authorized())
          .contentType(ContentType.JSON)
          .body(byRequest(requestedSupply, requestId))
          .when()
          .post(PATH)
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200)
          .body("signatures.role", contains("DELIVERER", "RECEIVER"))
          .body("signatures.userId", contains(initiatorId, receiverId));
      given(authorized())
          .when()
          .get(REQUESTS + "/" + requestId)
          .then()
          .statusCode(200)
          .body("status", equalTo("USED"));

      // A declined request signs nothing.
      final String declined = supply.replace("web1747-dual-supply", "web1747-dual-declined");
      final Number declinedId =
          given(authorized())
              .contentType(ContentType.JSON)
              .body(asking(declined, receiverId))
              .when()
              .post(REQUESTS)
              .then()
              .statusCode(200)
              .body("signerRole", equalTo("RECEIVER"))
              .extract()
              .path("id");
      given(receiver)
          .when()
          .post(REQUESTS + "/" + declinedId + "/reject")
          .then()
          .statusCode(200)
          .body("status", equalTo("REJECTED"));
      given(authorized())
          .contentType(ContentType.JSON)
          .body(byRequest(declined, declinedId))
          .when()
          .post(PATH)
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.cash.allocation.signature.invalid"));

      given(authorized())
          .when()
          .get(PATH + "/" + openingId + "/receipt")
          .then()
          .statusCode(200)
          .body("signatures.displayName", contains("WEB Reader", "WEB Custodian"));
    } finally {
      executeSqlInDefaultTenant(
          "UPDATE c_configuration SET enabled=false"
              + " WHERE name='base-teller-cash-allocation-dual-control';"
              + " DELETE FROM m_organisation_currency WHERE code=%s;",
          code);
    }
  }

  private static String userId(final String username) {
    return querySingleValueInDefaultTenant(
        "SELECT id FROM m_appuser WHERE username=" + sqlLiteral(username));
  }

  /** The body the second person signs: the request and who will submit it. */
  private static String signing(final String request, final int initiatorUserId) {
    return request.substring(0, request.length() - 1) + ",\"initiatorUserId\":" + initiatorUserId + "}";
  }

  private static String asking(final String request, final int signerUserId) {
    return request.substring(0, request.length() - 1) + ",\"signerUserId\":" + signerUserId + "}";
  }

  private static String byRequest(final String request, final Number signatureRequestId) {
    return request.substring(0, request.length() - 1)
        + ",\"signatureRequestId\":"
        + signatureRequestId
        + "}";
  }

  private static String signed(final String request, final String signatureNumber) {
    return request.substring(0, request.length() - 1)
        + ",\"signatureNumber\":\""
        + signatureNumber
        + "\"}";
  }

  private static RequestSpecification admin() {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
  }

  private static String openingBody(
      final String key,
      final String businessDate,
      final String code,
      final String identifier,
      final long quantity) {
    return ("{\"idempotencyKey\":\"%s\",\"operationType\":\"SAFE_VAULT_OPENING\",\"officeId\":1,"
            + "\"businessDate\":\"%s\",\"currencyCode\":\"%s\",\"amount\":%d,"
            + "\"denominations\":[{\"denominationId\":\"%s\",\"quantity\":%d}]}")
        .formatted(key, businessDate, code, quantity, identifier, quantity);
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
