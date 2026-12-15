/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * WEB-1495: registers services through the real packaged plugin API, against the real WEB-1236
 * catalog, quote, payment, receipt and native journal workflow. No financial source is mocked.
 */
class ServicePaymentCatalogApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String SERVICES = "/v2/base-teller/service-payments/services";
  private static final String TELLER = "web1495-teller";
  private static final String CASHIER = "web1495-cashier";
  private static final String PREFIX = "validation.msg.baseTeller.serviceCatalog.";

  private static String currency;
  private static String date;
  private static String note;
  private static String disabledCurrency;
  private static String noDenominationCurrency;
  private static long cashGl;
  private static long settlementGl;
  private static long commissionGl;
  private static long vatGl;
  private static long cashType;

  @BeforeAll
  static void setup() {
    currency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_organisation_currency ORDER BY code LIMIT 1");
    date =
        ok("mifos", "GET", "/v2/base-teller/cash-allocations/context?officeId=1", null)
            .jsonPath()
            .getString("businessDate");
    cashGl = gl("WEB1495-CASH", 1, 1, true);
    settlementGl = gl("WEB1495-SETTLEMENT", 2, 1, true);
    commissionGl = gl("WEB1495-COMMISSION", 4, 1, true);
    vatGl = gl("WEB1495-VAT", 2, 1, true);
    cashType =
        resource(
            ok(
                "mifos",
                "POST",
                "/v1/paymenttypes",
                "{\"name\":\"WEB1495 Cash\",\"isCashPayment\":true,\"position\":1}"));
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_service_payment_denomination(identifier,currency_code,value,denomination_type,active)
        VALUES('web1495-note',%s,100,'BANKNOTE',true)
        ON CONFLICT(currency_code,value) DO UPDATE SET active=true;
        """,
        currency);
    note =
        querySingleValueInDefaultTenant(
            "SELECT identifier FROM m_service_payment_denomination WHERE currency_code="
                + sqlLiteral(currency)
                + " AND value=100");
    // Two native currencies outside the organization. They sort after existing organization
    // currencies, so suites that pick the first organization currency are unaffected.
    disabledCurrency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE code NOT IN (SELECT code FROM"
                + " m_organisation_currency) ORDER BY code DESC LIMIT 1");
    noDenominationCurrency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE code NOT IN (SELECT code FROM"
                + " m_organisation_currency) AND code NOT IN (SELECT currency_code FROM"
                + " m_service_payment_denomination) AND code<>"
                + sqlLiteral(disabledCurrency)
                + " ORDER BY code DESC LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_organisation_currency
          (code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code)
        SELECT code,decimal_places,currency_multiplesof,name,display_symbol,internationalized_name_code
        FROM m_currency WHERE code=%s;
        """,
        noDenominationCurrency);
    long office = seedCashier("WEB1495 Service Office", CASHIER);
    seedTeller(office);
  }

  @AfterAll
  static void cleanup() {
    executeSqlInDefaultTenant(
        "DELETE FROM m_organisation_currency WHERE code=%s;", noDenominationCurrency);
  }

  @Test
  void registeredServiceIsAuthoritativelyQuotedPaidReceiptedAndPosted() {
    final String journalsBefore = count("acc_gl_journal_entry");
    final String cashierTransactionsBefore = count("m_cashier_transactions");

    final Response registered = ok("mifos", "POST", SERVICES, body("web1495-water", true));

    final long serviceId = registered.jsonPath().getLong("id");
    assertTrue(serviceId > 0, "The backend assigns the service identity.");
    assertEquals("WEB1495-WATER", registered.jsonPath().getString("code"));
    assertEquals("WEB-1495 Water Utility", registered.jsonPath().getString("name"));
    assertEquals(currency, registered.jsonPath().getString("currencyCode"));
    assertEquals("PERCENTAGE", registered.jsonPath().getString("commissionType"));
    assertEquals(cashGl, registered.jsonPath().getLong("cashGlAccountId"));
    assertNotNull(registered.jsonPath().getString("createdOnUtc"));
    assertEquals(
        querySingleValueInDefaultTenant("SELECT id FROM m_appuser WHERE username='mifos'"),
        String.valueOf(registered.jsonPath().getLong("createdBy")));
    assertEquals(
        "WEB1495-WATER|true|2.5|16|PERCENTAGE",
        querySingleValueInDefaultTenant(
            "SELECT code||'|'||active::text||'|'||TRIM_SCALE(commission_value)||'|'||"
                + "TRIM_SCALE(commission_vat_rate)||'|'||commission_type"
                + " FROM m_service_payment_service WHERE id="
                + serviceId));
    assertEquals(journalsBefore, count("acc_gl_journal_entry"), "Registration posts no journal.");
    assertEquals(
        cashierTransactionsBefore,
        count("m_cashier_transactions"),
        "Registration records no cashier transaction.");

    // The existing teller-facing catalog endpoint now offers the service to a plain teller.
    final Response catalog = ok(TELLER, "GET", SERVICES, null);
    final List<Map<String, Object>> services = catalog.jsonPath().getList("$");
    final Map<String, Object> listed =
        services.stream()
            .filter(service -> "WEB1495-WATER".equals(service.get("code")))
            .findFirst()
            .orElseThrow();
    assertEquals(true, listed.get("active"));
    assertFalse(((List<?>) listed.get("denominations")).isEmpty());

    final Response quote =
        ok(
            TELLER,
            "POST",
            "/v2/base-teller/service-payments/quote",
            "{\"payerType\":\"NON_CLIENT\",\"payerName\":\"WEB1495 Payer\",\"serviceId\":"
                + serviceId
                + ",\"serviceReference\":\"INV-1495\",\"baseAmount\":1000,\"currencyCode\":\""
                + currency
                + "\"}");
    assertAmount("25", quote, "commission");
    assertAmount("4", quote, "commissionVat");
    assertAmount("1029", quote, "totalToPay");

    final Response receipt =
        ok(
            CASHIER,
            "POST",
            "/v2/base-teller/service-payments",
            "{\"idempotencyKey\":\"web1495-payment\",\"payerType\":\"NON_CLIENT\","
                + "\"payerName\":\"WEB1495 Payer\",\"serviceId\":"
                + serviceId
                + ",\"serviceReference\":\"INV-1495\",\"baseAmount\":1000,\"currencyCode\":\""
                + currency
                + "\",\"businessDate\":\""
                + quote.jsonPath().getString("businessDate")
                + "\",\"paymentTypeId\":"
                + cashType
                + ",\"denominations\":[{\"denominationId\":\""
                + note
                + "\",\"quantity\":11}]}");
    assertEquals("COMPLETED", receipt.jsonPath().getString("status"));
    assertEquals("WEB1495-WATER", receipt.jsonPath().getString("serviceCode"));
    final long transactionId = receipt.jsonPath().getLong("transactionId");
    final String journal = receipt.jsonPath().getString("accountingTransactionId");

    assertEquals(
        String.join(
            ",",
            "C" + settlementGl + ":1000",
            "C" + commissionGl + ":25",
            "C" + vatGl + ":4",
            "D" + cashGl + ":1029"),
        querySingleValueInDefaultTenant(
            "SELECT STRING_AGG(CASE type_enum WHEN 1 THEN 'C' ELSE 'D' END||account_id||':'||"
                + "TRIM_SCALE(amount),',' ORDER BY type_enum,account_id) FROM acc_gl_journal_entry"
                + " WHERE transaction_id="
                + sqlLiteral(journal)));

    final Response reprint =
        ok(TELLER, "GET", "/v2/base-teller/service-payments/" + transactionId + "/receipt", null);
    assertEquals(
        receipt.jsonPath().getString("receiptNumber"),
        reprint.jsonPath().getString("receiptNumber"));
  }

  @Test
  void disabledOfficeRejectsServicePaymentsWithoutPosting() {
    long serviceId =
        ok("mifos", "POST", SERVICES, body("mx743-disabled-payment-service", true))
            .jsonPath()
            .getLong("id");
    String disabledCashier = "mx743-disabled-service-cashier";
    long officeId = seedCashier("MX743 Empty Service Office", disabledCashier);
    String branch = "/v2/offices/" + officeId;
    ok(
        "mifos",
        "POST",
        branch + "?command=disable",
        """
        {"reason":"Seasonal closure","effectiveFrom":"%s","dateFormat":"yyyy-MM-dd","locale":"en"}
        """
            .formatted(date));
    try {
      String journalBefore = count("acc_gl_journal_entry");
      String cashierBefore = count("m_cashier_transactions");
      Response denied =
          call(
              disabledCashier,
              "POST",
              "/v2/base-teller/service-payments",
              """
              {"idempotencyKey":"mx743-disabled-payment","payerType":"NON_CLIENT",
               "payerName":"MX743 Payer","serviceId":%s,"serviceReference":"INV-MX743",
               "baseAmount":1000,"currencyCode":"%s","businessDate":"%s","paymentTypeId":%s,
               "denominations":[{"denominationId":"%s","quantity":11}]}
              """
                  .formatted(serviceId, currency, date, cashType, note));
      assertEquals(403, denied.statusCode(), denied.asString());
      assertEquals(
          "error.msg.office.disabled", denied.jsonPath().getString("userMessageGlobalisationCode"));
      assertEquals(journalBefore, count("acc_gl_journal_entry"));
      assertEquals(cashierBefore, count("m_cashier_transactions"));
      assertEquals(
          "0",
          querySingleValueInDefaultTenant(
              "SELECT COUNT(*) FROM m_service_payment WHERE"
                  + " idempotency_key='mx743-disabled-payment'"));
    } finally {
      ok("mifos", "POST", branch + "?command=enable", "{}");
    }
  }

  @Test
  void ordinaryTellerKeepsPaymentAccessButCannotRegister() {
    assertEquals(200, call(TELLER, "GET", SERVICES, null).statusCode());

    final Response denied = call(TELLER, "POST", SERVICES, body("web1495-denied", true));

    assertEquals(403, denied.statusCode());
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_service_payment_service WHERE code='WEB1495-DENIED'"));
  }

  @Test
  void inactiveServiceIsStoredButExcludedFromTheTellerCatalog() {
    final long id =
        ok("mifos", "POST", SERVICES, body("web1495-inactive", false)).jsonPath().getLong("id");

    assertEquals(
        "f",
        querySingleValueInDefaultTenant(
            "SELECT active FROM m_service_payment_service WHERE id=" + id));
    final List<Object> codes = ok(TELLER, "GET", SERVICES, null).jsonPath().getList("code");
    assertFalse(codes.contains("WEB1495-INACTIVE"));
  }

  @Test
  void duplicateCodesAreRejectedIncludingCaseVariants() {
    ok("mifos", "POST", SERVICES, body("WEB1495-DUP", true));

    assertErrors(call("mifos", "POST", SERVICES, body("web1495-dup", true)), "code.duplicate");
  }

  @Test
  void concurrentDuplicateRegistrationsPersistExactlyOneService() throws Exception {
    final int attempts = 6;
    final ExecutorService executor = Executors.newFixedThreadPool(attempts);
    final CountDownLatch start = new CountDownLatch(1);
    try {
      final List<Future<Response>> results = new ArrayList<>();
      for (int i = 0; i < attempts; i++) {
        final Callable<Response> attempt =
            () -> {
              start.await();
              return call("mifos", "POST", SERVICES, body("web1495-race", true));
            };
        results.add(executor.submit(attempt));
      }
      start.countDown();
      int created = 0;
      for (Future<Response> result : results) {
        final Response response = result.get();
        if (response.statusCode() == 200) {
          created++;
        } else {
          assertErrors(response, "code.duplicate");
        }
      }
      assertEquals(1, created, "Exactly one concurrent registration may succeed.");
    } finally {
      executor.shutdownNow();
    }
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_service_payment_service WHERE UPPER(code)='WEB1495-RACE'"));
  }

  @Test
  void rejectsCurrencyNotEnabledForTheOrganization() {
    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            body("web1495-currency", true).replace(currency, disabledCurrency)),
        "currencyCode.not.enabled");
  }

  @Test
  void activeServiceRequiresDenominationsButMayBeStagedInactive() {
    final String withoutCash =
        "{\"code\":\"WEB1495-NODENOM\",\"name\":\"No denominations\",\"currencyCode\":\""
            + noDenominationCurrency
            + "\",\"commissionType\":\"NONE\",\"cashGlAccountId\":"
            + cashGl
            + ",\"settlementGlAccountId\":"
            + settlementGl;

    assertErrors(
        call("mifos", "POST", SERVICES, withoutCash + "}"), "currencyCode.denominations.missing");
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_service_payment_denomination WHERE currency_code="
                + sqlLiteral(noDenominationCurrency)),
        "Registration never generates denominations.");
    assertEquals(
        200, call("mifos", "POST", SERVICES, withoutCash + ",\"active\":false}").statusCode());
  }

  @Test
  void rejectsInconsistentCommissionConfiguration() {
    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            body("web1495-commission", true).replace("\"2.5\"", "\"150\"")),
        "commissionValue.range");
    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            "{\"code\":\"WEB1495-NONE\",\"name\":\"None\",\"currencyCode\":\""
                + currency
                + "\",\"commissionType\":\"NONE\",\"commissionValue\":5,\"cashGlAccountId\":"
                + cashGl
                + ",\"settlementGlAccountId\":"
                + settlementGl
                + "}"),
        "commissionValue.not.applicable");
    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            body("web1495-vat-gl", true).replace(",\"vatGlAccountId\":" + vatGl, "")),
        "vatGlAccountId.required");
  }

  @Test
  void rejectsGlAccountsThatCouldNotReceiveTheServicePaymentJournal() {
    final long disabled = gl("WEB1495-DISABLED", 1, 1, true);
    executeSqlInDefaultTenant("UPDATE acc_gl_account SET disabled=true WHERE id=%s;", disabled);
    final long header = gl("WEB1495-HEADER", 2, 2, true);
    final long noManual = gl("WEB1495-NO-MANUAL", 4, 1, false);
    final long expense = gl("WEB1495-EXPENSE", 5, 1, true);

    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            body("web1495-bad-gl", true)
                .replace("\"cashGlAccountId\":" + cashGl, "\"cashGlAccountId\":" + disabled)
                .replace(
                    "\"settlementGlAccountId\":" + settlementGl,
                    "\"settlementGlAccountId\":" + header)
                .replace(
                    "\"commissionGlAccountId\":" + commissionGl,
                    "\"commissionGlAccountId\":" + noManual)
                .replace("\"vatGlAccountId\":" + vatGl, "\"vatGlAccountId\":" + expense)),
        "cashGlAccountId.disabled",
        "settlementGlAccountId.usage.invalid",
        "commissionGlAccountId.manual.entries.not.allowed",
        "vatGlAccountId.type.invalid");
    assertErrors(
        call(
            "mifos",
            "POST",
            SERVICES,
            body("web1495-missing-gl", true)
                .replace("\"cashGlAccountId\":" + cashGl, "\"cashGlAccountId\":999999999")),
        "cashGlAccountId.not.found");
  }

  private static String body(final String code, final boolean active) {
    return "{\"code\":\""
        + code
        + "\",\"name\":\"WEB-1495 Water Utility\",\"active\":"
        + active
        + ",\"currencyCode\":\""
        + currency
        + "\",\"commissionType\":\"PERCENTAGE\",\"commissionValue\":\"2.5\","
        + "\"commissionVatRate\":16,\"cashGlAccountId\":"
        + cashGl
        + ",\"settlementGlAccountId\":"
        + settlementGl
        + ",\"commissionGlAccountId\":"
        + commissionGl
        + ",\"vatGlAccountId\":"
        + vatGl
        + "}";
  }

  private static long seedCashier(String officeName, String username) {
    final long office =
        resource(
            ok(
                "mifos",
                "POST",
                "/v1/offices",
                "{\"name\":\""
                    + officeName
                    + "\",\"parentId\":1,\"openingDate\":\""
                    + date
                    + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}"));
    final long staff =
        resource(
            ok(
                "mifos",
                "POST",
                "/v1/staff",
                "{\"officeId\":"
                    + office
                    + ",\"firstname\":\"WEB1495\",\"lastname\":\""
                    + username
                    + "\",\"isLoanOfficer\":false}"));
    final long teller =
        resource(
            ok(
                "mifos",
                "POST",
                "/v1/tellers",
                "{\"officeId\":"
                    + office
                    + ",\"name\":\""
                    + officeName
                    + " Window\",\"description\":\"Service payments\","
                    + "\"status\":300,\"startDate\":\""
                    + LocalDate.parse(date).minusDays(1)
                    + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}"));
    ok(
        "mifos",
        "POST",
        "/v1/tellers/" + teller + "/cashiers",
        "{\"staffId\":"
            + staff
            + ",\"description\":\"Service cashier\",\"isFullDay\":true,\"startDate\":\""
            + LocalDate.parse(date).minusDays(1)
            + "\",\"endDate\":\""
            + LocalDate.parse(date).plusDays(1)
            + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}");
    // The cashier posts payments with the administrator role, as in the WEB-1259 suite.
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT %s,%s,%s,'WEB1495','Cashier',password,%s,false,
                 true,true,true,true,CURRENT_DATE,true FROM m_appuser WHERE username='mifos';
        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,ar.role_id FROM m_appuser u,m_appuser_role ar JOIN m_appuser m
          ON m.id=ar.appuser_id AND m.username='mifos'
        WHERE u.username=%s ON CONFLICT DO NOTHING;
        """,
        office, staff, username, username + "@example.test", username);
    return office;
  }

  private static void seedTeller(long office) {
    // The teller only holds the WEB-1236 payment permissions.
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1495 teller','Service payment teller without catalog administration',false)
        ON CONFLICT (name) DO NOTHING;
        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE r.name='WEB-1495 teller'
          AND p.code IN ('READ_BASE_TELLER_SERVICE_PAYMENT','CREATE_BASE_TELLER_SERVICE_PAYMENT')
        ON CONFLICT DO NOTHING;
        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT %s,NULL,%s,'WEB1495','Teller',password,'web1495-teller@example.test',false,
                 true,true,true,true,CURRENT_DATE,true FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO NOTHING;
        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username=%s AND r.name='WEB-1495 teller' ON CONFLICT DO NOTHING;
        """,
        office, TELLER, TELLER);
  }

  private static long gl(final String name, final int type, final int usage, final boolean manual) {
    return resource(
        ok(
            "mifos",
            "POST",
            "/v1/glaccounts",
            "{\"name\":\""
                + name
                + "\",\"glCode\":\""
                + name
                + "\",\"type\":"
                + type
                + ",\"usage\":"
                + usage
                + ",\"manualEntriesAllowed\":"
                + manual
                + "}"));
  }

  private static String count(final String table) {
    return querySingleValueInDefaultTenant("SELECT COUNT(*) FROM " + table);
  }

  private static void assertAmount(
      final String expected, final Response response, final String field) {
    assertEquals(
        0,
        new BigDecimal(expected).compareTo(new BigDecimal(response.jsonPath().getString(field))),
        field);
  }

  private static void assertErrors(final Response response, final String... expected) {
    assertEquals(400, response.statusCode(), "Registration validation must be a 400 response.");
    final List<String> codes =
        response.jsonPath().getList("errors.userMessageGlobalisationCode", String.class);
    assertEquals(
        List.of(expected).stream().map(code -> PREFIX + code).toList(),
        codes,
        "Unexpected validation errors");
  }

  private static long resource(final Response response) {
    return response.jsonPath().getLong("resourceId");
  }

  private static Response call(
      final String username, final String method, final String path, final String body) {
    var request =
        given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
            .contentType(ContentType.JSON);
    if (body != null) request.body(body);
    return request.request(method, API + path);
  }

  private static Response ok(
      final String username, final String method, final String path, final String body) {
    final Response response = call(username, method, path, body);
    assertEquals(200, response.statusCode(), "Unexpected HTTP status at " + method + " " + path);
    return response;
  }
}
