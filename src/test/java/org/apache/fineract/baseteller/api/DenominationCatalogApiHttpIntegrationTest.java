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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
 * WEB-1511: administers the shared denomination catalog through the real packaged plugin API and
 * reads the result back through the real cash allocation and vault endpoints. Nothing is mocked.
 */
class DenominationCatalogApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String CATALOG = "/v2/base-teller/denominations";
  private static final String ADMIN = "web1511-catalog-admin";
  private static final String TELLER = "web1511-cash-teller";
  private static final String AUDITOR = "web1511-read-only";
  private static final String PREFIX = "validation.msg.baseTeller.denominationCatalog.";

  /** Enabled with no denominations, as reported in WEB-1511; used only by the lifecycle test. */
  private static String emptyCurrency;

  /** Enabled currency for the validation, permission and activation tests. */
  private static String currency;

  private static String disabledCurrency;

  @BeforeAll
  static void setup() {
    emptyCurrency = enableUnusedCurrency();
    currency = enableUnusedCurrency();
    disabledCurrency =
        querySingleValueInDefaultTenant(
            "SELECT code FROM m_currency WHERE code NOT IN (SELECT code FROM"
                + " m_organisation_currency) ORDER BY code DESC LIMIT 1");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1511 catalog admin','Denomination catalog administration only',false),
               ('WEB-1511 cash teller','Cash allocation and inventory without catalog access',false),
               ('WEB-1511 read only','Read-only access to every resource',false)
        ON CONFLICT (name) DO NOTHING;

        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE (r.name='WEB-1511 catalog admin'
               AND p.code IN ('READ_BASE_TELLER_DENOMINATION_CATALOG',
                              'CREATE_BASE_TELLER_DENOMINATION_CATALOG',
                              'ACTIVATE_BASE_TELLER_DENOMINATION_CATALOG'))
           OR (r.name='WEB-1511 cash teller'
               AND p.code IN ('READ_BASE_TELLER_CASH_ALLOCATION',
                              'CREATE_BASE_TELLER_CASH_ALLOCATION',
                              'REPRINT_BASE_TELLER_CASH_ALLOCATION',
                              'READ_BASE_TELLER_CASH_INVENTORY'))
           OR (r.name='WEB-1511 read only' AND p.code='ALL_FUNCTIONS_READ')
        ON CONFLICT DO NOTHING;
        """);
    seedUser(ADMIN, "WEB-1511 catalog admin");
    seedUser(TELLER, "WEB-1511 cash teller");
    seedUser(AUDITOR, "WEB-1511 read only");
  }

  @AfterAll
  static void cleanup() {
    executeSqlInDefaultTenant(
        "DELETE FROM m_organisation_currency WHERE code IN (%s,%s);", emptyCurrency, currency);
  }

  @Test
  void approvedDenominationsBecomeOperationalOnlyOnceActive() {
    final String financialBefore = financialFootprint();

    // The reported state: an enabled currency with an empty catalog and nothing to count.
    assertEquals(
        List.of(),
        ok(ADMIN, "GET", CATALOG + "?currencyCode=" + emptyCurrency, null).jsonPath().getList("$"));
    assertEquals(List.of(), operationalIdentifiers(emptyCurrency));

    final JsonPath coin =
        ok(
                ADMIN,
                "POST",
                CATALOG,
                registration("web1511-c050", emptyCurrency.toLowerCase(), "0.50", "coin", "false"))
            .jsonPath();
    assertEquals("WEB1511-C050", coin.getString("identifier"));
    assertEquals(emptyCurrency, coin.getString("currencyCode"));
    assertEquals(0, new BigDecimal("0.5").compareTo(new BigDecimal(coin.getString("value"))));
    assertEquals("COIN", coin.getString("denominationType"));
    assertFalse(coin.getBoolean("active"));
    assertEquals(userId(ADMIN), coin.getLong("createdBy"));
    assertNotNull(coin.getString("createdOnUtc"));
    assertNull(coin.get("activatedBy"));
    assertEquals(
        List.of(), operationalIdentifiers(emptyCurrency), "Inactive rows stay unavailable.");

    final JsonPath note =
        ok(
                ADMIN,
                "POST",
                CATALOG,
                registration("WEB1511-B100", emptyCurrency, "100", "BANKNOTE", null))
            .jsonPath();
    assertTrue(note.getBoolean("active"), "Registration is active unless stated otherwise.");
    assertEquals(userId(ADMIN), note.getLong("activatedBy"));
    assertEquals(List.of("WEB1511-B100"), operationalIdentifiers(emptyCurrency));

    final long coinId = coin.getLong("id");
    final JsonPath activated =
        ok(ADMIN, "POST", CATALOG + "/" + coinId + "/activate", null).jsonPath();
    assertTrue(activated.getBoolean("active"));
    assertEquals(userId(ADMIN), activated.getLong("activatedBy"));
    assertEquals("WEB1511-C050", activated.getString("identifier"), "Identity never changes.");
    assertEquals(
        activated.getString("activatedOnUtc"),
        ok(ADMIN, "POST", CATALOG + "/" + coinId + "/activate", null)
            .jsonPath()
            .getString("activatedOnUtc"),
        "Repeating activation changes nothing.");

    final JsonPath context =
        ok(
                "mifos",
                "GET",
                "/v2/base-teller/cash-allocations/context?officeId=1&currencyCode=" + emptyCurrency,
                null)
            .jsonPath();
    assertEquals(
        List.of("WEB1511-B100", "WEB1511-C050"),
        context.getList("currencies[0].denominations.identifier"));
    assertEquals(List.of("BANKNOTE", "COIN"), context.getList("currencies[0].denominations.type"));
    final JsonPath vault =
        ok(
                "mifos",
                "GET",
                "/v2/base-teller/vault/denominations?officeId=1&currencyCode=" + emptyCurrency,
                null)
            .jsonPath();
    assertEquals(
        List.of("WEB1511-B100", "WEB1511-C050"), vault.getList("denominations.denominationId"));

    final JsonPath catalog =
        ok(ADMIN, "GET", CATALOG + "?currencyCode=" + emptyCurrency, null).jsonPath();
    assertEquals(List.of("WEB1511-B100", "WEB1511-C050"), catalog.getList("identifier"));
    assertEquals(List.of(true, true), catalog.getList("active"));
    assertEquals(
        financialBefore, financialFootprint(), "Catalog administration never posts anything.");
  }

  @Test
  void ordinaryTellersCannotAdministerTheCatalog() {
    final String rows = rowCount();

    // The teller keeps its operational view of active denominations...
    ok(
        TELLER,
        "GET",
        "/v2/base-teller/cash-allocations/context?officeId=1&currencyCode=" + currency,
        null);
    // ...but gains no catalog administration from its cash allocation permissions.
    assertEquals(403, call(TELLER, "GET", CATALOG, null).statusCode());
    assertEquals(
        403,
        call(TELLER, "POST", CATALOG, registration("T-1", currency, "1000", "BANKNOTE", null))
            .statusCode());
    assertEquals(403, call(TELLER, "POST", CATALOG + "/1/activate", null).statusCode());
    assertEquals(rows, rowCount());
  }

  @Test
  void readOnlyRolesCanListButNeverChangeTheCatalog() {
    final String rows = rowCount();

    ok(AUDITOR, "GET", CATALOG, null);
    // Fineract's create check accepts ALL_FUNCTIONS_READ; the catalog requires the exact code.
    assertEquals(
        403,
        call(AUDITOR, "POST", CATALOG, registration("R-1", currency, "2000", "BANKNOTE", null))
            .statusCode());
    assertEquals(403, call(AUDITOR, "POST", CATALOG + "/1/activate", null).statusCode());
    assertEquals(rows, rowCount());
  }

  @Test
  void duplicatesAndUnsupportedDenominationsAreRejected() {
    final long existing =
        ok(ADMIN, "POST", CATALOG, registration("web1511-b500", currency, "500", "BANKNOTE", null))
            .jsonPath()
            .getLong("id");

    assertErrors(
        call(
            ADMIN, "POST", CATALOG, registration("WEB1511-B500", currency, "50", "BANKNOTE", null)),
        "identifier.duplicate");
    final Response sameValue =
        call(
            ADMIN,
            "POST",
            CATALOG,
            registration("web1511-other", currency, "500.00", "BANKNOTE", null));
    assertErrors(sameValue, "value.duplicate");
    assertEquals(existing, sameValue.jsonPath().getLong("errors[0].args[0].value"));
    assertErrors(
        call(ADMIN, "POST", CATALOG, registration("web1511-bill", currency, "5", "BILL", null)),
        "denominationType.invalid");
    assertErrors(
        call(ADMIN, "POST", CATALOG, registration("web1511-zero", currency, "0", "COIN", null)),
        "value.positive");
    assertErrors(
        call(ADMIN, "POST", CATALOG, registration("web1511-mill", currency, "0.001", "COIN", null)),
        "value.precision.invalid");
    assertErrors(
        call(
            ADMIN,
            "POST",
            CATALOG,
            registration("web1511-off", disabledCurrency, "10", "BANKNOTE", null)),
        "currencyCode.not.enabled");
    assertErrors(call(ADMIN, "POST", CATALOG, "{\"value\":\"ten\"}"), "request.invalid");
    assertErrors(
        call(ADMIN, "GET", CATALOG + "?currencyCode=" + disabledCurrency, null),
        "currencyCode.not.enabled");

    assertEquals(
        "WEB1511-B500",
        querySingleValueInDefaultTenant(
            "SELECT STRING_AGG(identifier,',') FROM m_service_payment_denomination"
                + " WHERE UPPER(identifier) IN ('WEB1511-B500','WEB1511-OTHER','WEB1511-BILL',"
                + "'WEB1511-ZERO','WEB1511-MILL','WEB1511-OFF')"),
        "Only the valid registration is persisted.");
  }

  @Test
  void concurrentRegistrationsPersistExactlyOneDenomination() throws Exception {
    final int attempts = 6;
    final ExecutorService executor = Executors.newFixedThreadPool(attempts);
    final CountDownLatch start = new CountDownLatch(1);
    try {
      final List<Future<Response>> results = new ArrayList<>();
      for (int i = 0; i < attempts; i++) {
        final Callable<Response> attempt =
            () -> {
              start.await();
              return call(
                  ADMIN,
                  "POST",
                  CATALOG,
                  registration("web1511-race", currency, "200", "BANKNOTE", null));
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
          assertEquals(400, response.statusCode());
          assertTrue(
              Set.of(PREFIX + "identifier.duplicate", PREFIX + "value.duplicate")
                  .containsAll(
                      response
                          .jsonPath()
                          .getList("errors.userMessageGlobalisationCode", String.class)));
        }
      }
      assertEquals(1, created, "Exactly one concurrent registration may succeed.");
    } finally {
      executor.shutdownNow();
    }
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_service_payment_denomination WHERE currency_code="
                + sqlLiteral(currency)
                + " AND (identifier='WEB1511-RACE' OR value=200)"));
  }

  @Test
  void activationOnlyAcceptsRowsEveryWorkflowCanRead() {
    // A row written directly to the database before WEB-1511, with a type closing cannot read.
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('web1511-legacy',%s,20,'coin',false);
        """,
        currency);
    final String legacy =
        querySingleValueInDefaultTenant(
            "SELECT id FROM m_service_payment_denomination WHERE identifier='web1511-legacy'");

    assertErrors(
        call(ADMIN, "POST", CATALOG + "/" + legacy + "/activate", null),
        "denominationType.invalid");
    assertEquals(
        "false",
        querySingleValueInDefaultTenant(
            "SELECT active::text FROM m_service_payment_denomination WHERE id=" + legacy));
    assertFalse(operationalIdentifiers(currency).contains("web1511-legacy"));
    assertEquals(404, call(ADMIN, "POST", CATALOG + "/999999999/activate", null).statusCode());
  }

  private static String enableUnusedCurrency() {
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
    return code;
  }

  private static void seedUser(final String username, final String role) {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_appuser (
          office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires
        ) SELECT 1,%s,'WEB1511','User',password,%s,false,true,true,true,true,CURRENT_DATE,true
          FROM m_appuser WHERE username='mifos'
        ON CONFLICT (username) DO NOTHING;
        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r WHERE u.username=%s AND r.name=%s
        ON CONFLICT DO NOTHING;
        """,
        username, username + "@example.test", username, role);
  }

  private static List<String> operationalIdentifiers(final String code) {
    return ok(
            "mifos",
            "GET",
            "/v2/base-teller/cash-allocations/context?officeId=1&currencyCode=" + code,
            null)
        .jsonPath()
        .getList("currencies[0].denominations.identifier", String.class);
  }

  private static String registration(
      final String identifier,
      final String code,
      final String value,
      final String type,
      final String active) {
    return "{\"identifier\":\""
        + identifier
        + "\",\"currencyCode\":\""
        + code
        + "\",\"value\":"
        + value
        + ",\"denominationType\":\""
        + type
        + "\""
        + (active == null ? "" : ",\"active\":" + active)
        + "}";
  }

  private static long userId(final String username) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT id FROM m_appuser WHERE username=" + sqlLiteral(username)));
  }

  private static String rowCount() {
    return querySingleValueInDefaultTenant("SELECT COUNT(*) FROM m_service_payment_denomination");
  }

  private static String financialFootprint() {
    return querySingleValueInDefaultTenant(
        "SELECT (SELECT COUNT(*) FROM acc_gl_journal_entry)||'/'||"
            + "(SELECT COUNT(*) FROM m_cashier_transactions)||'/'||"
            + "(SELECT COUNT(*) FROM m_cash_allocation)");
  }

  private static void assertErrors(final Response response, final String... expected) {
    assertEquals(400, response.statusCode(), "Catalog validation must be a 400 response.");
    assertEquals(
        List.of(expected).stream().map(code -> PREFIX + code).toList(),
        response.jsonPath().getList("errors.userMessageGlobalisationCode", String.class),
        "Unexpected validation errors");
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
    assertEquals(
        200,
        response.statusCode(),
        () -> "Unexpected HTTP status at " + method + " " + path + ": " + response.asString());
    return response;
  }
}
