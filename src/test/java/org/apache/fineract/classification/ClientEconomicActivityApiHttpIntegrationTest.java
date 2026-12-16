/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static org.apache.fineract.classification.ClassificationCatalogApiHttpIntegrationTest.*;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ClientEconomicActivityApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final Logger LOG =
      LoggerFactory.getLogger(ClientEconomicActivityApiHttpIntegrationTest.class);
  private static final String TENANT = "web1571ea";
  private static final String OTHER = "web1571other";
  private static final String API = "/fineract-provider/api/v1";
  private static final String ACTIVITY = API + "/clients/7501/economic-activity";
  private static final String ACK = ACTIVITY + "/congruence-acknowledgement";
  private static final String RISK = API + "/clients/7501/risk-profile";
  private static final String POPULAR = API + "/industry-catalog/classes/popular";
  private static final String PROFILE = "web1571_profile_fixture";
  private static final String MAKER = "economic-maker";
  private static final String CHECKER = "economic-checker";
  private static final String SIBLING = "economic-sibling";
  private static final String COMPLIANCE = "economic-compliance";
  private static long occupation;
  private static long occupation2;

  @BeforeAll
  static void fixtures() {
    for (String tenant : List.of(TENANT, OTHER)) {
      cloneDefaultTenant(tenant);
      sql(
          tenant,
          """
          UPDATE c_configuration SET enabled=true WHERE name='enable-business-date';
          INSERT INTO m_business_date (type, date, version, created_by, last_modified_by, created_on_utc, last_modified_on_utc)
            VALUES ('BUSINESS_DATE', DATE '2026-06-10', 1, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
              ('COB_DATE', DATE '2026-06-09', 1, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            ON CONFLICT (type) DO UPDATE SET date=EXCLUDED.date;
          """);
      request("mifos", "default")
          .queryParam("tenant", tenant)
          .get(API + "/legal-figure-test-tenant")
          .then()
          .statusCode(204);
    }
    sql(
        TENANT,
        """
        INSERT INTO m_office (id, parent_id, hierarchy, opening_date, name)
          VALUES (751, 1, '.1.751.', '2020-01-01', 'Activity branch'),
                 (752, 1, '.1.752.', '2020-01-01', 'Empty branch');
        INSERT INTO m_client (id, account_no, status_enum, office_id, firstname, lastname, fullname,
          display_name, legal_form_enum, activation_date, submittedon_date, date_of_birth,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by)
          VALUES (7501, 'WEB1571001', 300, 751, 'Fixture', 'Person', NULL, 'Fixture Person', 1, '2025-01-01', '2025-01-01', '1990-01-01', CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1),
                 (7502, 'WEB1571002', 300, 751, NULL, NULL, 'Fixture Company', 'Fixture Company', 2, '2025-01-01', '2025-01-01', '2020-01-01', CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1),
                 (7503, 'WEB1571003', 300, 752, 'Other', 'Person', NULL, 'Other Person', 1, '2025-01-01', '2025-01-01', '1990-01-01', CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1);
        UPDATE m_external_event_configuration SET enabled = true WHERE type = 'ClientRiskLevelChangedBusinessEvent';
        INSERT INTO m_role (name, description, is_disabled) VALUES
          ('Economic maker', 'Fixture', false), ('Economic checker', 'Fixture', false),
          ('Economic sibling', 'Fixture', false), ('Economic compliance', 'Fixture', false);
        INSERT INTO m_appuser (office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials, enabled,
          last_time_password_updated, password_never_expires)
          SELECT x.office, x.username, 'Test', 'User', u.password, x.username || '@example.test',
          false, true, true, true, true, CURRENT_DATE, true
          FROM m_appuser u CROSS JOIN (VALUES (751, 'economic-maker'), (1, 'economic-checker'),
            (752, 'economic-sibling'), (1, 'economic-compliance')) AS x(office, username)
          WHERE u.username = 'mifos';
        INSERT INTO m_appuser_role (appuser_id, role_id)
          SELECT u.id, r.id FROM m_appuser u JOIN m_role r ON LOWER(REPLACE(r.name, ' ', '-')) = u.username
          WHERE u.username LIKE 'economic-%';
        INSERT INTO m_role_permission (role_id, permission_id) SELECT r.id, p.id FROM m_role r JOIN m_permission p ON
          (r.name LIKE 'Economic %' AND p.code IN ('READ_CLIENTECONOMICACTIVITY', 'READ_CLIENT', 'READ_CLASSIFICATION_CATALOG'))
          OR (r.name = 'Economic maker' AND p.code IN ('UPDATE_CLIENTECONOMICACTIVITY', 'ACKNOWLEDGE_ECONOMICACTIVITY_CONGRUENCE'))
          OR (r.name IN ('Economic checker', 'Economic sibling') AND p.code IN
            ('UPDATE_CLIENTECONOMICACTIVITY_CHECKER', 'ACKNOWLEDGE_ECONOMICACTIVITY_CONGRUENCE_CHECKER'))
          OR (r.name = 'Economic compliance' AND p.code = 'NOTIFY_CLIENTRISKHIGH');
        """);
    String tenantId =
        ClassificationCatalogApiHttpIntegrationTest.psql(
            "fineract_tenants", "SELECT id FROM tenants WHERE identifier='" + TENANT + "'");
    sql(
        TENANT,
        "UPDATE job SET job_key = name || 'JobDetail' || "
            + tenantId
            + " || ' _ DEFAULT' WHERE short_name='EA_RISK'");
    importCatalog(getFineractPort(), TENANT, "industry", "0001", SCIAN, SCIAN_RISKS)
        .then()
        .statusCode(200);
    importCatalog(getFineractPort(), TENANT, "occupation", "0001", SINCO, SINCO_RISKS)
        .then()
        .statusCode(200);
    json(
            "mifos",
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":false},{\"sectorCode\":\"31-33\",\"allowed\":true}]}")
        .put(API + "/catalogs/occupation/major-groups/2/industry-rules")
        .then()
        .statusCode(200);
    occupation = id(TENANT, "SELECT id FROM m_occupation WHERE code='2271'");
    occupation2 = id(TENANT, "SELECT id FROM m_occupation WHERE code='2272'");
  }

  @Test
  @Order(1)
  void readOnlyPreviewValidationPermissionsAndExplicitMissingRisk() {
    get(ACTIVITY).then().statusCode(200).body("version", is(0)).body("occupation", nullValue());
    get(ACTIVITY + "/template")
        .then()
        .statusCode(200)
        .body("seniorityOptions", hasSize(3))
        .body("capabilities.transactionalRiskSourceConfigured", is(false));
    request(SIBLING, TENANT).get(ACTIVITY).then().statusCode(404);
    request("mifos", OTHER).get(ACTIVITY).then().statusCode(404);
    request(CHECKER, TENANT)
        .contentType("application/json")
        .body(payload(0, occupation, "211112", "Fixture"))
        .put(ACTIVITY)
        .then()
        .statusCode(403);
    assertError(put(0, occupation, "2111", "Fixture"), 400, "class.invalid");
    sql(TENANT, "UPDATE m_occupation SET is_active = false WHERE id=" + occupation2);
    assertError(put(0, occupation2, "211112", "Fixture"), 400, "occupation.invalid");
    sql(TENANT, "UPDATE m_occupation SET is_active = true WHERE id=" + occupation2);
    assertError(
        json(MAKER, payload(0, occupation, "211112", "Fixture").replace("0123456789", "123"))
            .put(ACTIVITY),
        400,
        "work.phone.invalid");
    preview(occupation, "211112")
        .then()
        .statusCode(200)
        .body("risk.activityRisk", is("HIGH"))
        .body("risk.occupationRisk", is("LOW"))
        .body("risk.overallRisk", nullValue())
        .body("risk.transactionalRiskStatus", is("SOURCE_UNAVAILABLE"))
        .body("congruence.status", is("INCOMPATIBLE"));
    assertThat(scalar(TENANT, "SELECT count(*) FROM m_client_risk_profile")).isEqualTo("0");
  }

  @Test
  @Order(2)
  void blockingAcknowledgesOnlyTheExactProposedPairAndVersion() {
    config("economic-activity-congruence-blocking", true);
    assertError(put(0, occupation, "211112", "Fixture"), 403, "congruence.not.acknowledged");
    confirm(0, occupation, "211112", MAKER)
        .then()
        .statusCode(200)
        .body("changes.proposed", is(true))
        .body("changes.version", is(0));
    get(ACTIVITY)
        .then()
        .statusCode(200)
        .body("version", is(0))
        .body("congruence.acknowledged", is(false));
    assertError(put(0, occupation2, "211112", "Fixture"), 403, "congruence.not.acknowledged");
    put(0, occupation, "211112", "Fixture")
        .then()
        .statusCode(200)
        .body("changes.version", is(1))
        .body("changes.congruence.acknowledged", is(true));
    get(ACTIVITY)
        .then()
        .statusCode(200)
        .body("version", is(1))
        .body("industryClass.path[0].code", is("21"))
        .body("industryClass.economicGroup", is("SECUNDARIA"))
        .body("workPhone", is("0123456789"))
        .body("lastModifiedByUsername", is(MAKER))
        .body("congruence.acknowledgement.acknowledgedOn", notNullValue());
    assertError(put(0, occupation, "211112", "Fixture"), 409, "version.stale");
    config("economic-activity-congruence-blocking", false);
    put(1, occupation2, "211112", "Fixture")
        .then()
        .statusCode(200)
        .body("changes.congruence.acknowledged", is(false));
    put(2, occupation2, "211111", "Fixture")
        .then()
        .statusCode(200)
        .body("changes.congruence.acknowledged", is(false));
    get(API + "/clients/7501/completeness").then().statusCode(200).body("percentage", is(75));
    confirm(3, occupation2, "211111", MAKER)
        .then()
        .statusCode(200)
        .body("changes.proposed", is(false));
    get(API + "/clients/7501/completeness").then().statusCode(200).body("percentage", is(100));
    json(MAKER, payload(0, occupation, "311110", "Company"))
        .put(API + "/clients/7502/economic-activity")
        .then()
        .statusCode(200)
        .body("changes.version", is(1));
  }

  @Test
  @Order(3)
  void committedTransactionalChangesUseNativeEventsAndKeepHistoryAndNotificationsIdempotent() {
    json(
            "mifos",
            """
        {"datatableName":"web1571_profile_fixture","apptableName":"m_client","entitySubType":"Person",
        "multiRow":false,"columns":[{"name":"approved_risk","type":"String","length":15,"mandatory":false},
        {"name":"income","type":"Decimal","mandatory":false},{"name":"funds","type":"String","length":40,"mandatory":false}]}
        """)
        .post(API + "/datatables")
        .then()
        .statusCode(200);
    sql(
        TENANT,
        """
        UPDATE m_economic_activity_profile_source SET risk_table='web1571_profile_fixture', risk_column='approved_risk',
          low_value='L', medium_value='M', high_value='H', income_table='web1571_profile_fixture',
          income_column='income', funds_table='web1571_profile_fixture', funds_column='funds' WHERE legal_form=1;
        """);
    json("mifos", "{\"approved_risk\":\"M\",\"income\":5500.50,\"funds\":\"Fixture wages\"}")
        .post(API + "/datatables/" + PROFILE + "/7501")
        .then()
        .statusCode(200);
    get(RISK)
        .then()
        .statusCode(200)
        .body("risk.transactionalRisk", is("MEDIUM"))
        .body("risk.overallRisk", is("MEDIUM"))
        .body("risk.calculationSource", is("TRANSACTIONAL"));
    get(ACTIVITY).then().statusCode(200).body("sourceOfFunds", is("Fixture wages"));
    var proposed = preview(occupation, "211112");
    proposed.then().statusCode(200).body("risk.overallRisk", is("HIGH"));
    assertThat(history()).isEqualTo(1);
    String next = payload(4, occupation, "211112", "Changed employer");
    json(MAKER, next)
        .header("Idempotency-Key", "web1571-activity-once")
        .put(ACTIVITY)
        .then()
        .statusCode(200)
        .body("changes.riskProfile.overallRisk", is("HIGH"));
    json(MAKER, next)
        .header("Idempotency-Key", "web1571-activity-once")
        .put(ACTIVITY)
        .then()
        .statusCode(200);
    get(RISK).then().statusCode(200).body("risk.overallRisk", is("HIGH"));
    assertThat(history()).isEqualTo(2);
    assertThat(
            scalar(
                TENANT,
                "SELECT count(*) FROM m_external_event WHERE type='ClientRiskLevelChangedBusinessEvent'"))
        .isEqualTo("2");
    assertThat(
            scalar(
                TENANT,
                "SELECT count(*) FROM notification_generator WHERE action='CLIENT_RISK_HIGH'"))
        .isEqualTo("1");
    json("mifos", "{\"approved_risk\":\"L\"}")
        .put(API + "/datatables/" + PROFILE + "/7501")
        .then()
        .statusCode(200);
    get(RISK)
        .then()
        .statusCode(200)
        .body("risk.transactionalRisk", is("LOW"))
        .body("risk.overallRisk", is("HIGH"));
    assertThat(history()).isEqualTo(2);
    assertThat(
            scalar(
                TENANT,
                "SELECT industry_class_code || ':' || occupation_code || ':' || overall_risk "
                    + "FROM v_client_economic_activity_extract WHERE client_id=7501"))
        .isEqualTo("211112:2271:HIGH");
  }

  @Test
  @Order(4)
  void makerCheckerAndConcurrentUpdatesDoNotOverwriteTheCommittedRecord() throws Exception {
    config("maker-checker", true);
    sql(
        TENANT,
        "UPDATE m_permission SET can_maker_checker=true WHERE code IN "
            + "('UPDATE_CLIENTECONOMICACTIVITY','ACKNOWLEDGE_ECONOMICACTIVITY_CONGRUENCE')");
    try {
      var pending = put(5, occupation, "311110", "Pending");
      pending.then().statusCode(200).body("commandId", notNullValue());
      long commandId = pending.jsonPath().getLong("commandId");
      get(ACTIVITY).then().body("version", is(5));
      assertThat(history()).isEqualTo(2);
      json(SIBLING, "{}")
          .queryParam("command", "approve")
          .post(API + "/makercheckers/" + commandId)
          .then()
          .statusCode(404);
      json(CHECKER, "{}")
          .queryParam("command", "approve")
          .post(API + "/makercheckers/" + commandId)
          .then()
          .statusCode(200);
      assertThat(history()).isEqualTo(3);
      var rejected = confirm(6, occupation, "211112", MAKER);
      rejected.then().statusCode(200).body("commandId", notNullValue());
      json(CHECKER, "{}")
          .queryParam("command", "reject")
          .post(API + "/makercheckers/" + rejected.jsonPath().getLong("commandId"))
          .then()
          .statusCode(200);
      preview(occupation, "211112").then().body("congruence.acknowledged", is(false));
      var confirmation = confirm(6, occupation, "211112", MAKER);
      confirmation.then().statusCode(200).body("commandId", notNullValue());
      json(CHECKER, "{}")
          .queryParam("command", "approve")
          .post(API + "/makercheckers/" + confirmation.jsonPath().getLong("commandId"))
          .then()
          .statusCode(200);
      int makerId =
          Math.toIntExact(id(TENANT, "SELECT id FROM m_appuser WHERE username='" + MAKER + "'"));
      preview(occupation, "211112")
          .then()
          .statusCode(200)
          .body("congruence.acknowledgement.userId", is(makerId));
      assertThat(history()).isEqualTo(3);

    } finally {
      config("maker-checker", false);
    }
    var first = CompletableFuture.supplyAsync(() -> put(6, occupation, "311110", "Concurrent A"));
    var second = CompletableFuture.supplyAsync(() -> put(6, occupation, "311110", "Concurrent B"));
    assertThat(
            List.of(
                first.get(20, TimeUnit.SECONDS).statusCode(),
                second.get(20, TimeUnit.SECONDS).statusCode()))
        .containsExactlyInAnyOrder(200, 409);
    get(ACTIVITY).then().statusCode(200).body("version", is(7));
  }

  @Test
  @Order(5)
  void countsHistoricalSavesByBranchAndFallsBackWithinTheTenant() {
    sql(
        TENANT,
        """
        INSERT INTO m_economic_activity_save (office_id, industry_class_id, business_date)
        SELECT 751, n.id, d.day FROM m_industry_node n CROSS JOIN
          (VALUES (DATE '2026-06-10' - 180), (DATE '2026-06-10' + 1)) AS d(day)
          CROSS JOIN generate_series(1,10)
        WHERE n.code='111110';
        """);

    request(MAKER, TENANT)
        .get(POPULAR)
        .then()
        .statusCode(200)
        .body("officeId", is(751))
        .body("institutionFallback", is(false))
        .body("items[0].code", is("211112"));
    request(SIBLING, TENANT)
        .get(POPULAR)
        .then()
        .statusCode(200)
        .body("institutionFallback", is(true))
        .body("items[0].code", is("211112"));
    request(SIBLING, TENANT).queryParam("officeId", 751).get(POPULAR).then().statusCode(403);
    request("mifos", OTHER).get(POPULAR).then().statusCode(200).body("items", hasSize(0));
    assertThat(
            id(
                TENANT,
                "SELECT count(*) FROM m_economic_activity_save WHERE office_id=751 "
                    + "AND business_date=DATE '2026-06-10'"))
        .isEqualTo(7);
  }

  @Test
  @Order(6)
  void nativeJobRescoresOnlyChangedReferencesAndReusesThePersistedCursor()
      throws InterruptedException {
    sql(
        TENANT,
        """
        UPDATE m_classification_risk_change SET processed_on=CURRENT_TIMESTAMP;
        """);
    json("mifos", "{\"riskLevel\":\"MEDIUM\"}")
        .put(API + "/catalogs/industry/classes/311110/risk-level")
        .then()
        .statusCode(200);
    sql(
        TENANT,
        """
        UPDATE m_classification_risk_change SET last_client_id=7500 WHERE processed_on IS NULL;
        """);
    assertThat(runRescoreJob()).isEqualTo("success");
    assertThat(
            id(
                TENANT,
                "SELECT count(*) FROM m_classification_risk_change WHERE processed_on IS NULL"))
        .isZero();
    get(RISK)
        .then()
        .statusCode(200)
        .body("risk.overallRisk", is("MEDIUM"))
        .body("risk.calculationSource", is("CATALOG"));
    assertThat(history()).isEqualTo(4);
    assertThat(
            scalar(
                TENANT,
                "SELECT last_client_id FROM m_classification_risk_change ORDER BY id DESC LIMIT 1"))
        .isEqualTo("7502");
  }

  @Test
  @Order(7)
  void reconcilesOnlyExactApprovedLegacyValuesAndProtectsThemAtCutover() {
    json(
            "mifos",
            """
        {"datatableName":"client_socioeconomic_information","apptableName":"m_client","entitySubType":"Person",
        "multiRow":false,"columns":[{"name":"occupation","type":"String","length":100,"mandatory":false},
        {"name":"economic_activity","type":"String","length":150,"mandatory":false},
        {"name":"company_where_you_work","type":"String","length":150,"mandatory":false},
        {"name":"work_phone","type":"String","length":30,"mandatory":false},
        {"name":"number_of_economic_dependents","type":"Number","mandatory":false},
        {"name":"average_monthly_income","type":"Decimal","mandatory":false}]}
        """)
        .post(API + "/datatables")
        .then()
        .statusCode(200);
    String data = API + "/datatables/client_socioeconomic_information/7503";
    String legacy = API + "/clients/7503/economic-activity/legacy";
    json("mifos", "{\"occupation\":\"Fixture occupation\",\"economic_activity\":\"Sector 21\"}")
        .post(data)
        .then()
        .statusCode(200);
    sql(
        TENANT,
        """
        INSERT INTO m_economic_activity_legacy_map (legal_form, field_key, legacy_value,
          occupation_id, approved_by, approved_on)
        SELECT 1, 'occupation', 'Fixture occupation', o.id, u.id, CURRENT_TIMESTAMP
          FROM m_occupation o CROSS JOIN m_appuser u WHERE o.code='2271' AND u.username='mifos';
        """);
    get(legacy)
        .then()
        .statusCode(200)
        .body("status", is("UNMAPPED"))
        .body("industryClassCode", nullValue());
    json("mifos", "{\"economic_activity\":\"Fixture precise activity\"}")
        .put(data)
        .then()
        .statusCode(200);
    sql(
        TENANT,
        """
        INSERT INTO m_economic_activity_legacy_map (legal_form, field_key, legacy_value,
          industry_class_id, approved_by, approved_on)
        SELECT 1, 'industryClass', 'Fixture precise activity', n.id, u.id, CURRENT_TIMESTAMP
          FROM m_industry_node n CROSS JOIN m_appuser u WHERE n.code IN ('211112','211111') AND u.username='mifos';
        """);
    get(legacy).then().statusCode(200).body("status", is("AMBIGUOUS"));
    sql(
        TENANT,
        """
        DELETE FROM m_economic_activity_legacy_map WHERE industry_class_id IN
          (SELECT id FROM m_industry_node WHERE code='211111');
        """);
    get(legacy)
        .then()
        .statusCode(200)
        .body("status", is("MAPPED"))
        .body("industryClassCode", is("211112"));
    config("economic-activity-legacy-read-only", true);
    assertError(
        json("mifos", "{\"economic_activity\":\"Replacement\"}").put(data),
        409,
        "legacy.read.only");
    json("mifos", "{\"average_monthly_income\":5500.50}").put(data).then().statusCode(200);
    request("mifos", TENANT)
        .queryParam("afterClientId", 7502)
        .get(API + "/economic-activity-migration")
        .then()
        .statusCode(200)
        .body("items[0].clientId", is(7503))
        .body("items[0].readOnly", is(true));
    json("mifos", payload(0, occupation, "211112", "Reviewed legacy activity"))
        .put(API + "/clients/7503/economic-activity")
        .then()
        .statusCode(200);
    get(legacy).then().statusCode(200).body("status", is("ALREADY_SELECTED"));
    assertThat(
            scalar(
                TENANT,
                "SELECT economic_activity FROM client_socioeconomic_information WHERE client_id=7503"))
        .isEqualTo("Fixture precise activity");
  }

  @Test
  @Order(8)
  void measuresTheIndexedRescoreSelectionAgainstOneHundredThousandClients() {
    sql(
        TENANT,
        """
        INSERT INTO m_client (id, account_no, status_enum, office_id, firstname, lastname,
          display_name, legal_form_enum, activation_date, submittedon_date,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by)
        SELECT id, 'EA/' || id, 300, 751, 'Synthetic', 'Fixture', 'Synthetic Fixture', 1, DATE '2025-01-01', DATE '2025-01-01',
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
          FROM generate_series(800001,900000) AS id;
        INSERT INTO m_client_economic_activity (client_id, occupation_id, industry_class_id, version,
          created_by, created_on, lastmodified_by, lastmodified_on)
        SELECT c.id, o.id, n.id, 1, u.id, CURRENT_TIMESTAMP, u.id, CURRENT_TIMESTAMP
          FROM m_client c CROSS JOIN m_occupation o CROSS JOIN m_industry_node n CROSS JOIN m_appuser u
          WHERE c.id BETWEEN 800001 AND 900000 AND o.code=(CASE WHEN c.id % 500 = 0 THEN '2271' ELSE '2272' END)
           AND n.code=(CASE WHEN c.id % 500 = 0 THEN '211112' ELSE '481111' END) AND u.username='mifos';
        ANALYZE m_client_economic_activity;
        """);
    String plan =
        scalar(
            TENANT,
            """
        EXPLAIN (ANALYZE, BUFFERS) SELECT client_id FROM m_client_economic_activity
          WHERE industry_class_id = %d AND client_id > 850000 ORDER BY client_id LIMIT 50
        """
                .formatted(id(TENANT, "SELECT id FROM m_industry_node WHERE code='211112'")));
    assertThat(plan).contains("idx_ea_class_client", "rows=50", "Execution Time");
    LOG.info("WEB-1571 BE-02 bounded selection on 100,000 synthetic clients: {}", plan);
    var samples = new java.util.ArrayList<Long>();
    for (int index = 0; index < 30; index++) {
      long start = System.nanoTime();
      preview(occupation, "211112").then().statusCode(200);
      if (index >= 5) {
        samples.add(System.nanoTime() - start);
      }
    }
    samples.sort(null);
    LOG.info("WEB-1571 BE-02 preview p95 ms: {}", samples.get(23) / 1_000_000.0);
  }

  @Test
  @Order(9)
  void interruptedCatalogRescoreCommitsCompletedPagesAndResumesFromTheCheckpoint()
      throws InterruptedException {
    sql(
        TENANT,
        """
        CREATE FUNCTION web1571_fail_risk_page() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN
            IF NEW.client_id = 825500 THEN RAISE EXCEPTION 'Synthetic rescore interruption'; END IF;
            RETURN NEW;
          END;
        $$;
        CREATE TRIGGER web1571_fail_risk_page BEFORE INSERT ON m_client_risk_profile
          FOR EACH ROW EXECUTE FUNCTION web1571_fail_risk_page();
        """);
    json("mifos", "{\"riskLevel\":\"LOW\"}")
        .put(API + "/catalogs/industry/classes/211112/risk-level")
        .then()
        .statusCode(200);
    try {
      assertThat(runRescoreJob()).isEqualTo("failed");
      assertThat(
              id(
                  TENANT,
                  "SELECT last_client_id FROM m_classification_risk_change WHERE processed_on IS NULL"))
          .isBetween(824000L, 825000L);
      assertThat(
              id(
                  TENANT,
                  "SELECT count(*) FROM m_client_risk_profile WHERE client_id BETWEEN 800001 AND 900000"))
          .isBetween(49L, 50L);
    } finally {
      sql(
          TENANT,
          """
          DROP TRIGGER web1571_fail_risk_page ON m_client_risk_profile;
          DROP FUNCTION web1571_fail_risk_page();
          """);
    }
    assertThat(runRescoreJob()).isEqualTo("success");
    assertThat(
            id(
                TENANT,
                "SELECT count(*) FROM m_client_risk_profile WHERE client_id BETWEEN 800001 AND 900000"))
        .isEqualTo(200);
    assertThat(
            id(
                TENANT,
                "SELECT count(*) FROM m_classification_risk_change WHERE processed_on IS NULL"))
        .isZero();
  }

  private static String runRescoreJob() throws InterruptedException {
    String job = scalar(TENANT, "SELECT id FROM job WHERE short_name='EA_RISK'");
    String previous =
        scalar(TENANT, "SELECT COALESCE(MAX(id), 0) FROM job_run_history WHERE job_id=" + job);
    json("mifos", "{}")
        .queryParam("command", "executeJob")
        .post(API + "/jobs/" + job)
        .then()
        .statusCode(202);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    do {
      String status =
          scalar(
              TENANT,
              "SELECT LOWER(status) FROM job_run_history WHERE job_id="
                  + job
                  + " AND id > "
                  + previous
                  + " ORDER BY id DESC LIMIT 1");
      if (!status.isEmpty()) {
        return status;
      }
      Thread.sleep(250);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Client risk rescoring did not finish.");
  }

  private static Response get(String endpoint) {
    return request("mifos", TENANT).get(endpoint);
  }

  private static RequestSpecification json(String user, String body) {
    return request(user, TENANT).contentType("application/json").body(body);
  }

  private static Response put(long version, long occupationId, String code, String employer) {
    return json(MAKER, payload(version, occupationId, code, employer)).put(ACTIVITY);
  }

  private static String payload(long version, long occupationId, String code, String employer) {
    return """
        {"expectedVersion":%d,"occupationId":%d,"industryClassCode":"%s",
        "employerName":"%s","workPhone":"0123456789","economicDependents":2}
        """
        .formatted(version, occupationId, code, employer);
  }

  private static Response confirm(long version, long occupationId, String code, String user) {
    return json(
            user,
            """
        {"expectedVersion":%d,"occupationId":%d,"industryClassCode":"%s"}
        """
                .formatted(version, occupationId, code))
        .post(ACK);
  }

  private static Response preview(long occupationId, String code) {
    return request("mifos", TENANT)
        .queryParam("preview", true)
        .queryParam("occupationId", occupationId)
        .queryParam("industryClassCode", code)
        .get(RISK);
  }

  private static void config(String name, boolean enabled) {
    String id = scalar(TENANT, "SELECT id FROM c_configuration WHERE name='" + name + "'");
    json("mifos", "{\"enabled\":" + enabled + "}")
        .put(API + "/configurations/" + id)
        .then()
        .statusCode(200);
  }

  private static void assertError(Response response, int status, String code) {
    String prefix = "error.msg.economic.activity.";
    response.then().statusCode(status);
    if (status == 400) {
      response.then().body("errors[0].userMessageGlobalisationCode", is(prefix + code));
    } else {
      response.then().body("userMessageGlobalisationCode", is(prefix + code));
    }
  }

  private static long history() {
    return id(TENANT, "SELECT count(*) FROM m_client_risk_profile_history WHERE client_id=7501");
  }
}
