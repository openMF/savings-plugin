/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static io.restassured.RestAssured.given;
import static org.apache.fineract.legalfigure.LegalFigure.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;

import com.google.gson.JsonObject;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import liquibase.integration.spring.SpringLiquibase;
import org.apache.fineract.classification.ClassificationCatalogFixtures;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class LegalFigureApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final String TENANT = "web1572";
  private static final String DATABASE = "fineract_web1572";
  private static final String API = "/fineract-provider/api/v1";
  private static final long COMPANY = 9157201;
  private static final long OWNERSHIP_COMPANY = 9157202;
  private static final long CHECKER_COMPANY = 9157203;
  private static final long BOARD_COMPANY = 9157204;
  private static final long ADDRESS_COMPANY = 9157205;
  private static final long LINKED_CLIENT = 9157206;
  private static final long EXTERNAL_CLIENT = 9157207;
  private static final long BRANCH_COMPANY = 9157208;
  private static final String SECOND_RFC = "XARN9801011Z1";
  private static final String MAKER = "legal-figure-maker";
  private static final String CHECKER = "legal-figure-checker";
  private static final String OUTSIDE = "legal-figure-outside";
  // Ids of a synthetic SCIAN class and SINCO occupation imported through the WEB-1571 API.
  private static long industryClassId;
  private static long occupationId;

  @BeforeAll
  static void seed() throws Exception {
    postgresCommand("createdb", "-U", "postgres", DATABASE);
    postgresCommand(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d "
            + DATABASE);
    upgradeClonedBaseline();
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
          SELECT c.* FROM tenant_server_connections c JOIN tenants t ON t.oltp_id=c.id
          WHERE t.identifier='default'
        ), connection AS (
          INSERT INTO tenant_server_connections (schema_server,schema_name,schema_server_port,
            schema_username,schema_password,schema_connection_parameters,master_password_hash,
            pool_initial_size,pool_min_idle,pool_max_active,auto_update)
          SELECT schema_server,'fineract_web1572',schema_server_port,schema_username,schema_password,
            schema_connection_parameters,master_password_hash,1,1,8,auto_update FROM source RETURNING id
        )
        INSERT INTO tenants (identifier,name,timezone_id,oltp_id,report_id)
          SELECT 'web1572','Legal figure test tenant','UTC',id,id FROM connection
        """);
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("tenant", TENANT)
        .get(API + "/legal-figure-test-tenant")
        .then()
        .statusCode(204);
    executeSql(
        """
        UPDATE c_configuration SET enabled=true WHERE name='enable-business-date';
        INSERT INTO m_business_date(type, date, version, created_by, last_modified_by, created_on_utc, last_modified_on_utc)
        VALUES ('BUSINESS_DATE', DATE '2026-12-14', 0, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
          ('COB_DATE', DATE '2026-12-13', 0, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        ON CONFLICT (type) DO UPDATE SET date=EXCLUDED.date;
        INSERT INTO m_office (id, parent_id, hierarchy, name, opening_date)
        VALUES (9157210, 1, '.1.9157210.', 'Legal figure fixture office', DATE '2020-01-01');

        INSERT INTO m_client (id, account_no, status_enum, office_id, firstname, lastname, fullname,
          display_name, submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by)
        SELECT n, n::text, 300, CASE WHEN n=9157208 THEN 9157210 ELSE 1 END,
          CASE WHEN n >= 9157206 THEN 'Anaïs' END,
          CASE WHEN n >= 9157206 THEN 'Zárate' END,
          CASE WHEN n < 9157206 OR n=9157208 THEN 'Test Company ' || n END,
          'WEB-1572 Synthetic ' || n, DATE '2020-01-01', DATE '2020-01-01', 1,
          CASE WHEN n IN (9157206, 9157207) THEN 1 ELSE 2 END, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        FROM generate_series(9157201, 9157208) n;

        INSERT INTO m_client_identifier(client_id, document_type_id, document_key, status, active,
          created_by, last_modified_by, created_on_utc, last_modified_on_utc)
        SELECT 9157206, cv.id, 'ZAXA900228AB5', 200, 1, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
        FROM m_code_value cv JOIN m_code c ON c.id=cv.code_id
        WHERE c.code_name='Customer Identifier' AND cv.code_value='RFC';

        INSERT INTO m_role(name,description,is_disabled) VALUES
          ('Legal figure fixture maker','WEB-1572', false),
          ('Legal figure fixture checker','WEB-1572', false);
        INSERT INTO m_appuser(office_id,username,firstname,lastname,password,email,
          firsttime_login_remaining,nonexpired,nonlocked,nonexpired_credentials,enabled,
          last_time_password_updated,password_never_expires)
        SELECT roles.office_id,roles.username,'Test','User',u.password,roles.username || '@example.test',
          false,true,true,true,true,CURRENT_DATE,true FROM m_appuser u CROSS JOIN
          (VALUES (1,'legal-figure-maker'),(1,'legal-figure-checker'),(9157210,'legal-figure-outside'))
            AS roles(office_id,username)
        WHERE u.username='mifos';
        INSERT INTO m_appuser_role(appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u CROSS JOIN m_role r
        WHERE (u.username='legal-figure-maker' AND r.name='Legal figure fixture maker')
          OR (u.username IN ('legal-figure-checker','legal-figure-outside')
            AND r.name='Legal figure fixture checker')
          OR (u.username='legal-figure-outside' AND r.name='Legal figure fixture maker');
        INSERT INTO m_role_permission(role_id,permission_id)
        SELECT r.id,p.id FROM m_role r CROSS JOIN m_permission p
        WHERE (r.name='Legal figure fixture maker'
            AND p.code IN ('READ_CLIENT','CREATE_LEGALFIGURE','UPDATE_LEGALFIGURE','DELETE_LEGALFIGURE'))
          OR (r.name='Legal figure fixture checker' AND p.code IN ('CREATE_LEGALFIGURE_CHECKER',
            'UPDATE_LEGALFIGURE_CHECKER','DELETE_LEGALFIGURE_CHECKER','READ_CLIENT','READ_LEGALFIGURE'));

        INSERT INTO m_geo_state (id,country_id,name) VALUES ('99','MX','Fixture State');
        INSERT INTO m_geo_municipality (id,state_id,name,name_search)
          VALUES ('99001','99','Fixture Municipality','fixture municipality');
        INSERT INTO m_geo_city (id,municipality_id,name) VALUES ('99001001','99001','Fixture City');
        INSERT INTO m_geo_settlement (id,city_id,name,settlement_type,postal_code)
          VALUES ('990010010001','99001001','Fixture Settlement','Fixture','99991');
        """);
    ClassificationCatalogFixtures.importInto(getFineractPort(), TENANT);
    industryClassId = Long.parseLong(query("SELECT id FROM m_industry_node WHERE code='211112'"));
    occupationId = Long.parseLong(query("SELECT id FROM m_occupation WHERE code='2271'"));
  }

  private static void upgradeClonedBaseline() throws Exception {
    String historicalChanges =
        query(
            """
        SELECT md5(string_agg(id || md5sum, ',' ORDER BY filename, author, id))
        FROM databasechangelog WHERE id NOT LIKE 'ss-116-%' AND id NOT LIKE 'ss-117-%'
          AND id <> 'ss-118-legal-figure-catalog-keys'
        """);
    // The fresh install above has installed BE-01 and BE-02. Recreate the pre-feature state in the
    // isolated clone and exercise upgrading the full current changelog with existing tenant data.
    query(
        """
        DROP TABLE m_legal_figure_migration_source, m_legal_figure_migration_item,
          m_legal_figure_migration_run, m_legal_figure_migration_lock, m_legal_figure_document_alert;
        DROP INDEX idx_lf_identifier_key;
        DELETE FROM job WHERE short_name='LF_DOCS';
        DELETE FROM m_external_event_configuration WHERE type LIKE 'LegalFigure%BusinessEvent';
        DELETE FROM m_permission WHERE entity_name IN ('LEGALFIGUREDOCUMENT','LEGALFIGUREMIGRATION');
        DELETE FROM databasechangelog WHERE id LIKE 'ss-117-%';
        DROP TABLE m_legal_figure_history, m_legal_figure_identification, m_legal_figure_position,
          m_legal_figure_power_of_attorney, m_legal_figure_control_criterion, m_legal_figure_shareholding,
          m_client_legal_figure_role, m_client_legal_figure;
        DROP FUNCTION reject_legal_figure_history_change();
        ALTER TABLE m_client DROP COLUMN total_shares;
        DELETE FROM m_code_value WHERE code_id IN
          (SELECT id FROM m_code WHERE code_name IN ('LEGAL_FIGURE_REMOVAL_REASON','BOARD_POSITION','EXECUTIVE_POSITION'));
        DELETE FROM m_code WHERE code_name IN ('LEGAL_FIGURE_REMOVAL_REASON','BOARD_POSITION','EXECUTIVE_POSITION');
        DELETE FROM m_code_value WHERE order_position BETWEEN 90 AND 96
          AND code_value IN ('INE','PASAPORTE','CEDULA PROFESIONAL','CARTILLA MILITAR','MATRICULA CONSULAR','RFC','CURP')
          AND code_id IN (SELECT id FROM m_code WHERE code_name='Customer Identifier');
        DELETE FROM m_permission WHERE entity_name IN ('LEGALFIGURE','LEGALFIGURECAPITAL');
        DELETE FROM databasechangelog WHERE id LIKE 'ss-116-%';
        DELETE FROM databasechangelog WHERE id = 'ss-118-legal-figure-catalog-keys';
        """);
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl().replace("/fineract_default?", "/" + DATABASE + "?"),
            postgres.getUsername(),
            postgres.getPassword());
    var liquibase = new SpringLiquibase();
    liquibase.setDataSource(source);
    liquibase.setChangeLog(
        "classpath:/db/changelog/tenant/module/savings/module-changelog-master.xml");
    liquibase.afterPropertiesSet();
    assertThat(
            query(
                """
        SELECT md5(string_agg(id || md5sum, ',' ORDER BY filename, author, id))
        FROM databasechangelog WHERE id NOT LIKE 'ss-116-%' AND id NOT LIKE 'ss-117-%'
          AND id <> 'ss-118-legal-figure-catalog-keys'
        """))
        .isEqualTo(historicalChanges);
    assertThat(
            query(
                """
        SELECT count(*) FROM information_schema.tables WHERE table_schema='public'
          AND (table_name LIKE 'm_legal_figure_%' OR table_name LIKE 'm_client_legal_figure%')
        """))
        .isEqualTo("13");
    assertThat(
            query(
                """
        SELECT count(*) FROM pg_indexes
        WHERE schemaname = 'public' AND indexname = 'idx_lf_identifier_key'
        """))
        .isEqualTo("1");
    assertThat(
            query(
                """
        SELECT (SELECT count(*) FROM job WHERE short_name='LF_DOCS' AND is_active=false)
          + (SELECT count(*) FROM m_external_event_configuration
              WHERE type LIKE 'LegalFigure%BusinessEvent' AND enabled=false)
        """))
        .isEqualTo("4");
    // WEB-1571 re-adds the shareholding catalog keys to the recreated table.
    assertThat(
            query(
                """
        SELECT count(*) FROM information_schema.table_constraints
        WHERE table_name = 'm_legal_figure_shareholding'
          AND constraint_name IN ('fk_lf_shares_industry_class', 'fk_lf_shares_occupation')
        """))
        .isEqualTo("2");
  }

  @Test
  void validatesCompanyScopeLinkingRolesCatalogsAndIdentity() {
    var body = natural(Set.of(BOARD_MEMBER), LegalFigureInputTest.NATURAL_RFC);
    SavingsTestUtils.requestSpec(getFineractPort())
        .contentType("application/json")
        .body(body.toString())
        .post(root(COMPANY))
        .then()
        .statusCode(401);
    post(CHECKER, COMPANY, body).then().statusCode(403);
    assertError(post("mifos", LINKED_CLIENT, body), 400, "company.entity.required");
    var wrongOffice = natural(Set.of(BOARD_MEMBER), LegalFigureInputTest.NATURAL_RFC);
    wrongOffice.addProperty("linkedClientId", LINKED_CLIENT);
    post(OUTSIDE, COMPANY, body).then().statusCode(404);
    post(OUTSIDE, BRANCH_COMPANY, wrongOffice).then().statusCode(404);
    var missing = wrongOffice.deepCopy();
    missing.addProperty("linkedClientId", 999999999);
    post("mifos", COMPANY, missing).then().statusCode(404);
    var mismatch = wrongOffice.deepCopy();
    mismatch.addProperty("firstName", "Different Name");
    assertError(post("mifos", COMPANY, mismatch), 400, "linked.client.identity.mismatch");
    var mexican = body.deepCopy();
    mexican.addProperty("nationalityId", code("NACIONALIDAD", "MEXICANA"));
    assertError(post("mifos", COMPANY, mexican), 400, "curp.required.for.nationality");
    var invalidCatalog = body.deepCopy();
    invalidCatalog.getAsJsonObject("position").addProperty("boardPositionId", 99999999);
    assertError(post("mifos", COMPANY, invalidCatalog), 400, "catalog.invalid");
    var expired = body.deepCopy();
    var identification = expired.getAsJsonObject("identification");
    identification.addProperty("idTypeId", code("Customer Identifier", "PASAPORTE"));
    identification.addProperty("expiryDate", "2000-01-01");
    assertError(post("mifos", COMPANY, expired), 400, "identification.expired");
    var expiring = expired.deepCopy();
    expiring
        .getAsJsonObject("identification")
        .addProperty("expiryDate", LegalFigureInputTest.TODAY.plusDays(12).toString());
    expiring.addProperty("linkedClientId", LINKED_CLIENT);
    var creation = post("mifos", COMPANY, expiring);
    creation.then().statusCode(200).body("changes.warnings[0].days", equalTo(12));
    long id = resourceId(creation);
    assertError(post("mifos", COMPANY, body), 409, "duplicate.rfc");
    var update = natural(Set.of(EXECUTIVE), LegalFigureInputTest.NATURAL_RFC);
    update.addProperty("version", 0);
    update.addProperty("linkedClientId", LINKED_CLIENT);
    update
        .getAsJsonObject("position")
        .addProperty("executivePositionId", code("EXECUTIVE_POSITION", "GENERAL_DIRECTOR"));
    request("mifos", update)
        .put(root(COMPANY) + "/" + id)
        .then()
        .statusCode(200)
        .body("changes.version", equalTo(1));
    assertThat(
            query(
                "SELECT board_position_cv_id IS NULL FROM m_legal_figure_position WHERE figure_id="
                    + id))
        .isEqualTo("t");
    assertThat(
            query(
                "SELECT changes_json FROM m_legal_figure_history WHERE figure_id="
                    + id
                    + " AND action='UPDATED'"))
        .contains("position.boardPositionId", "BOARD_MEMBER");

    body.addProperty("version", 0);
    request("mifos", body).put(root(OWNERSHIP_COMPANY) + "/" + id).then().statusCode(404);
    // The same authenticated administrator cannot see this relationship in the other tenant.
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .body(body.toString())
        .put(root(COMPANY) + "/" + id)
        .then()
        .statusCode(404);
    assertThat(
            query(
                """
        SELECT count(*) FROM m_client_legal_figure WHERE company_client_id=9157201 AND linked_client_id=9157206
        """))
        .isEqualTo("1");
  }

  @Test
  void serializesOwnershipUpdatesAndReleasesShares() throws Exception {
    assertError(
        post("mifos", OWNERSHIP_COMPANY, share(5, LegalFigureInputTest.NATURAL_RFC, false)),
        409,
        "shares.capital.unavailable");
    capital(OWNERSHIP_COMPANY, 50, null).then().statusCode(200);
    JsonObject invalidCatalog = share(5, LegalFigureInputTest.NATURAL_RFC, false);
    invalidCatalog.getAsJsonObject("shareholding").addProperty("occupationId", 999);
    assertError(post("mifos", OWNERSHIP_COMPANY, invalidCatalog), 400, "catalog.invalid");
    JsonObject notAClass = share(5, LegalFigureInputTest.NATURAL_RFC, false);
    notAClass
        .getAsJsonObject("shareholding")
        .addProperty(
            "industryClassId",
            Long.parseLong(query("SELECT id FROM m_industry_node WHERE code='2111'")));
    assertError(post("mifos", OWNERSHIP_COMPANY, notAClass), 400, "catalog.invalid");

    JsonObject owner = share(40, LegalFigureInputTest.NATURAL_RFC, true);
    long ownerId = resourceId(post("mifos", OWNERSHIP_COMPANY, owner));
    assertThat(criterion(ownerId)).isEqualTo("true");
    var excess = post("mifos", OWNERSHIP_COMPANY, share(11, SECOND_RFC, false));
    assertError(excess, 409, "shares.exceed.capital");
    excess.then().body("available", equalTo(10));

    var another =
        runTogether(
            () -> post("mifos", OWNERSHIP_COMPANY, share(6, SECOND_RFC, false)),
            () -> post("mifos", OWNERSHIP_COMPANY, share(6, "ZAXA000229AA7", false)));
    assertThat(another.stream().map(Response::statusCode)).containsExactlyInAnyOrder(200, 409);
    assertThat(
            another.stream()
                .filter(r -> r.statusCode() == 409)
                .findFirst()
                .orElseThrow()
                .jsonPath()
                .getInt("available"))
        .isEqualTo(4);
    long anotherId =
        resourceId(another.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow());

    var noOp = owner.deepCopy();
    noOp.addProperty("version", 0);
    request("mifos", noOp)
        .put(root(OWNERSHIP_COMPANY) + "/" + ownerId)
        .then()
        .statusCode(200)
        .body("changes.version", equalTo(0));
    assertThat(historyCount(ownerId)).isEqualTo("1");

    var updateA = share(12, LegalFigureInputTest.NATURAL_RFC, true);
    updateA.addProperty("version", 0);
    var updateB = share(11, LegalFigureInputTest.NATURAL_RFC, true);
    updateB.addProperty("version", 0);
    var updates =
        runTogether(
            () -> request("mifos", updateA).put(root(OWNERSHIP_COMPANY) + "/" + ownerId),
            () -> request("mifos", updateB).put(root(OWNERSHIP_COMPANY) + "/" + ownerId));
    assertThat(updates.stream().map(Response::statusCode)).containsExactlyInAnyOrder(200, 409);
    assertThat(criterion(ownerId)).isEmpty();
    assertThat(historyCount(ownerId)).isEqualTo("2");
    assertError(capital(OWNERSHIP_COMPANY, 10, 50L), 409, "capital.below.assigned");
    capital(OWNERSHIP_COMPANY, 30, 50L).then().statusCode(200);
    assertThat(criterion(ownerId)).isEqualTo("true");

    request("mifos", removal(0, false))
        .delete(root(OWNERSHIP_COMPANY) + "/" + anotherId)
        .then()
        .statusCode(200)
        .body("changes.sharesReleased", equalTo(6));
    assertThat(query("SELECT shares FROM m_legal_figure_shareholding WHERE figure_id=" + anotherId))
        .isEqualTo("6");
    assertThat(historyCount(anotherId)).isEqualTo("2");
    assertThatThrownBy(
            () ->
                executeSql(
                    "UPDATE m_legal_figure_history SET changes_json='{}' WHERE figure_id=%s",
                    anotherId))
        .hasMessageContaining("append-only");
  }

  @Test
  void serializesBoardPresidencyAndChecksLastRepresentative() throws Exception {
    var first = natural(Set.of(BOARD_MEMBER), LegalFigureInputTest.NATURAL_RFC);
    var second = natural(Set.of(BOARD_MEMBER), SECOND_RFC);
    long presidentCode = code("BOARD_POSITION", "PRESIDENT");
    first.getAsJsonObject("position").addProperty("boardPositionId", presidentCode);
    second.getAsJsonObject("position").addProperty("boardPositionId", presidentCode);
    var results =
        runTogether(
            () -> post("mifos", BOARD_COMPANY, first), () -> post("mifos", BOARD_COMPANY, second));
    assertThat(results.stream().map(Response::statusCode)).containsExactlyInAnyOrder(200, 409);
    var winner = results.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
    var rejected = results.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
    assertError(rejected, 409, "board.president.exists");
    assertThat(rejected.jsonPath().getLong("existingFigureId")).isEqualTo(resourceId(winner));

    var legal = legal(Set.of(ATTORNEY, LEGAL_REPRESENTATIVE));
    var registration = post("mifos", ADDRESS_COMPANY, legal);
    long id = resourceId(registration);
    assertThat(
            query(
                """
        SELECT count(*) FROM m_legal_figure_power_of_attorney WHERE figure_id=
        """
                    + id))
        .isEqualTo("1");
    assertError(
        request("mifos", removal(0, false)).delete(root(ADDRESS_COMPANY) + "/" + id),
        409,
        "last.representative.confirmation.required");
    request("mifos", removal(0, true))
        .delete(root(ADDRESS_COMPANY) + "/" + id)
        .then()
        .statusCode(200)
        .body("changes.lastRepresentative", equalTo(true));
    post("mifos", ADDRESS_COMPANY, legal).then().statusCode(200);
  }

  @Test
  void rollsBackAddressAndAllRoleBlocksWhenHistoryWriteFails() {
    executeSql(
        """
        CREATE FUNCTION lf_fixture_fail_history() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          IF EXISTS (SELECT 1 FROM m_client_legal_figure
                    WHERE id=NEW.figure_id AND company_client_id=9157207) THEN
            RAISE EXCEPTION 'Synthetic history write rejection';
          END IF;
          RETURN NEW;
        END;
        $$;
        CREATE TRIGGER lf_fixture_fail_history BEFORE INSERT ON m_legal_figure_history
          FOR EACH ROW EXECUTE FUNCTION lf_fixture_fail_history();
        UPDATE m_client SET legal_form_enum=2 WHERE id=9157207;
        """);
    try {
      var legal = legal(Set.of(ATTORNEY));
      legal.getAsJsonObject("address").addProperty("street", "WEB-1572 rollback fixture");
      assertThat(post("mifos", EXTERNAL_CLIENT, legal).statusCode()).isBetween(400, 599);
      assertThat(
              query(
                  """
          SELECT (SELECT count(*) FROM m_client_legal_figure WHERE company_client_id=9157207) +
            (SELECT count(*) FROM m_address WHERE street='WEB-1572 rollback fixture')
          """))
          .isEqualTo("0");
    } finally {
      executeSql(
          """
          DROP TRIGGER lf_fixture_fail_history ON m_legal_figure_history;
          DROP FUNCTION lf_fixture_fail_history();
          """);
    }
  }

  @Test
  void makerCheckerKeepsPendingChangesOffOfOwnershipAndRechecksVersions() {
    changeMakerChecker(true);
    try {
      var body = natural(Set.of(BOARD_MEMBER), LegalFigureInputTest.NATURAL_RFC);
      long create = pending(post(MAKER, CHECKER_COMPANY, body));
      assertThat(
              query(
                  """
          SELECT count(*) FROM m_client_legal_figure WHERE company_client_id=9157203
          """))
          .isEqualTo("0");
      var audit =
          query("SELECT command_as_json FROM m_portfolio_command_source WHERE id=" + create);
      assertThat(audit)
          .contains("protectedPayload")
          .doesNotContain(LegalFigureInputTest.NATURAL_RFC, "TEST-001", "Zárate");
      decide(OUTSIDE, create, "approve").then().statusCode(404);
      decide(OUTSIDE, create, "reject").then().statusCode(404);
      long id = resourceId(decide(CHECKER, create, "approve"));

      body.addProperty("version", 0);
      body.addProperty("firstName", "Ana María");
      long update = pending(request(MAKER, body).put(root(CHECKER_COMPANY) + "/" + id));
      assertThat(historyCount(id)).isEqualTo("1");
      decide(CHECKER, update, "reject").then().statusCode(200);
      assertThat(historyCount(id)).isEqualTo("1");

      long staleUpdate = pending(request(MAKER, body).put(root(CHECKER_COMPANY) + "/" + id));
      long changed =
          pending(request(MAKER, removal(0, false)).delete(root(CHECKER_COMPANY) + "/" + id));
      assertThat(query("SELECT status FROM m_client_legal_figure WHERE id=" + id))
          .isEqualTo("ACTIVE");
      decide(CHECKER, changed, "approve").then().statusCode(200);
      decide(CHECKER, staleUpdate, "approve").then().statusCode(404);
      assertThat(query("SELECT status FROM m_client_legal_figure WHERE id=" + id))
          .isEqualTo("REMOVED");
      assertThat(historyCount(id)).isEqualTo("2");
    } finally {
      changeMakerChecker(false);
    }
  }

  private static void changeMakerChecker(boolean enabled) {
    if (enabled) {
      executeSql(
          """
          UPDATE m_permission SET can_maker_checker=true
          WHERE code IN ('CREATE_LEGALFIGURE','UPDATE_LEGALFIGURE','DELETE_LEGALFIGURE')
          """);
    }
    String id = query("SELECT id FROM c_configuration WHERE name='maker-checker'");
    request("mifos", "{\"enabled\":" + enabled + "}")
        .put(API + "/configurations/" + id)
        .then()
        .statusCode(200);
  }

  private static Response decide(String user, long id, String command) {
    return request(user, "{}").queryParam("command", command).post(API + "/makercheckers/" + id);
  }

  private static long pending(Response response) {
    response.then().log().ifValidationFails().statusCode(200);
    return response.jsonPath().getLong("commandId");
  }

  private static Response capital(long companyId, long total, Long previous) {
    return request(
            "mifos", "{\"totalShares\":" + total + ",\"expectedTotalShares\":" + previous + "}")
        .put(root(companyId) + "/capital");
  }

  private static JsonObject share(long shares, String rfc, boolean beneficial) {
    var body =
        natural(beneficial ? Set.of(SHAREHOLDER, BENEFICIAL_OWNER) : Set.of(SHAREHOLDER), rfc);
    var block = body.getAsJsonObject("shareholding");
    block.addProperty("shares", shares);
    block.addProperty("industryClassId", industryClassId);
    block.addProperty("occupationId", occupationId);
    return body;
  }

  private static String criterion(long id) {
    return query(
        """
        SELECT is_derived::text FROM m_legal_figure_control_criterion
        WHERE criterion='CAPITAL_25' AND figure_id=
        """
            + id);
  }

  private static String historyCount(long id) {
    return query("SELECT count(*) FROM m_legal_figure_history WHERE figure_id=" + id);
  }

  private static JsonObject removal(long version, boolean confirm) {
    JsonObject body = new JsonObject();
    body.addProperty("version", version);
    body.addProperty("reasonId", code("LEGAL_FIGURE_REMOVAL_REASON", "RESIGNATION"));
    body.addProperty("confirmLastRepresentative", confirm);
    return body;
  }

  private static JsonObject natural(Set<LegalFigure.Role> roles, String rfc) {
    var body = LegalFigureInputTest.figure(LegalFigure.PersonType.NATURAL, roles);
    body.addProperty("rfc", rfc);
    body.addProperty("nationalityId", code("NACIONALIDAD", "EXTRANJERA"));
    body.getAsJsonObject("identification")
        .addProperty("idTypeId", code("Customer Identifier", "CEDULA PROFESIONAL"));
    if (roles.contains(BOARD_MEMBER)) {
      body.getAsJsonObject("position")
          .addProperty("boardPositionId", code("BOARD_POSITION", "MEMBER"));
    }
    return body;
  }

  private static JsonObject legal(Set<LegalFigure.Role> roles) {
    var body = LegalFigureInputTest.figure(LegalFigure.PersonType.LEGAL, roles);
    body.addProperty("nationalityId", code("NACIONALIDAD", "MEXICANA"));
    return body;
  }

  private static long code(String catalog, String value) {
    return Long.parseLong(
        query(
            """
        SELECT v.id FROM m_code_value v JOIN m_code c ON c.id=v.code_id
        WHERE c.code_name=%s AND (
          UPPER(v.code_value)=%s OR (UPPER(v.code_value)='PASSPORT' AND %s='PASAPORTE'))
        """
                .formatted(sqlLiteral(catalog), sqlLiteral(value), sqlLiteral(value))));
  }

  private static long resourceId(Response response) {
    response.then().log().ifValidationFails().statusCode(200);
    return response.jsonPath().getLong("resourceId");
  }

  private static void assertError(Response response, int status, String code) {
    response
        .then()
        .log()
        .ifValidationFails()
        .statusCode(status)
        .body("userMessageGlobalisationCode", equalTo("error.msg.legal.figure." + code));
  }

  private static String root(long companyId) {
    return API + "/clients/" + companyId + "/legal-figures";
  }

  private static Response post(String user, long company, JsonObject body) {
    return request(user, body).post(root(company));
  }

  private static RequestSpecification request(String user, Object body) {
    return given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .auth()
        .preemptive()
        .basic(user, "password")
        .header("Fineract-Platform-TenantId", TENANT)
        .contentType("application/json")
        .accept("application/json")
        .body(body.toString());
  }

  private static void executeSql(String sql, Object... parameters) {
    String[] literals =
        java.util.Arrays.stream(parameters)
            .map(LegalFigureApiHttpIntegrationTest::sqlLiteral)
            .toArray(String[]::new);
    query("BEGIN; " + sql.formatted((Object[]) literals) + "\n; COMMIT;");
  }

  private static String query(String sql) {
    return postgresCommand(
            "psql",
            "-U",
            "postgres",
            "-v",
            "ON_ERROR_STOP=1",
            "-tA",
            "-q",
            "-d",
            DATABASE,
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

  private static List<Response> runTogether(Callable<Response> first, Callable<Response> second)
      throws Exception {
    var start = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var a =
          pool.submit(
              () -> {
                start.await();
                return first.call();
              });
      var b =
          pool.submit(
              () -> {
                start.await();
                return second.call();
              });
      start.countDown();
      return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
    }
  }
}
