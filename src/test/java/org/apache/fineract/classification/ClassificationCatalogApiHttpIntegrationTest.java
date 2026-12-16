/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static io.restassured.RestAssured.given;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SCIAN;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SCIAN_RISKS;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SINCO;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SINCO_RISKS;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.importCatalog;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.function.IntFunction;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import liquibase.integration.spring.SpringLiquibase;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * WEB-1571 catalogs through the pinned Fineract runtime, in two tenants of their own. Tenant A is
 * upgraded from a pre-WEB-1571 schema and holds the small synthetic fixtures; tenant B holds a
 * SCIAN-sized synthetic catalog for isolation and latency checks.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ClassificationCatalogApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final Logger LOG =
      LoggerFactory.getLogger(ClassificationCatalogApiHttpIntegrationTest.class);
  private static final String API = "/fineract-provider/api/v1";
  private static final String TENANT_A = "web1571a";
  private static final String TENANT_B = "web1571b";
  private static final String NONE = "catalog-none";
  private static final String READER = "catalog-reader";
  private static final String MAKER = "catalog-maker";
  private static final String CHECKER = "catalog-checker";

  @BeforeAll
  static void tenants() throws Exception {
    cloneDefaultTenant(TENANT_A);
    upgradeFromPreCatalogSchema("fineract_" + TENANT_A);
    cloneDefaultTenant(TENANT_B);
    for (String tenant : List.of(TENANT_A, TENANT_B)) {
      request("mifos", "default")
          .queryParam("tenant", tenant)
          .get(API + "/legal-figure-test-tenant")
          .then()
          .statusCode(204);
    }
    sql(
        TENANT_A,
        """
        INSERT INTO m_role(name, description, is_disabled) VALUES
          ('Catalog none', 'WEB-1571', false), ('Catalog reader', 'WEB-1571', false),
          ('Catalog maker', 'WEB-1571', false), ('Catalog checker', 'WEB-1571', false);
        INSERT INTO m_appuser(office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials, enabled,
          last_time_password_updated, password_never_expires)
        SELECT 1, x.username, 'Test', 'User', u.password, x.username || '@example.test', false, true,
          true, true, true, CURRENT_DATE, true FROM m_appuser u CROSS JOIN (VALUES ('catalog-none'),
          ('catalog-reader'), ('catalog-maker'), ('catalog-checker')) AS x(username)
        WHERE u.username = 'mifos';
        INSERT INTO m_appuser_role(appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u JOIN m_role r ON r.name = CASE u.username
          WHEN 'catalog-none' THEN 'Catalog none' WHEN 'catalog-reader' THEN 'Catalog reader'
          WHEN 'catalog-maker' THEN 'Catalog maker' WHEN 'catalog-checker' THEN 'Catalog checker' END;
        INSERT INTO m_role_permission(role_id, permission_id)
        SELECT r.id, p.id FROM m_role r JOIN m_permission p ON
          (r.name = 'Catalog none' AND p.code = 'READ_CLIENT')
          OR (r.name = 'Catalog reader' AND p.code = 'READ_CLASSIFICATION_CATALOG')
          OR (r.name = 'Catalog maker' AND p.code IN ('READ_CLASSIFICATION_CATALOG',
            'UPDATE_INDUSTRY_CLASS_RISK', 'UPDATE_OCCUPATION_RISK', 'UPDATE_OCCUPATION_INDUSTRY_RULE'))
          OR (r.name = 'Catalog checker' AND p.code IN ('READ_CLASSIFICATION_CATALOG',
            'UPDATE_INDUSTRY_CLASS_RISK_CHECKER'));
        """);
  }

  @Test
  @Order(1)
  void importsVersionedCatalogsIdempotentlyAndRejectInvalidFilesAtomically() {
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/metadata")
        .then()
        .statusCode(200)
        .header("Cache-Control", "no-store")
        .body("code", equalTo("SCIAN_MX"))
        .body("activeVersion", nullValue())
        .body("defaultRiskLevel", equalTo("LOW"));
    assertError(
        request(READER, TENANT_A).get(API + "/industry-catalog/sectors"),
        404,
        "error.msg.classification.catalog.unavailable");

    importCatalog(getFineractPort(), TENANT_A, "industry", "0001", SCIAN, SCIAN_RISKS)
        .then()
        .statusCode(200)
        .body("importId", notNullValue())
        .body("catalogCode", equalTo("SCIAN_MX"))
        .body("version", equalTo("0001"))
        .body("active", equalTo(true))
        .body("inserted", equalTo(31))
        .body("riskChanges", equalTo(2))
        .body("activeEntries", equalTo(8))
        .body("validationFailures", hasSize(0));
    importCatalog(getFineractPort(), TENANT_A, "occupation", "0001", SINCO, SINCO_RISKS)
        .then()
        .statusCode(200)
        .body("activeEntries", equalTo(3));
    long gas = id(TENANT_A, "SELECT id FROM m_industry_node WHERE code = '211112'");

    importCatalog(getFineractPort(), TENANT_A, "industry", "0001", SCIAN, SCIAN_RISKS)
        .then()
        .statusCode(200)
        .body("inserted", equalTo(0))
        .body("updated", equalTo(0))
        .body("unchanged", equalTo(31))
        .body("riskChanges", equalTo(0));
    assertThat(id(TENANT_A, "SELECT id FROM m_industry_node WHERE code = '211112'")).isEqualTo(gas);

    // A dangling rama in an otherwise renamed file rejects the whole upload.
    importCatalog(
            getFineractPort(),
            TENANT_A,
            "industry",
            "0001",
            SCIAN.replace("Minería sintética", "Minería renombrada") + "2199,Rama huérfana,\n",
            null)
        .then()
        .statusCode(400)
        .body("importId", nullValue())
        .body("validationFailures[0].file", equalTo("structure"))
        .body("validationFailures[0].row", equalTo(32))
        .body("validationFailures[0].reason", equalTo("invalid-parent"))
        .body(not("Rama huérfana"));
    importCatalog(getFineractPort(), TENANT_A, "industry", "1x", SCIAN, null)
        .then()
        .statusCode(400)
        .body("version", nullValue())
        .body("validationFailures[0].reason", equalTo("invalid-version"));
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/sectors")
        .then()
        .statusCode(200)
        .body("find { it.code == '21' }.name", equalTo("Minería sintética"));
    request(READER, TENANT_A)
        .get(API + "/catalogs/industry/imports")
        .then()
        .statusCode(200)
        .body("", hasSize(2))
        .body("[0].riskChanges", equalTo(0))
        .body("[1].riskChanges", equalTo(2))
        .body("[1].structureSha256", notNullValue());
  }

  @Test
  @Order(2)
  void servesHierarchySearchAndClassContracts() {
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/metadata")
        .then()
        .statusCode(200)
        .body("activeVersion", equalTo("0001"))
        .body("activeEntries", equalTo(8))
        .body("versions[0].revision", notNullValue());
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/sectors")
        .then()
        .statusCode(200)
        .header("Cache-Control", "private, no-cache")
        .header("Vary", containsString("Fineract-Platform-TenantId"))
        .header("ETag", notNullValue())
        .body("displayCode", contains("11", "21", "31–33", "48–49"))
        .body("economicGroup", contains("PRIMARIA", "SECUNDARIA", "SECUNDARIA", "TERCIARIA"));
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/nodes/31-33/children")
        .then()
        .statusCode(200)
        .body("catalog.version", equalTo("0001"))
        .body("parent.displayCode", equalTo("31–33"))
        .body("childLevel", equalTo("SUBSECTOR"))
        .body("nodes.code", contains("311", "321"));
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/nodes/2111/children")
        .then()
        .statusCode(200)
        .body("childLevel", equalTo("SUBRAMA"))
        .body("nodes", hasSize(0))
        .body("subramas.subrama.code", contains("21111", "21112"))
        .body("subramas[0].classes.code", contains("211111", "211112"))
        .body("subramas[0].classes[1].riskLevel", equalTo("HIGH"))
        .body("subramas[1].classes[0].riskLevel", equalTo("LOW"))
        .body("subramas[1].classes[0].riskLevelConfigured", equalTo(false));
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/classes/211112")
        .then()
        .statusCode(200)
        .body("id", notNullValue())
        .body("code", equalTo("211112"))
        .body("economicGroup", equalTo("SECUNDARIA"))
        .body("riskLevel", equalTo("HIGH"))
        .body("active", equalTo(true))
        .body("path.code", contains("21", "211", "2111", "21111"))
        .body("path.level", contains("SECTOR", "SUBSECTOR", "RAMA", "SUBRAMA"));
    long gas = id(TENANT_A, "SELECT id FROM m_industry_node WHERE code = '211112'");
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/classes/id/" + gas)
        .then()
        .statusCode(200)
        .body("code", equalTo("211112"));
    request(READER, TENANT_A)
        .queryParam("q", "211112")
        .get(API + "/industry-catalog/classes/search")
        .then()
        .statusCode(200)
        .body("matchedBy", equalTo("CODE"))
        .body("items.code", contains("211112"));
    request(READER, TENANT_A)
        .queryParam("q", "2111")
        .get(API + "/industry-catalog/classes/search")
        .then()
        .statusCode(200)
        .body("items.code", contains("211111", "211112", "211121"))
        .body("items[0].path[2].code", equalTo("2111"));
    request(READER, TENANT_A)
        .queryParam("q", "GAS NATURAL")
        .queryParam("limit", "5")
        .get(API + "/industry-catalog/classes/search")
        .then()
        .statusCode(200)
        .body("matchedBy", equalTo("NAME"))
        .body("items.code", contains("211112"))
        .body("truncated", equalTo(false));
    request(READER, TENANT_A)
        .queryParam("q", "ingenieros sinteticos")
        .get(API + "/occupations/search")
        .then()
        .statusCode(200)
        .body("catalog.code", equalTo("SINCO_MX"))
        .body("items.code", contains("2271", "2272"))
        .body("items[0].majorGroup", equalTo("2"));

    assertError(
        request(READER, TENANT_A)
            .queryParam("q", "gas")
            .queryParam("limit", "500")
            .get(API + "/industry-catalog/classes/search"),
        400,
        "error.msg.classification.search.limit.invalid");
    assertError(
        request(READER, TENANT_A).get(API + "/industry-catalog/classes/search"),
        400,
        "error.msg.classification.search.query.invalid");
    assertError(
        request(READER, TENANT_A).get(API + "/industry-catalog/nodes/211112/children"),
        400,
        "error.msg.classification.industry.node.has.no.children");
    assertError(
        request(READER, TENANT_A).get(API + "/industry-catalog/classes/999999"),
        404,
        "error.msg.classification.industry.class.not.found");

    String etag =
        request(READER, TENANT_A).get(API + "/industry-catalog/sectors").getHeader("ETag");
    request(READER, TENANT_A)
        .header("If-None-Match", etag)
        .get(API + "/industry-catalog/sectors")
        .then()
        .statusCode(304);
  }

  @Test
  @Order(3)
  void enforcesAuthenticationAndPermissions() {
    given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .header("Fineract-Platform-TenantId", TENANT_A)
        .get(API + "/industry-catalog/sectors")
        .then()
        .statusCode(401);
    request(NONE, TENANT_A).get(API + "/industry-catalog/sectors").then().statusCode(403);
    request(NONE, TENANT_A)
        .queryParam("q", "ing")
        .get(API + "/occupations/search")
        .then()
        .statusCode(403);
    request(NONE, TENANT_A).get(API + "/catalogs/risk-changes").then().statusCode(403);
    request(READER, TENANT_A)
        .contentType("multipart/form-data")
        .multiPart("version", "0001")
        .multiPart("structure", "s.csv", SCIAN.getBytes(StandardCharsets.UTF_8), "text/csv")
        .post(API + "/catalogs/industry/import")
        .then()
        .statusCode(403);
    request(MAKER, TENANT_A)
        .contentType("multipart/form-data")
        .multiPart("version", "0001")
        .multiPart("structure", "s.csv", SINCO.getBytes(StandardCharsets.UTF_8), "text/csv")
        .post(API + "/catalogs/occupation/import")
        .then()
        .statusCode(403);
    request(READER, TENANT_A)
        .contentType("application/json")
        .body("{\"riskLevel\":\"LOW\"}")
        .put(API + "/catalogs/industry/classes/211112/risk-level")
        .then()
        .statusCode(403);
    request(READER, TENANT_A)
        .contentType("application/json")
        .body("{\"rules\":[]}")
        .put(API + "/catalogs/occupation/major-groups/2/industry-rules")
        .then()
        .statusCode(403);
    assertThat(scalar(TENANT_A, "SELECT risk_level FROM m_industry_node WHERE code = '211112'"))
        .isEqualTo("HIGH");
  }

  @Test
  @Order(4)
  void maintainsRisksAndRulesThroughAuditedMakerCheckerCommands() {
    String etag =
        request(READER, TENANT_A).get(API + "/industry-catalog/classes/211112").getHeader("ETag");
    var committed =
        request(MAKER, TENANT_A)
            .contentType("application/json")
            .body("{\"riskLevel\":\"medium\"}")
            .put(API + "/catalogs/industry/classes/211112/risk-level");
    committed.then().statusCode(200).body("changes.previousRiskLevel", equalTo("HIGH"));
    long gas = id(TENANT_A, "SELECT id FROM m_industry_node WHERE code = '211112'");
    assertThat(committed.jsonPath().getLong("resourceId")).isEqualTo(gas);
    // The risk change is visible at once: the old ETag no longer matches.
    request(READER, TENANT_A)
        .header("If-None-Match", etag)
        .get(API + "/industry-catalog/classes/211112")
        .then()
        .statusCode(200)
        .body("riskLevel", equalTo("MEDIUM"));
    assertThat(
            scalar(
                TENANT_A,
                """
                SELECT action_name || ':' || entity_name || ':' || resource_id || ':' || u.username
                FROM m_portfolio_command_source c JOIN m_appuser u ON u.id = c.maker_id
                WHERE entity_name = 'INDUSTRY_CLASS_RISK' ORDER BY c.id DESC LIMIT 1
                """))
        .isEqualTo("UPDATE:INDUSTRY_CLASS_RISK:" + gas + ":" + MAKER);

    makerChecker(true);
    try {
      var pending =
          request(MAKER, TENANT_A)
              .contentType("application/json")
              .body("{\"riskLevel\":\"LOW\"}")
              .put(API + "/catalogs/industry/classes/211112/risk-level");
      pending.then().statusCode(200).body("commandId", notNullValue());
      assertThat(scalar(TENANT_A, "SELECT risk_level FROM m_industry_node WHERE id = " + gas))
          .isEqualTo("MEDIUM");
      request(CHECKER, TENANT_A)
          .contentType("application/json")
          .body("{}")
          .queryParam("command", "approve")
          .post(API + "/makercheckers/" + pending.jsonPath().getLong("commandId"))
          .then()
          .statusCode(200);
      assertThat(scalar(TENANT_A, "SELECT risk_level FROM m_industry_node WHERE id = " + gas))
          .isEqualTo("LOW");
    } finally {
      makerChecker(false);
    }

    request(MAKER, TENANT_A)
        .contentType("application/json")
        .body("{\"riskLevel\":\"HIGH\"}")
        .put(API + "/catalogs/occupation/codes/2271/risk-level")
        .then()
        .statusCode(200);
    request(READER, TENANT_A)
        .queryParam("pending", "true")
        .get(API + "/catalogs/risk-changes")
        .then()
        .statusCode(200)
        .body("entryCode", contains("211112", "211111", "9111", "211112", "211112", "2271"))
        .body("source", contains("IMPORT", "IMPORT", "IMPORT", "COMMAND", "COMMAND", "COMMAND"))
        .body("[0].importId", notNullValue())
        .body("[3].importId", nullValue())
        .body("[3].previousRiskLevel", equalTo("HIGH"))
        .body("[3].newRiskLevel", equalTo("MEDIUM"))
        .body("[4].newRiskLevel", equalTo("LOW"))
        .body("[5].catalog.code", equalTo("SINCO_MX"))
        .body("processedOn", everyItem(nullValue()));

    request(MAKER, TENANT_A)
        .contentType("application/json")
        .body(
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":false},{\"sectorCode\":\"31-33\",\"allowed\":true}]}")
        .put(API + "/catalogs/occupation/major-groups/2/industry-rules")
        .then()
        .statusCode(200)
        .body("changes.rules", equalTo(2));
    request(READER, TENANT_A)
        .get(API + "/catalogs/occupation/industry-rules")
        .then()
        .statusCode(200)
        .body("groups[0].majorGroup", equalTo("2"))
        .body("groups[0].rules.sectorDisplayCode", contains("21", "31–33"))
        .body("groups[0].rules.allowed", contains(false, true));
    assertError(
        request(MAKER, TENANT_A)
            .contentType("application/json")
            .body("{\"rules\":[{\"sectorCode\":\"99\",\"allowed\":true}]}")
            .put(API + "/catalogs/occupation/major-groups/2/industry-rules"),
        400,
        "error.msg.classification.occupation.rules.sector.not.found");
    assertError(
        request(MAKER, TENANT_A)
            .contentType("application/json")
            .body("{\"riskLevel\":\"SEVERE\"}")
            .put(API + "/catalogs/industry/classes/211112/risk-level"),
        400,
        "error.msg.classification.risk.level.invalid");
  }

  @Test
  @Order(5)
  void tenantsNeverShareCatalogsOrCachedRiskLevels() {
    // Warm tenant A's cache first; tenant B must still read its own catalog.
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/classes/211121")
        .then()
        .statusCode(200)
        .body("riskLevel", equalTo("LOW"));
    assertError(
        request("mifos", TENANT_B).get(API + "/industry-catalog/classes/211121"),
        404,
        "error.msg.classification.catalog.unavailable");

    importCatalog(
            getFineractPort(),
            TENANT_B,
            "industry",
            "0002",
            ClassificationCatalogFixtures.scianSized(),
            "code,risk_level\n211121,HIGH\n")
        .then()
        .statusCode(200)
        .body("inserted", equalTo(2220))
        .body("activeEntries", equalTo(1200));
    request("mifos", TENANT_B)
        .get(API + "/industry-catalog/classes/211121")
        .then()
        .statusCode(200)
        .body("catalog.version", equalTo("0002"))
        .body("riskLevel", equalTo("HIGH"))
        .body("name", containsString("Actividad sintética"));
    request(READER, TENANT_A)
        .get(API + "/industry-catalog/classes/211121")
        .then()
        .statusCode(200)
        .body("catalog.version", equalTo("0001"))
        .body("riskLevel", equalTo("LOW"));
    String etagA =
        request(READER, TENANT_A).get(API + "/industry-catalog/sectors").getHeader("ETag");
    request("mifos", TENANT_B)
        .header("If-None-Match", etagA)
        .get(API + "/industry-catalog/sectors")
        .then()
        .statusCode(200)
        .body("", hasSize(20));
  }

  /**
   * Conditions: pinned Fineract image in Testcontainers, PostgreSQL 15, tenant B with the
   * SCIAN-sized synthetic catalog, sequential HTTPS requests from the test JVM, after 50 warm-up
   * requests. Uncached reads use a distinct query or limit each time; cached reads repeat them.
   */
  @Test
  @Order(6)
  void searchAndNavigationStayWithinTheLatencyTarget() throws Exception {
    var http = new Timed(TENANT_B);
    List<String> words =
        List.of("gas", "petroleo", "construccion", "mineria", "servicios", "maiz", "comercio");
    List<String> codes =
        List.of("21", "31", "48-49", "54", "211", "311", "322", "481", "2111", "3111", "4811");
    for (int i = 0; i < 50; i++) {
      http.get("/industry-catalog/classes/search?q=" + words.get(i % words.size()) + "&limit=25");
    }
    IntFunction<String> nameSearch =
        i ->
            "/industry-catalog/classes/search?q="
                + words.get(i % words.size())
                + "+sintetica&limit="
                + (1 + i % 50);
    IntFunction<String> codeSearch =
        i -> "/industry-catalog/classes/search?q=" + (11 + i % 83) + "&limit=" + (1 + i % 50);
    IntFunction<String> children =
        i -> "/industry-catalog/nodes/" + codes.get(i % codes.size()) + "/children";
    IntFunction<String> occupation =
        i -> "/occupations/search?q=" + (i % 2 == 0 ? "ing" : "22") + "&limit=" + (1 + i % 50);

    double nameUncached = http.p95(200, nameSearch);
    double nameCached = http.p95(200, nameSearch);
    double codeUncached = http.p95(200, codeSearch);
    double childrenAll = http.p95(200, children);
    LOG.info(
        "WEB-1571 p95 ms: name search uncached {} cached {}, code search {}, children {}",
        nameUncached,
        nameCached,
        codeUncached,
        childrenAll);
    assertThat(List.of(nameUncached, nameCached, codeUncached, childrenAll))
        .allSatisfy(p95 -> assertThat(p95).isLessThan(150.0));
    // Occupations are only installed in tenant A.
    var occupations = new Timed(TENANT_A);
    double occupationSearch = occupations.p95(100, occupation);
    LOG.info("WEB-1571 p95 ms: occupation search {}", occupationSearch);
    assertThat(occupationSearch).isLessThan(150.0);
  }

  // ------------------------------------------------------------------ helpers

  private static org.hamcrest.Matcher<String> not(String text) {
    return org.hamcrest.Matchers.not(containsString(text));
  }

  private static void makerChecker(boolean enabled) {
    String id = scalar(TENANT_A, "SELECT id FROM c_configuration WHERE name = 'maker-checker'");
    request("mifos", TENANT_A)
        .contentType("application/json")
        .body("{\"enabled\":" + enabled + "}")
        .put(API + "/configurations/" + id)
        .then()
        .statusCode(200);
  }

  static RequestSpecification request(String user, String tenant) {
    return given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .auth()
        .preemptive()
        .basic(user, "password")
        .header("Fineract-Platform-TenantId", tenant)
        .accept("application/json");
  }

  private static void assertError(Response response, int status, String code) {
    response
        .then()
        .log()
        .ifValidationFails()
        .statusCode(status)
        // Fineract's 404 mapper keeps a generic top-level code; the specific one is in errors.
        .body("errors[0].userMessageGlobalisationCode", equalTo(code));
  }

  static void cloneDefaultTenant(String tenant) {
    String database = "fineract_" + tenant;
    postgresCommand("createdb", "-U", "postgres", database);
    postgresCommand(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d "
            + database);
    postgresCommand(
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
          SELECT '%s', 'Classification catalog test tenant', 'UTC', id, id FROM connection
        """
            .formatted(database, tenant));
  }

  /** Recreates the pre-WEB-1571 schema in the clone and upgrades it with the full changelog. */
  private static void upgradeFromPreCatalogSchema(String database) {
    String history =
        """
        SELECT md5(string_agg(id || md5sum, ',' ORDER BY filename, author, id))
        FROM databasechangelog WHERE id NOT LIKE 'ss-118-%' AND id NOT LIKE 'ss-119-%'
        """;
    String before = psql(database, history);
    psql(
        database,
        """
        DROP VIEW v_client_economic_activity_extract;
        DROP TABLE m_economic_activity_proposed_ack, m_economic_activity_save, m_client_risk_profile_history,
          m_client_risk_profile, m_client_economic_activity, m_economic_activity_job_lock,
          m_economic_activity_profile_source, m_client_completeness_requirement,
          m_economic_activity_legacy_map, m_economic_activity_legacy_field;
        DELETE FROM m_permission WHERE entity_name IN ('CLIENTECONOMICACTIVITY', 'ECONOMICACTIVITY_CONGRUENCE', 'CLIENTRISKHIGH');
        DELETE FROM c_configuration WHERE name IN ('economic-activity-congruence-blocking',
          'economic-activity-risk-policy', 'economic-activity-legacy-read-only');
        DELETE FROM m_code_value WHERE code_id IN (SELECT id FROM m_code WHERE code_name = 'EMPLOYMENT_SENIORITY');
        DELETE FROM m_code WHERE code_name = 'EMPLOYMENT_SENIORITY';
        DELETE FROM m_external_event_configuration WHERE type = 'ClientRiskLevelChangedBusinessEvent';
        DELETE FROM job_run_history WHERE job_id IN (SELECT id FROM job WHERE short_name = 'EA_RISK');
        DELETE FROM job WHERE short_name = 'EA_RISK';
        ALTER TABLE m_legal_figure_shareholding DROP CONSTRAINT fk_lf_shares_industry_class,
          DROP CONSTRAINT fk_lf_shares_occupation;
        DROP TABLE m_classification_risk_change, m_classification_import, m_occupation_industry_rule,
          m_occupation, m_occupation_catalog, m_industry_node, m_industry_catalog,
          m_classification_catalog_lock;
        DELETE FROM m_permission WHERE entity_name IN ('CLASSIFICATION_CATALOG',
          'INDUSTRY_CLASS_RISK', 'OCCUPATION_RISK', 'OCCUPATION_INDUSTRY_RULE');
        DELETE FROM databasechangelog WHERE id LIKE 'ss-118-%' OR id LIKE 'ss-119-%';
        """);
    var liquibase = new SpringLiquibase();
    liquibase.setDataSource(
        new DriverManagerDataSource(
            postgres.getJdbcUrl().replace("/fineract_default?", "/" + database + "?"),
            postgres.getUsername(),
            postgres.getPassword()));
    liquibase.setChangeLog(
        "classpath:/db/changelog/tenant/module/savings/module-changelog-master.xml");
    try {
      liquibase.afterPropertiesSet();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    assertThat(psql(database, history)).isEqualTo(before);
    assertThat(psql(database, "SELECT count(*) FROM databasechangelog WHERE id LIKE 'ss-118-%'"))
        .isEqualTo("4");
    assertThat(
            psql(
                database,
                """
                SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'
                  AND table_name IN ('m_industry_catalog', 'm_industry_node', 'm_occupation_catalog',
                    'm_occupation', 'm_occupation_industry_rule', 'm_classification_import',
                    'm_classification_risk_change', 'm_classification_catalog_lock')
                """))
        .isEqualTo("8");
    assertThat(
            psql(
                database,
                "SELECT count(*) FROM m_permission WHERE entity_name IN ('CLASSIFICATION_CATALOG',"
                    + " 'INDUSTRY_CLASS_RISK', 'OCCUPATION_RISK', 'OCCUPATION_INDUSTRY_RULE')"))
        .isEqualTo("8");
  }

  static void sql(String tenant, String sql) {
    psql("fineract_" + tenant, "BEGIN; " + sql + ";\n COMMIT;");
  }

  static String scalar(String tenant, String sql) {
    return psql("fineract_" + tenant, sql);
  }

  static long id(String tenant, String sql) {
    return Long.parseLong(scalar(tenant, sql));
  }

  static String psql(String database, String sql) {
    return postgresCommand(
            "psql",
            "-U",
            "postgres",
            "-v",
            "ON_ERROR_STOP=1",
            "-tA",
            "-q",
            "-d",
            database,
            "-c",
            sql)
        .strip();
  }

  private static String postgresCommand(String... command) {
    try {
      var result = postgres.execInContainer(command);
      if (result.getExitCode() != 0) {
        throw new IllegalStateException(result.getStderr());
      }
      return result.getStdout();
    } catch (java.io.IOException ex) {
      throw new IllegalStateException(ex);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(ex);
    }
  }

  /** A lean HTTPS client, so measured latency is the server's and not the test framework's. */
  private static final class Timed {
    private final HttpClient client;
    private final String tenant;
    private final String authorization =
        "Basic "
            + Base64.getEncoder().encodeToString("mifos:password".getBytes(StandardCharsets.UTF_8));

    Timed(String tenant) throws Exception {
      this.tenant = tenant;
      var trustAll =
          new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          };
      var ssl = SSLContext.getInstance("TLS");
      ssl.init(null, new TrustManager[] {trustAll}, new SecureRandom());
      var parameters = new SSLParameters();
      parameters.setEndpointIdentificationAlgorithm("");
      client =
          HttpClient.newBuilder()
              .sslContext(ssl)
              .sslParameters(parameters)
              .connectTimeout(Duration.ofSeconds(10))
              .build();
    }

    long get(String path) throws Exception {
      var request =
          HttpRequest.newBuilder(URI.create("https://localhost:" + getFineractPort() + API + path))
              .header("Authorization", authorization)
              .header("Fineract-Platform-TenantId", tenant)
              .header("Accept", "application/json")
              .GET()
              .build();
      long start = System.nanoTime();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      long elapsed = System.nanoTime() - start;
      assertThat(response.statusCode()).as(path).isEqualTo(200);
      return elapsed;
    }

    double p95(int count, IntFunction<String> path) throws Exception {
      List<Long> samples = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        samples.add(get(path.apply(i)));
      }
      Collections.sort(samples);
      return Math.round(samples.get((int) Math.ceil(count * 0.95) - 1) / 10_000.0) / 100.0;
    }
  }
}
