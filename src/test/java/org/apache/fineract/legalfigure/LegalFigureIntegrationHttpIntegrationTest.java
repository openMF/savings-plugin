/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static io.restassured.RestAssured.given;
import static org.apache.fineract.legalfigure.LegalFigure.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

import com.google.gson.JsonObject;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.fineract.classification.ClassificationCatalogFixtures;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * BE-02 read APIs, client search, document statuses, business events, document monitoring and the
 * legacy migration, against the pinned Fineract runtime and a PostgreSQL tenant of its own. Every
 * value is synthetic.
 */
class LegalFigureIntegrationHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final String TENANT = "web1572x";
  // Ids of a synthetic SCIAN class and SINCO occupation imported through the WEB-1571 API.
  private static long industryClassId;
  private static long occupationId;
  private static final String DATABASE = "fineract_web1572x";
  private static final String API = "/fineract-provider/api/v1";
  private static final long READ_COMPANY = 9157301;
  private static final long EVENT_COMPANY = 9157302;
  private static final long MONITOR_COMPANY = 9157303;
  private static final long RACE_COMPANY = 9157304;
  private static final long MIGRATION_A = 9157305;
  private static final long MIGRATION_B = 9157306;
  private static final long MIGRATION_C = 9157307;
  private static final long LEGAL_CLIENT = 9157308;
  private static final long SEARCH_COMPANY = 9157309;
  private static final long NATURAL_CLIENT = 9157320;
  private static final long CLIENT_WITHOUT_RFC = 9157321;
  private static final long BRANCH_CLIENT = 9157322;
  private static final String RFC_A = "MOLE850315AB2";
  private static final String CURP_A = "MOLE850315MDFRPL04";
  private static final String RFC_B = "PERJ770101QW7";
  private static final String RFC_C = "GAMC880808K10";
  private static final String RFC_D = "SOTL920412R22";
  private static final String RFC_E = "BEHL700707PZA";
  private static final String RFC_F = "LURE810202T47";
  private static final String RFC_LEGAL = "CSI0001019A7";
  private static final String READER = "lf2-reader";
  private static final String EDITOR = "lf2-editor";
  private static final String CHECKER = "lf2-checker";
  private static final String BRANCH_EDITOR = "lf2-branch-editor";
  private static final String NOTIFY_ONLY = "lf2-alert-noread";
  private static final String ALERT = "legalFigureDocumentAlert";

  @BeforeAll
  static void seed() {
    postgresCommand("createdb", "-U", "postgres", DATABASE);
    postgresCommand(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d "
            + DATABASE);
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
          SELECT schema_server,'fineract_web1572x',schema_server_port,schema_username,schema_password,
            schema_connection_parameters,master_password_hash,1,1,8,auto_update FROM source RETURNING id
        )
        INSERT INTO tenants (identifier,name,timezone_id,oltp_id,report_id)
          SELECT 'web1572x','Legal figure integration test tenant','UTC',id,id FROM connection
        """);
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("tenant", TENANT)
        .get(API + "/legal-figure-test-tenant")
        .then()
        .statusCode(204);
    // Fineract keys each job by tenant when it schedules the tenants known at startup. This tenant
    // is registered later and its job rows are cloned from the default tenant, so align the key
    // that the scheduler listener uses to record the run.
    String tenantId =
        postgresCommand(
                "psql",
                "-U",
                "postgres",
                "-tA",
                "-d",
                "fineract_tenants",
                "-c",
                "SELECT id FROM tenants WHERE identifier='web1572x'")
            .trim();
    executeSql(
        "UPDATE job SET job_key = name || 'JobDetail' || %s || ' _ DEFAULT' WHERE short_name='LF_DOCS'",
        Long.parseLong(tenantId));
    executeSql(
        """
        UPDATE c_configuration SET enabled=true WHERE name='enable-business-date';
        INSERT INTO m_business_date(type, date, version, created_by, last_modified_by, created_on_utc, last_modified_on_utc)
        VALUES ('BUSINESS_DATE', DATE '2026-12-14', 0, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
          ('COB_DATE', DATE '2026-12-13', 0, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        ON CONFLICT (type) DO UPDATE SET date=EXCLUDED.date;
        INSERT INTO m_office (id, parent_id, hierarchy, name, opening_date) VALUES
          (9157310, 1, '.9157310.', 'LF2 branch office', DATE '2020-01-01'),
          (9157311, 1, '.9157311.', 'LF2 other branch office', DATE '2020-01-01');

        INSERT INTO m_client (id, account_no, status_enum, office_id, firstname, lastname, fullname,
          display_name, submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by)
        SELECT n, n::text, 300, CASE WHEN n=9157303 THEN 9157310 ELSE 1 END, NULL, NULL,
          'LF2 Synthetic Company ' || chr(64 + (n - 9157300)),
          'LF2 Synthetic Company ' || chr(64 + (n - 9157300)), DATE '2020-01-01', DATE '2020-01-01', 1,
          2, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        FROM generate_series(9157301, 9157309) n WHERE n <> 9157308;
        INSERT INTO m_client (id, account_no, status_enum, office_id, firstname, lastname, fullname,
          display_name, submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by)
        SELECT x.id, x.id::text, 300, x.office_id, x.firstname, x.lastname, x.fullname, x.display_name,
          DATE '2020-01-01', DATE '2020-01-01', 1, x.legal_form, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        FROM (VALUES
          (9157308, 1, NULL, NULL, 'Comercializadora Ficticia', 'Comercializadora Ficticia', 2),
          (9157320, 1, 'Élodie', 'Moreno Luna', NULL, 'Élodie Moreno Luna', 1),
          (9157321, 1, 'Ramón', 'Prueba', NULL, 'Ramón Prueba', 1),
          (9157322, 9157310, 'Elodie', 'Sucursal', NULL, 'Elodie Sucursal', 1))
          AS x(id, office_id, firstname, lastname, fullname, display_name, legal_form);

        INSERT INTO m_client_identifier(client_id, document_type_id, document_key, status, active,
          created_by, last_modified_by, created_on_utc, last_modified_on_utc)
        SELECT x.client_id, cv.id, x.document_key, 200, 1, 1, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
        FROM (VALUES (9157320, 'RFC', '  Mole 850315aB2  '), (9157320, 'CURP', 'mole850315Mdfrpl04'),
            (9157308, 'RFC', 'CSI0001019A7')) AS x(client_id, type, document_key)
          JOIN m_code_value cv ON cv.code_value = x.type
          JOIN m_code c ON c.id = cv.code_id AND c.code_name = 'Customer Identifier';

        INSERT INTO m_role(name, description, is_disabled) VALUES
          ('LF2 reader', 'WEB-1572', false), ('LF2 editor', 'WEB-1572', false),
          ('LF2 checker', 'WEB-1572', false), ('LF2 branch editor', 'WEB-1572', false),
          ('LF2 alerts', 'WEB-1572', false), ('LF2 notify only', 'WEB-1572', false);
        INSERT INTO m_role_permission(role_id, permission_id)
        SELECT r.id, p.id FROM m_role r JOIN m_permission p ON
          (r.name = 'LF2 reader' AND p.code IN ('READ_CLIENT', 'READ_LEGALFIGURE'))
          OR (r.name = 'LF2 editor' AND p.code IN ('READ_CLIENT', 'READ_LEGALFIGURE',
            'CREATE_LEGALFIGURE', 'UPDATE_LEGALFIGURE', 'DELETE_LEGALFIGURE'))
          OR (r.name = 'LF2 checker' AND p.code IN ('READ_CLIENT', 'READ_LEGALFIGURE',
            'CREATE_LEGALFIGURE_CHECKER'))
          OR (r.name = 'LF2 branch editor' AND p.code IN ('READ_CLIENT', 'READ_LEGALFIGURE',
            'CREATE_LEGALFIGURE', 'READ_CLIENTIDENTIFIER',
            'EXECUTE_LEGALFIGUREMIGRATION', 'READ_LEGALFIGUREMIGRATION'))
          OR (r.name = 'LF2 alerts' AND p.code IN ('NOTIFY_LEGALFIGUREDOCUMENT', 'READ_LEGALFIGURE'))
          OR (r.name = 'LF2 notify only' AND p.code = 'NOTIFY_LEGALFIGUREDOCUMENT');
        INSERT INTO m_appuser(office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials, enabled,
          last_time_password_updated, password_never_expires)
        SELECT x.office_id, x.username, 'Test', 'User', u.password, x.username || '@example.test',
          false, true, true, true, x.enabled, CURRENT_DATE, true
        FROM m_appuser u CROSS JOIN (VALUES
          (1, 'lf2-reader', true), (1, 'lf2-editor', true), (1, 'lf2-checker', true),
          (9157310, 'lf2-branch-editor', true), (1, 'lf2-alert-head', true),
          (9157310, 'lf2-alert-branch', true), (9157311, 'lf2-alert-other', true),
          (1, 'lf2-alert-noread', true), (1, 'lf2-alert-disabled', false))
          AS x(office_id, username, enabled)
        WHERE u.username = 'mifos';
        INSERT INTO m_appuser_role(appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u
          JOIN (VALUES ('lf2-reader', 'LF2 reader'), ('lf2-editor', 'LF2 editor'),
            ('lf2-checker', 'LF2 checker'), ('lf2-branch-editor', 'LF2 branch editor'),
            ('lf2-alert-head', 'LF2 alerts'), ('lf2-alert-branch', 'LF2 alerts'),
            ('lf2-alert-other', 'LF2 alerts'), ('lf2-alert-noread', 'LF2 notify only'),
            ('lf2-alert-disabled', 'LF2 alerts')) AS x(username, role) ON x.username = u.username
          JOIN m_role r ON r.name = x.role;

        INSERT INTO m_geo_state (id,country_id,name) VALUES ('99','MX','Fixture State');
        INSERT INTO m_geo_municipality (id,state_id,name,name_search)
          VALUES ('99001','99','Fixture Municipality','fixture municipality');
        INSERT INTO m_geo_city (id,municipality_id,name) VALUES ('99001001','99001','Fixture City');
        INSERT INTO m_geo_settlement (id,city_id,name,settlement_type,postal_code)
          VALUES ('990010010001','99001001','Fixture Settlement','Fixture','99991');
        """);
    // Shareholders cannot be captured until the tenant has SCIAN and SINCO catalogs.
    get("mifos", root(READ_COMPANY) + "/template")
        .then()
        .statusCode(200)
        .body("capabilities.shareholdingCatalogAvailable", equalTo(false));
    ClassificationCatalogFixtures.importInto(getFineractPort(), TENANT);
    industryClassId = Long.parseLong(query("SELECT id FROM m_industry_node WHERE code='211112'"));
    occupationId = Long.parseLong(query("SELECT id FROM m_occupation WHERE code='2271'"));
  }

  @Test
  void readApisSummarizeListAndExplainEachFigure() {
    capital(READ_COMPANY, 100, null).then().statusCode(200);
    var a = natural(Set.of(SHAREHOLDER, BENEFICIAL_OWNER), RFC_B, "Anaïs", "Zárate");
    a.getAsJsonObject("shareholding").addProperty("shares", 50);
    ine(a, "123456789", "2026-12-20");
    long aId = resourceId(post("mifos", READ_COMPANY, a));
    var b = natural(Set.of(SHAREHOLDER, BOARD_MEMBER), RFC_C, "Bruno", "Ávila");
    b.getAsJsonObject("shareholding").addProperty("shares", 45);
    long bId = resourceId(post("mifos", READ_COMPANY, b));
    long cId =
        resourceId(
            post(
                "mifos",
                READ_COMPANY,
                natural(Set.of(ATTORNEY, LEGAL_REPRESENTATIVE), RFC_D, "Carla", "Núñez")));

    // List: role and accent-insensitive search filters, bounded pages.
    var list = get(READER, root(READ_COMPANY));
    list.then().statusCode(200).body("totalFilteredRecords", equalTo(3));
    assertThat(ids(list)).containsExactlyInAnyOrder(aId, bId, cId);
    assertThat(ids(get(READER, root(READ_COMPANY), "role", "SHAREHOLDER")))
        .containsExactlyInAnyOrder(aId, bId);
    assertThat(ids(get(READER, root(READ_COMPANY), "role", "LEGAL_REPRESENTATIVE")))
        .containsExactly(cId);
    assertThat(ids(get(READER, root(READ_COMPANY), "q", "zarate"))).containsExactly(aId);
    assertThat(ids(get(READER, root(READ_COMPANY), "q", RFC_C.toLowerCase()))).containsExactly(bId);
    get(READER, root(READ_COMPANY), "offset", 1, "limit", 1)
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(3))
        .body("pageItems", hasSize(1));
    assertError(get(READER, root(READ_COMPANY), "limit", 101), 400, "limit.out.of.range");
    assertError(get(READER, root(READ_COMPANY), "role", "OWNER"), 400, "role.invalid");
    list.then()
        .body(row(aId) + ".documentStatus.statusCode", equalTo("EXPIRING"))
        .body(row(aId) + ".documentStatus.daysRemaining", equalTo(6))
        .body(row(aId) + ".roles", containsInAnyOrder("SHAREHOLDER", "BENEFICIAL_OWNER"))
        .body(row(bId) + ".position.boardPosition.code", equalTo("MEMBER"))
        .body(row(cId) + ".shareholding", nullValue());
    assertThat(list.asString()).contains("\"ownershipPercentage\":50.00");

    // Summary: the capital example of the story, computed over all active figures.
    var summary = get(READER, root(READ_COMPANY) + "/summary");
    summary
        .then()
        .statusCode(200)
        .body("businessDate", equalTo("2026-12-14"))
        .body("totalActiveFigures", equalTo(3))
        .body("roleCounts.shareholders", equalTo(2))
        .body("roleCounts.beneficialOwners", equalTo(1))
        .body("roleCounts.attorneys", equalTo(1))
        .body("roleCounts.legalRepresentatives", equalTo(1))
        .body("roleCounts.boardMembers", equalTo(1))
        .body("roleCounts.executives", equalTo(0))
        .body("figuresWithLegalPower", equalTo(1))
        .body("figuresWithGovernanceRole", equalTo(1))
        .body("positions.figureId", contains((int) bId))
        .body("capital.status", equalTo("KNOWN"))
        .body("capital.totalShares", equalTo(100))
        .body("capital.assignedShares", equalTo(95))
        .body("capital.unassignedShares", equalTo(5))
        .body("shareholdingDistribution.figureId", contains((int) aId, (int) bId))
        .body("shareholdingDistribution.shares", contains(50, 45))
        .body("hasBeneficialOwner", equalTo(true))
        .body("complianceSignals.capitalFullyAssigned", equalTo(false))
        .body("complianceSignals.expiringIdentifications", equalTo(1))
        .body("complianceSignals.expiredIdentifications", equalTo(0))
        .body("complianceSignals.revokedPowers", equalTo(0));
    assertThat(summary.asString())
        .contains("\"assignedPercentage\":95.00", "\"unassignedPercentage\":5.00");

    // Detail with derived criteria and document status; template for the form.
    var detail = get(READER, root(READ_COMPANY) + "/" + aId);
    detail
        .then()
        .statusCode(200)
        .body("status", equalTo("ACTIVE"))
        .body("version", equalTo(0))
        .body("identity.rfc", equalTo(RFC_B))
        .body("identity.nationality.code", equalTo("EXTRANJERA"))
        .body("identification.typeCode", equalTo("INE"))
        .body("shareholding.totalShares", equalTo(100))
        .body("controlCriteria.code", containsInAnyOrder("DIRECTS_MANAGEMENT", "CAPITAL_25"))
        .body("controlCriteria.find { it.code == 'CAPITAL_25' }.derived", equalTo(true))
        .body("documentStatus.primary.statusCode", equalTo("EXPIRING"))
        .body("history.totalEntries", equalTo(1))
        .body("audit.createdBy.username", equalTo("mifos"));
    assertThat(detail.asString()).contains("\"exactOwnershipPercentage\":50.000000");
    get(READER, root(READ_COMPANY) + "/" + cId)
        .then()
        .statusCode(200)
        .body("powerOfAttorney.city.name", equalTo("Fixture City"))
        .body("documentStatus.documents.type", hasSize(2));
    get("mifos", root(READ_COMPANY) + "/template")
        .then()
        .statusCode(200)
        .body("businessDate", equalTo("2026-12-14"))
        .body("capital.availableShares", equalTo(5))
        .body("identificationExpiryWarningDays", equalTo(30))
        .body(
            "identificationTypeOptions.find { it.typeCode == 'INE' }.expiryRequired", equalTo(true))
        .body("capabilities.shareholdingCatalogAvailable", equalTo(true))
        .body("permissions.canCreate", equalTo(true));
    get(READER, root(READ_COMPANY) + "/template")
        .then()
        .statusCode(200)
        .body("permissions.canCreate", equalTo(false))
        .body("permissions.canRemove", equalTo(false));
    get(NOTIFY_ONLY, root(READ_COMPANY)).then().statusCode(403);
    get(BRANCH_EDITOR, root(READ_COMPANY)).then().statusCode(404);

    // History: field-level changes with sensitive values redacted.
    var update = a.deepCopy();
    update.addProperty("version", 0);
    update.addProperty("firstName", "Anaïs María");
    update.getAsJsonObject("identification").addProperty("folio", "987654321");
    request("mifos", update).put(root(READ_COMPANY) + "/" + aId).then().statusCode(200);
    var history = get(READER, root(READ_COMPANY) + "/" + aId + "/history");
    history
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems.action", contains("UPDATED", "CREATED"))
        .body(change(0, "identity.firstName") + ".before", equalTo("Anaïs"))
        .body(change(0, "identity.firstName") + ".after", equalTo("Anaïs María"))
        .body(change(0, "identification.folio") + ".redacted", equalTo(true))
        .body(change(0, "identification.folio") + ".after", nullValue())
        .body(change(1, "identity.rfc") + ".redacted", equalTo(true))
        .body("pageItems[1].roles", containsInAnyOrder("SHAREHOLDER", "BENEFICIAL_OWNER"))
        .body("pageItems[1].actor.username", equalTo("mifos"));
    assertThat(history.asString()).doesNotContain(RFC_B, "123456789", "987654321");

    // Removal impact previews and the removal itself.
    var impact = get(READER, root(READ_COMPANY) + "/" + aId + "/removal-impact");
    impact
        .then()
        .statusCode(200)
        .body("version", equalTo(1))
        .body("sharesReleased", equalTo(50))
        .body("rolesRemoved", containsInAnyOrder("SHAREHOLDER", "BENEFICIAL_OWNER"))
        .body("beneficialOwnersBefore", equalTo(1))
        .body("beneficialOwnersAfter", equalTo(0))
        .body("lastRepresentative", equalTo(false));
    assertThat(impact.asString()).contains("\"releasedOwnershipPercentage\":50.00");
    get(READER, root(READ_COMPANY) + "/" + cId + "/removal-impact")
        .then()
        .statusCode(200)
        .body("lastRepresentative", equalTo(true))
        .body("confirmationRequired", equalTo(true));
    request("mifos", removal(0, false))
        .delete(root(READ_COMPANY) + "/" + bId)
        .then()
        .statusCode(200);
    get(READER, root(READ_COMPANY) + "/" + bId + "/history")
        .then()
        .body("pageItems[0].action", equalTo("REMOVED"))
        .body("pageItems[0].removal.reason.code", equalTo("RESIGNATION"));
    get(READER, root(READ_COMPANY) + "/" + bId)
        .then()
        .statusCode(200)
        .body("status", equalTo("REMOVED"));
    get(READER, root(READ_COMPANY) + "/" + bId + "/removal-impact").then().statusCode(404);
    assertThat(ids(get(READER, root(READ_COMPANY)))).containsExactlyInAnyOrder(aId, cId);
    get(READER, root(READ_COMPANY) + "/summary")
        .then()
        .body("capital.assignedShares", equalTo(50))
        .body("roleCounts.boardMembers", equalTo(0));

    // Document statuses are derived at read time from the tenant business date (2026-12-14).
    setExpiry(aId, "2026-12-13");
    get(READER, root(READ_COMPANY))
        .then()
        .body(row(aId) + ".documentStatus.statusCode", equalTo("EXPIRED"))
        .body(row(aId) + ".documentStatus.severity", equalTo("CRITICAL"))
        .body(row(aId) + ".documentStatus.daysRemaining", equalTo(-1));
    setExpiry(aId, "2026-12-14");
    get(READER, root(READ_COMPANY))
        .then()
        .body(row(aId) + ".documentStatus.statusCode", equalTo("EXPIRING"))
        .body(row(aId) + ".documentStatus.daysRemaining", equalTo(0));
    setExpiry(aId, "2027-01-14");
    get(READER, root(READ_COMPANY))
        .then()
        .body(row(aId) + ".documentStatus.statusCode", equalTo("VALID"))
        .body(row(aId) + ".documentStatus.daysRemaining", equalTo(31));
    revokePower(cId, "2026-12-01");
    get(READER, root(READ_COMPANY) + "/" + cId)
        .then()
        .body("documentStatus.primary.type", equalTo("POWER_OF_ATTORNEY"))
        .body("documentStatus.primary.statusCode", equalTo("REVOKED"))
        .body("documentStatus.primary.referenceDate", equalTo("2026-12-01"));
    get(READER, root(READ_COMPANY) + "/summary")
        .then()
        .body("complianceSignals.revokedPowers", equalTo(1))
        .body("complianceSignals.expiringIdentifications", equalTo(0));
  }

  @Test
  void clientSearchFindsClientsByIdentifierNameAndAccountWithinTheUsersOffices() {
    String search = root(SEARCH_COMPANY) + "/client-search";
    var byRfc = get(EDITOR, search, "q", RFC_A.toLowerCase());
    byRfc
        .then()
        .statusCode(200)
        .body("items.clientId", contains((int) NATURAL_CLIENT))
        .body("items[0].matchedBy", equalTo("RFC"))
        .body("items[0].personType", equalTo("NATURAL"))
        .body("items[0].existingFigureId", nullValue())
        .body("truncated", equalTo(false));
    assertThat(byRfc.asString()).doesNotContain(RFC_A, CURP_A);
    get(EDITOR, search, "q", CURP_A)
        .then()
        .body("items.clientId", contains((int) NATURAL_CLIENT))
        .body("items[0].matchedBy", equalTo("CURP"));
    get(EDITOR, search, "q", "elodie", "personType", "NATURAL")
        .then()
        .body("items.clientId", containsInAnyOrder((int) NATURAL_CLIENT, (int) BRANCH_CLIENT))
        .body("items.matchedBy", contains("NAME", "NAME"));
    get(EDITOR, search, "q", "elodie", "limit", 1)
        .then()
        .body("items", hasSize(1))
        .body("truncated", equalTo(true));
    get(EDITOR, search, "q", String.valueOf(CLIENT_WITHOUT_RFC))
        .then()
        .body("items.clientId", contains((int) CLIENT_WITHOUT_RFC))
        .body("items[0].matchedBy", equalTo("ACCOUNT_NUMBER"));
    get(EDITOR, search, "q", RFC_LEGAL, "personType", "LEGAL")
        .then()
        .body("items.clientId", contains((int) LEGAL_CLIENT))
        .body("items[0].personType", equalTo("LEGAL"));
    get(EDITOR, search, "q", RFC_LEGAL, "personType", "NATURAL").then().body("items", empty());
    assertError(get(EDITOR, search, "q", "ab"), 400, "search.too.short");
    get(READER, search, "q", "elodie").then().statusCode(403);
    get(BRANCH_EDITOR, root(MONITOR_COMPANY) + "/client-search", "q", "elodie")
        .then()
        .statusCode(200)
        .body("items.clientId", contains((int) BRANCH_CLIENT));
    get(BRANCH_EDITOR, search, "q", "elodie").then().statusCode(404);

    get(EDITOR, search + "/" + NATURAL_CLIENT).then().statusCode(403);
    get("mifos", search + "/" + NATURAL_CLIENT)
        .then()
        .statusCode(200)
        .body("firstName", equalTo("Élodie"))
        .body("lastName", equalTo("Moreno Luna"))
        .body("rfc", equalTo(RFC_A))
        .body("curp", equalTo(CURP_A))
        .body("issues", empty());
    get("mifos", search + "/" + CLIENT_WITHOUT_RFC)
        .then()
        .statusCode(200)
        .body("issues", contains("RFC_MISSING"));

    var linked = natural(Set.of(BENEFICIAL_OWNER), RFC_A, "Élodie", "Moreno");
    linked.addProperty("secondLastName", "Luna");
    linked.addProperty("curp", CURP_A);
    linked.addProperty("linkedClientId", NATURAL_CLIENT);
    long figure = resourceId(post("mifos", SEARCH_COMPANY, linked));
    get(EDITOR, search, "q", RFC_A).then().body("items[0].existingFigureId", equalTo((int) figure));
    get("mifos", search + "/" + NATURAL_CLIENT)
        .then()
        .body("existingFigureId", equalTo((int) figure));
  }

  @Test
  void businessEventsFollowCommittedChangesOnly() {
    enableEvents();
    var body = natural(Set.of(BENEFICIAL_OWNER), RFC_E, "Elena", "Prueba");
    ine(body, "555555555", "2028-01-01");
    long id = resourceId(post("mifos", EVENT_COMPANY, body));
    assertThat(events(id))
        .isEqualTo(
            "LegalFigureCreatedBusinessEvent|LegalFigure|"
                + "org.apache.fineract.avro.generic.v1.CommandProcessingResultV1|2026-12-14");

    var stale = body.deepCopy();
    stale.addProperty("version", 3);
    assertError(request("mifos", stale).put(root(EVENT_COMPANY) + "/" + id), 409, "version.stale");
    var update = body.deepCopy();
    update.addProperty("version", 0);
    update.addProperty("firstName", "Elena Sofía");
    request("mifos", update).put(root(EVENT_COMPANY) + "/" + id).then().statusCode(200);
    request("mifos", removal(1, false))
        .delete(root(EVENT_COMPANY) + "/" + id)
        .then()
        .statusCode(200);
    assertThat(events(id).lines().map(line -> line.split("\\|")[0]))
        .containsExactly(
            "LegalFigureCreatedBusinessEvent",
            "LegalFigureUpdatedBusinessEvent",
            "LegalFigureRemovedBusinessEvent");
    // Identifiers only: no identity value is ever serialized into an event.
    assertThat(
            query(
                """
        SELECT bool_and(position(convert_to(%s,'UTF8') IN data)=0
          AND position(convert_to(%s,'UTF8') IN data)=0
          AND position(convert_to('Elena','UTF8') IN data)=0)
        FROM m_external_event WHERE aggregate_root_id=%d AND type LIKE 'LegalFigure%%'
        """
                    .formatted(sqlLiteral(RFC_E), sqlLiteral("555555555"), id)))
        .isEqualTo("t");

    changeMakerChecker(true);
    try {
      String created = createdEvents();
      var pending = natural(Set.of(BENEFICIAL_OWNER), RFC_D, "Sofía", "Torres");
      long rejected = pending(post(EDITOR, EVENT_COMPANY, pending));
      assertThat(createdEvents()).isEqualTo(created);
      decide(CHECKER, rejected, "reject").then().statusCode(200);
      assertThat(createdEvents()).isEqualTo(created);
      long approved = pending(post(EDITOR, EVENT_COMPANY, pending));
      assertThat(createdEvents()).isEqualTo(created);
      long figure = resourceId(decide(CHECKER, approved, "approve"));
      assertThat(createdEvents()).isEqualTo(String.valueOf(Long.parseLong(created) + 1));
      assertThat(events(figure)).startsWith("LegalFigureCreatedBusinessEvent|");
    } finally {
      changeMakerChecker(false);
    }
  }

  @Test
  void documentMonitoringNotifiesAuthorizedUsersOnceAtTheTenantBusinessDate() throws Exception {
    long expiring = documentFigure(MONITOR_COMPANY, RFC_A, "Ana", "111111111");
    long expired = documentFigure(MONITOR_COMPANY, RFC_B, "Berta", "222222222");
    long attorney =
        resourceId(
            post("mifos", MONITOR_COMPANY, natural(Set.of(ATTORNEY), RFC_C, "Carmen", "Ruiz")));
    documentFigure(MONITOR_COMPANY, RFC_D, "Dora", "444444444");
    long removed = documentFigure(MONITOR_COMPANY, RFC_E, "Eva", "555555555");
    request("mifos", removal(0, false))
        .delete(root(MONITOR_COMPANY) + "/" + removed)
        .then()
        .statusCode(200);
    setExpiry(expiring, "2026-12-14");
    setExpiry(expired, "2026-12-13");
    setExpiry(removed, "2026-12-01");
    revokePower(attorney, "2026-12-01");

    assertThat(runJob()).isEqualTo("success");
    // Expiry on the business date itself is still EXPIRING, whatever the server clock says.
    assertThat(alerts(MONITOR_COMPANY))
        .isEqualTo(
            String.join(
                ",",
                expiring + ":IDENTIFICATION:EXPIRING:2026-12-14:2026-12-14:2",
                expired + ":IDENTIFICATION:EXPIRED:2026-12-13:2026-12-14:2",
                attorney + ":POWER_OF_ATTORNEY:REVOKED:2026-12-01:2026-12-14:2"));
    assertThat(recipients(MONITOR_COMPANY)).isEqualTo("lf2-alert-branch,lf2-alert-head");
    String content = notifications(MONITOR_COMPANY);
    assertThat(content)
        .contains(
            "1 expired identification(s)",
            "1 identification(s) expiring within 30 days",
            "1 revoked power(s) of attorney",
            "Ana Prueba")
        .doesNotContain(RFC_A, RFC_B, "111111111", "222222222", "Eva");

    assertThat(runJob()).isEqualTo("success");
    assertThat(alerts(MONITOR_COMPANY).split(",")).hasSize(3);
    assertThat(notifications(MONITOR_COMPANY).lines()).hasSize(1);

    // A renewed and again expired identification is a new condition.
    setExpiry(expired, "2026-12-10");
    assertThat(runJob()).isEqualTo("success");
    assertThat(alerts(MONITOR_COMPANY).split(",")).hasSize(4);
    var renewed = notifications(MONITOR_COMPANY).lines().toList();
    assertThat(renewed).hasSize(2);
    assertThat(renewed.getLast())
        .contains("1 expired identification(s)")
        .doesNotContain("revoked", "expiring");

    // Another scheduler instance claims the condition first: the job waits for its claim and
    // then leaves the condition to it, so nobody is notified twice.
    long race = documentFigure(RACE_COMPANY, RFC_A, "Ana", "666666666");
    setExpiry(race, "2026-12-12");
    try (var other =
        DriverManager.getConnection(
            postgres.getJdbcUrl().replace("/fineract_default?", "/" + DATABASE + "?"),
            postgres.getUsername(),
            postgres.getPassword())) {
      other.setAutoCommit(false);
      try (var claim =
          other.prepareStatement(
              """
              INSERT INTO m_legal_figure_document_alert (figure_id, company_client_id,
                document_type, status, reference_date, business_date, recipient_count, created_on)
              VALUES (?, ?, 'IDENTIFICATION', 'EXPIRED', DATE '2026-12-12', DATE '2026-12-14', 1,
                CURRENT_TIMESTAMP)
              """)) {
        claim.setLong(1, race);
        claim.setLong(2, RACE_COMPANY);
        claim.executeUpdate();
      }
      String previous = lastJobRun();
      triggerJob();
      awaitClaimWait();
      other.commit();
      assertThat(awaitJob(previous)).isEqualTo("success");
    }
    assertThat(alerts(RACE_COMPANY))
        .isEqualTo(race + ":IDENTIFICATION:EXPIRED:2026-12-12:2026-12-14:1");
    assertThat(notifications(RACE_COMPANY)).isEmpty();
  }

  @Test
  void migrationDryRunLiveRunRemediationAndReadiness() throws Exception {
    enableEvents();
    createLegacyTables();
    capital(MIGRATION_A, 200, null).then().statusCode(200);
    var existing = natural(Set.of(BENEFICIAL_OWNER), RFC_A, "Élodie", "Moreno");
    existing.addProperty("secondLastName", "Luna");
    resourceId(post("mifos", MIGRATION_C, existing));

    request(READER, profile(true, 2).toString())
        .post(API + "/legal-figure-migrations")
        .then()
        .statusCode(403);
    get(READER, API + "/legal-figure-migrations/readiness").then().statusCode(403);
    var unregistered = profile(true, 2);
    unregistered
        .getAsJsonArray("sources")
        .get(0)
        .getAsJsonObject()
        .addProperty("table", "entity_legal_details");
    assertError(migrate(unregistered), 400, "migration.table.not.registered");
    var missingColumn = profile(true, 2);
    missingColumn
        .getAsJsonArray("sources")
        .get(0)
        .getAsJsonObject()
        .getAsJsonObject("columns")
        .addProperty("gender", "gender_column");
    assertError(migrate(missingColumn), 400, "migration.column.not.found");

    // Dry run: everything is validated by the regular write path and then rolled back.
    String createdBefore = createdEvents();
    var dry = migrate(profile(true, 2));
    dry.then()
        .statusCode(200)
        .body("dryRun", equalTo(true))
        .body("sourceRecords", equalTo(10))
        .body("hasMore", equalTo(true));
    long dryId = dry.jsonPath().getLong("id");
    String runPath = API + "/legal-figure-migrations/" + dryId;
    get(BRANCH_EDITOR, runPath).then().statusCode(403);
    get(BRANCH_EDITOR, runPath + "/items").then().statusCode(403);
    get(BRANCH_EDITOR, API + "/legal-figure-migrations/readiness").then().statusCode(403);
    request(BRANCH_EDITOR, "{}").post(runPath + "/continue").then().statusCode(403);
    request(BRANCH_EDITOR, profile(true, 2).toString())
        .post(API + "/legal-figure-migrations")
        .then()
        .statusCode(403);
    try (var other =
            DriverManager.getConnection(
                postgres.getJdbcUrl().replace("/fineract_default?", "/" + DATABASE + "?"),
                postgres.getUsername(),
                postgres.getPassword());
        var statement = other.createStatement()) {
      other.setAutoCommit(false);
      statement
          .executeQuery("SELECT id FROM m_legal_figure_migration_lock WHERE id = 1 FOR UPDATE")
          .close();
      assertError(resume(dryId), 409, "migration.run.busy");
      assertError(migrate(profile(true, 2)), 409, "migration.run.busy");
      other.rollback();
    }
    var dryDone = resume(dryId);
    dryDone
        .then()
        .statusCode(200)
        .body("status", equalTo("COMPLETED"))
        .body("hasMore", equalTo(false))
        .body("processedRecords", equalTo(10))
        .body("counts.WOULD_MIGRATE", equalTo(2))
        .body("counts.MISSING_RFC", equalTo(1))
        .body("counts.UNCONVERTIBLE_PERCENTAGE", equalTo(1))
        .body("counts.UNRESOLVED_DOCUMENT", equalTo(1))
        .body("counts.CONFLICTING_IDENTITY", equalTo(1))
        .body("counts.MISSING_CAPITAL", equalTo(1))
        .body("counts.EXISTING_FIGURE", equalTo(1));
    assertError(resume(dryId), 409, "migration.run.completed");
    assertThat(createdEvents()).isEqualTo(createdBefore);
    assertThat(
            query(
                """
        SELECT (SELECT count(*) FROM m_client_legal_figure WHERE company_client_id IN (9157305, 9157306))
          + (SELECT count(*) FROM m_legal_figure_migration_source)
        """))
        .isEqualTo("0");

    // Live run in batches of one company; only one live run at a time.
    var live = migrate(profile(false, 1));
    live.then()
        .statusCode(200)
        .body("status", equalTo("PROCESSING"))
        .body("hasMore", equalTo(true));
    long liveId = live.jsonPath().getLong("id");
    assertError(migrate(profile(false, 1)), 409, "migration.run.in.progress");
    var done = finish(liveId);
    done.then()
        .body("counts.MIGRATED", equalTo(2))
        .body("counts.MISSING_RFC", equalTo(1))
        .body("counts.UNCONVERTIBLE_PERCENTAGE", equalTo(1))
        .body("counts.UNRESOLVED_DOCUMENT", equalTo(1))
        .body("counts.CONFLICTING_IDENTITY", equalTo(1))
        .body("counts.MISSING_CAPITAL", equalTo(1))
        .body("counts.EXISTING_FIGURE", equalTo(1))
        .body("mergedGroups", equalTo(1))
        .body("mergedRows", equalTo(1))
        .body("profile.sources[0].columns.rfc", equalTo("tax_id"));

    long merged = ids(get("mifos", root(MIGRATION_A))).getFirst();
    get("mifos", root(MIGRATION_A) + "/" + merged)
        .then()
        .statusCode(200)
        .body("identity.firstName", equalTo("Élodie"))
        .body("identity.secondLastName", equalTo("Luna"))
        .body("identity.rfc", equalTo(RFC_A))
        .body("roles", containsInAnyOrder("SHAREHOLDER", "BENEFICIAL_OWNER"))
        .body("shareholding.shares", equalTo(50))
        .body("controlCriteria.code", containsInAnyOrder("DIRECTS_MANAGEMENT", "CAPITAL_25"));
    // The figure is created now by the migration user; the legacy rows are its provenance.
    get("mifos", root(MIGRATION_A) + "/" + merged + "/history")
        .then()
        .body("pageItems[0].action", equalTo("CREATED"))
        .body("pageItems[0].actor.username", equalTo("mifos"))
        .body("pageItems[0].migration.runId", equalTo((int) liveId))
        .body(
            "pageItems[0].migration.sources",
            contains("entity_shareholding_individuals:1", "entity_ubo_natural_persons:1"));
    assertThat(
            query(
                "SELECT count(*) FROM m_external_event WHERE type='LegalFigureCreatedBusinessEvent'"
                    + " AND aggregate_root_id="
                    + merged))
        .isEqualTo("1");
    assertThat(
            query(
                """
        SELECT (SELECT count(*) FROM entity_shareholding_individuals) || ','
          || (SELECT count(*) FROM entity_ubo_natural_persons) || ','
          || (SELECT tax_id FROM entity_shareholding_individuals WHERE id=1) || ','
          || (SELECT string_agg(source_table || ':' || source_row_id, ' ' ORDER BY source_table, source_row_id)
              FROM m_legal_figure_migration_source)
        """))
        .isEqualTo(
            "5,5, mole850315ab2 ,entity_shareholding_individuals:1 entity_ubo_natural_persons:1"
                + " entity_ubo_natural_persons:4");

    var conflicts =
        get(
            "mifos",
            API + "/legal-figure-migrations/" + liveId + "/items",
            "category",
            "CONFLICTING_IDENTITY");
    conflicts
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems[0].outcome", equalTo("QUARANTINED"))
        .body("pageItems[0].reasonCodes", contains("conflict:firstName"))
        .body("pageItems[0].maskedRfc", equalTo("SOTL******R22"))
        .body("pageItems[0].companyId", equalTo((int) MIGRATION_A))
        .body("pageItems[0].sources.rowId", contains(2, 3));
    assertThat(conflicts.asString()).doesNotContain(RFC_D, "Sofía", "Sonia");
    get("mifos", API + "/legal-figure-migrations/" + liveId + "/items")
        .then()
        .body("totalFilteredRecords", equalTo(8));
    assertError(
        get("mifos", API + "/legal-figure-migrations/" + liveId + "/items", "category", "NOPE"),
        400,
        "migration.category.invalid");

    // Cutover readiness: explicit write access to a legacy datatable blocks the switch.
    var readiness = get("mifos", API + "/legal-figure-migrations/readiness");
    readiness
        .then()
        .statusCode(200)
        .body("ready", equalTo(false))
        .body(check("MIGRATION_COMPLETED") + ".passed", equalTo(true))
        .body(check("NO_UNRESOLVED_ITEMS") + ".passed", equalTo(false))
        .body(check("NO_UNRESOLVED_ITEMS") + ".details.unresolved", equalTo(5))
        .body(check("LEGACY_WRITES_REVOKED") + ".passed", equalTo(true))
        .body(check("EVENTS_ENABLED") + ".passed", equalTo(true))
        .body(
            "legacyTables.find { it.table == 'entity_ubo_natural_persons' }.registered",
            equalTo(true));
    executeSql(
        """
        INSERT INTO m_role_permission(role_id, permission_id)
        SELECT r.id, p.id FROM m_role r, m_permission p
        WHERE r.name='LF2 editor' AND p.code='CREATE_entity_ubo_natural_persons'
        """);
    get("mifos", API + "/legal-figure-migrations/readiness")
        .then()
        .body(check("LEGACY_WRITES_REVOKED") + ".passed", equalTo(false))
        .body(
            "legacyTables.find { it.table == 'entity_ubo_natural_persons' }.rolesWithWriteAccess",
            equalTo(1));
    executeSql(
        """
        DELETE FROM m_role_permission WHERE permission_id IN
          (SELECT id FROM m_permission WHERE code='CREATE_entity_ubo_natural_persons')
        """);

    // Remediate the quarantined source rows and run again: migrated rows are not written twice.
    executeSql(
        """
        UPDATE entity_shareholding_individuals SET percentage=12.5 WHERE id=2;
        UPDATE entity_shareholding_individuals SET tax_id=%s WHERE id=3;
        UPDATE entity_shareholding_individuals SET id_expiry=DATE '2027-12-01' WHERE id=4;
        UPDATE entity_ubo_natural_persons SET name='Sofía' WHERE id=3;
        """,
        RFC_F);
    capital(MIGRATION_B, 100, null).then().statusCode(200);
    // Lose a batch after earlier identity transactions commit, then retry the same run.
    executeSql(
        """
        CREATE FUNCTION lf2_interrupt_migration() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          IF NEW.source_table = 'entity_shareholding_individuals' AND NEW.source_row_id = 4 THEN
            RAISE EXCEPTION 'synthetic migration interruption';
          END IF;
          RETURN NEW;
        END;
        $$;
        CREATE TRIGGER lf2_interrupt_migration BEFORE INSERT ON m_legal_figure_migration_source
          FOR EACH ROW EXECUTE FUNCTION lf2_interrupt_migration();
        """);
    long interrupted;
    try {
      assertError(migrate(profile(false, 100)), 409, "migration.batch.interrupted");
      interrupted =
          Long.parseLong(
              query(
                  "SELECT id FROM m_legal_figure_migration_run WHERE status = 'PROCESSING' AND dry_run = false"));
      assertThat(
              query(
                  """
          SELECT COUNT(*) FROM m_legal_figure_migration_source
          WHERE source_table = 'entity_shareholding_individuals' AND source_row_id IN (2, 3)
          """))
          .isEqualTo("2");
      assertThat(
              query(
                  """
          SELECT COUNT(*) FROM m_client_legal_figure
          WHERE company_client_id = 9157305 AND active_rfc = 'GAMC880808K10'
          """))
          .isEqualTo("0");
    } finally {
      executeSql(
          """
          DROP TRIGGER lf2_interrupt_migration ON m_legal_figure_migration_source;
          DROP FUNCTION lf2_interrupt_migration();
          """);
    }
    var rerun = finish(interrupted);
    rerun
        .then()
        .body("counts.ALREADY_MIGRATED", equalTo(2))
        .body("counts.MIGRATED", equalTo(5))
        .body("counts.EXISTING_FIGURE", equalTo(1));
    assertThat(ids(get("mifos", root(MIGRATION_A)))).hasSize(5);
    assertThat(ids(get("mifos", root(MIGRATION_B)))).hasSize(2);
    assertThat(ids(get("mifos", root(MIGRATION_C)))).hasSize(1);
    get("mifos", root(MIGRATION_A) + "/summary")
        .then()
        .body("capital.assignedShares", equalTo(90))
        .body("roleCounts.beneficialOwners", equalTo(2));

    executeSql("UPDATE job SET is_active=true WHERE short_name='LF_DOCS'");
    try {
      get("mifos", API + "/legal-figure-migrations/readiness")
          .then()
          .body("ready", equalTo(true))
          .body(check("NO_UNRESOLVED_ITEMS") + ".details.unresolved", equalTo(0));
    } finally {
      executeSql("UPDATE job SET is_active=false WHERE short_name='LF_DOCS'");
    }
  }

  // ------------------------------------------------------------ helpers

  private static void createLegacyTables() {
    executeSql(
        """
        CREATE TABLE entity_shareholding_individuals (id BIGSERIAL PRIMARY KEY,
          client_id BIGINT NOT NULL REFERENCES m_client(id), tax_id VARCHAR(20),
          curp VARCHAR(18), first_name VARCHAR(100), paternal VARCHAR(100), maternal VARCHAR(100),
          nationality VARCHAR(50), percentage NUMERIC(9,4), scian BIGINT, sinco BIGINT,
          id_type VARCHAR(50), id_folio VARCHAR(30), id_expiry DATE);
        CREATE TABLE entity_ubo_natural_persons (id BIGSERIAL PRIMARY KEY,
          client_id BIGINT NOT NULL REFERENCES m_client(id), rfc VARCHAR(20), curp VARCHAR(18), name VARCHAR(100),
          surname VARCHAR(100), second_surname VARCHAR(100), nationality VARCHAR(50),
          id_type VARCHAR(50), id_folio VARCHAR(30), id_expiry DATE);
        INSERT INTO entity_shareholding_individuals (client_id, tax_id, curp, first_name, paternal,
          maternal, nationality, percentage, scian, sinco, id_type, id_folio, id_expiry) VALUES
          (9157305, ' mole850315ab2 ', 'MOLE850315MDFRPL04', 'Élodie', 'Moreno', 'Luna', 'mexicana', 25, SCIAN_ID, SINCO_ID,
            'Cédula profesional', 'CP-1001', NULL),
          (9157305, 'PERJ770101QW7', 'PERJ770101HNERRN00', 'Pedro', 'Pérez', NULL, 'MEXICANA', 12.3456, SCIAN_ID, SINCO_ID,
            'Cédula profesional', 'CP-1002', NULL),
          (9157305, NULL, 'LURE810202MDFCSS02', 'Rosa', 'Lucero', NULL, 'Mexicana', 2.5, SCIAN_ID, SINCO_ID,
            'Cédula profesional', 'CP-1003', NULL),
          (9157305, 'GAMC880808K10', 'GAMC880808HDFMMB06', 'Gabriel', 'Gámez', NULL, 'Mexicana', 5, SCIAN_ID, SINCO_ID,
            'INE', '123456789', DATE '2026-12-01'),
          (9157306, 'BEHL700707PZA', 'BEHL700707MDFRRT00', 'Beatriz', 'Hernández', NULL, 'Mexicana', 10, SCIAN_ID, SINCO_ID,
            'Cédula profesional', 'CP-1005', NULL);
        INSERT INTO entity_ubo_natural_persons (client_id, rfc, curp, name, surname, second_surname,
          nationality, id_type, id_folio, id_expiry) VALUES
          (9157305, 'MOLE850315AB2', 'MOLE850315MDFRPL04', 'ELODIE', 'moreno', 'luna', 'Mexicana', 'Cedula Profesional',
            'CP-1001', NULL),
          (9157305, 'SOTL920412R22', 'SOTL920412MDFTRF00', 'Sofía', 'Torres', NULL, 'Mexicana', 'Cédula profesional',
            'CP-2001', NULL),
          (9157305, 'SOTL920412R22', 'SOTL920412MDFTRF00', 'Sonia', 'Torres', NULL, 'Mexicana', 'Cédula profesional',
            'CP-2001', NULL),
          (9157306, 'PERJ770101QW7', 'PERJ770101HNERRN00', 'Pedro', 'Pérez', NULL, 'Mexicana', 'Cédula profesional',
            'CP-2004', NULL),
          (9157307, 'MOLE850315AB2', 'MOLE850315MDFRPL04', 'Élodie', 'Moreno', 'Luna', 'Mexicana', 'Cédula profesional',
            'CP-2005', NULL);
        """
            .replace("SCIAN_ID", Long.toString(industryClassId))
            .replace("SINCO_ID", Long.toString(occupationId)));
    for (String table : List.of("entity_shareholding_individuals", "entity_ubo_natural_persons")) {
      request("mifos", "{}")
          .post(API + "/datatables/register/" + table + "/m_client")
          .then()
          .log()
          .ifValidationFails()
          .statusCode(200);
    }
  }

  private static JsonObject profile(boolean dryRun, int batchSize) {
    return com.google.gson.JsonParser.parseString(
            """
            {"dryRun":%s,"batchSize":%d,"sources":[
              {"table":"entity_shareholding_individuals","personType":"NATURAL","roles":["SHAREHOLDER"],
               "columns":{"rfc":"tax_id","curp":"curp","firstName":"first_name","lastName":"paternal",
                 "secondLastName":"maternal","nationality":"nationality",
                 "ownershipPercentage":"percentage","industryClassId":"scian","occupationId":"sinco",
                 "identificationType":"id_type","identificationFolio":"id_folio",
                 "identificationExpiry":"id_expiry"}},
              {"table":"entity_ubo_natural_persons","personType":"NATURAL","roles":["BENEFICIAL_OWNER"],
               "controlCriteria":["DIRECTS_MANAGEMENT"],
               "columns":{"rfc":"rfc","curp":"curp","firstName":"name","lastName":"surname",
                 "secondLastName":"second_surname","nationality":"nationality",
                 "identificationType":"id_type","identificationFolio":"id_folio",
                 "identificationExpiry":"id_expiry"}}]}
            """
                .formatted(dryRun, batchSize))
        .getAsJsonObject();
  }

  private static Response migrate(JsonObject profile) {
    return request("mifos", profile.toString()).post(API + "/legal-figure-migrations");
  }

  private static Response resume(long runId) {
    return request("mifos", "{}").post(API + "/legal-figure-migrations/" + runId + "/continue");
  }

  private static Response finish(long runId) {
    Response response = get("mifos", API + "/legal-figure-migrations/" + runId);
    for (int calls = 0; response.jsonPath().getBoolean("hasMore"); calls++) {
      assertThat(calls).isLessThan(10);
      response = resume(runId);
      response.then().log().ifValidationFails().statusCode(200);
    }
    response.then().body("status", equalTo("COMPLETED"));
    return response;
  }

  private static String check(String code) {
    return "checks.find { it.code == '" + code + "' }";
  }

  private static long documentFigure(long company, String rfc, String firstName, String folio) {
    var body = natural(Set.of(BENEFICIAL_OWNER), rfc, firstName, "Prueba");
    ine(body, folio, "2027-06-30");
    return resourceId(post("mifos", company, body));
  }

  private static void setExpiry(long figureId, String date) {
    executeSql(
        "UPDATE m_legal_figure_identification SET expiry_date=DATE %s WHERE figure_id=%s",
        date, figureId);
  }

  private static void revokePower(long figureId, String date) {
    executeSql(
        """
        UPDATE m_legal_figure_power_of_attorney SET status='REVOKED', revoked_on=DATE %s
        WHERE figure_id=%s
        """,
        date, figureId);
  }

  private static String alerts(long company) {
    return query(
        """
        SELECT string_agg(figure_id || ':' || document_type || ':' || status || ':'
            || reference_date || ':' || business_date || ':' || recipient_count, ','
          ORDER BY figure_id, document_type, reference_date)
        FROM m_legal_figure_document_alert WHERE company_client_id=%d
        """
            .formatted(company));
  }

  private static String recipients(long company) {
    return query(
        """
        SELECT string_agg(u.username, ',' ORDER BY u.username)
        FROM notification_generator g JOIN notification_mapper m ON m.notification_id=g.id
          JOIN m_appuser u ON u.id=m.user_id
        WHERE g.action=%s AND g.object_identifier=%d AND g.is_system_generated=true
        """
            .formatted(sqlLiteral(ALERT), company));
  }

  private static String notifications(long company) {
    return query(
        """
        SELECT string_agg(notification_content, E'\\n' ORDER BY id)
        FROM notification_generator WHERE action=%s AND object_identifier=%d
        """
            .formatted(sqlLiteral(ALERT), company));
  }

  private static String jobId() {
    return query("SELECT id FROM job WHERE short_name='LF_DOCS'");
  }

  private static String lastJobRun() {
    return query("SELECT COALESCE(MAX(id), 0) FROM job_run_history WHERE job_id=" + jobId());
  }

  private static void triggerJob() {
    request("mifos", "{}")
        .queryParam("command", "executeJob")
        .post(API + "/jobs/" + jobId())
        .then()
        .statusCode(202);
  }

  private static String runJob() throws InterruptedException {
    String previous = lastJobRun();
    triggerJob();
    return awaitJob(previous);
  }

  private static String awaitJob(String previous) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    do {
      String status =
          query(
              "SELECT LOWER(status) FROM job_run_history WHERE job_id=%s AND id>%s"
                      .formatted(jobId(), previous)
                  + " ORDER BY id DESC LIMIT 1");
      if (!status.isEmpty()) {
        return status;
      }
      Thread.sleep(300);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("The legal figure document job did not finish.");
  }

  /** Waits until the job's alert insert blocks on the uncommitted claim of the other instance. */
  private static void awaitClaimWait() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    do {
      String waiting =
          query(
              """
              SELECT count(*) FROM pg_stat_activity
              WHERE datname=%s AND wait_event_type='Lock' AND pid <> pg_backend_pid()
                AND query LIKE '%%INSERT INTO m_legal_figure_document_alert%%'
              """
                  .formatted(sqlLiteral(DATABASE)));
      if (!"0".equals(waiting)) {
        return;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("The job never waited for the other instance's claim.");
  }

  private static void enableEvents() {
    request(
            "mifos",
            """
            {"externalEventConfigurations":{"LegalFigureCreatedBusinessEvent":true,
              "LegalFigureUpdatedBusinessEvent":true,"LegalFigureRemovedBusinessEvent":true}}
            """)
        .put(API + "/externalevents/configuration")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);
  }

  private static String events(long figureId) {
    return query(
        """
        SELECT string_agg(type || '|' || category || '|' || schema || '|' || business_date, E'\\n' ORDER BY id)
        FROM m_external_event WHERE aggregate_root_id=%d AND type LIKE 'LegalFigure%%'
        """
            .formatted(figureId));
  }

  private static String createdEvents() {
    return query(
        "SELECT count(*) FROM m_external_event WHERE type='LegalFigureCreatedBusinessEvent'");
  }

  private static void changeMakerChecker(boolean enabled) {
    if (enabled) {
      executeSql("UPDATE m_permission SET can_maker_checker=true WHERE code='CREATE_LEGALFIGURE'");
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

  private static JsonObject removal(long version, boolean confirm) {
    JsonObject body = new JsonObject();
    body.addProperty("version", version);
    body.addProperty("reasonId", code("LEGAL_FIGURE_REMOVAL_REASON", "RESIGNATION"));
    body.addProperty("confirmLastRepresentative", confirm);
    return body;
  }

  private static JsonObject natural(
      Set<LegalFigure.Role> roles, String rfc, String firstName, String lastName) {
    var body = LegalFigureInputTest.figure(LegalFigure.PersonType.NATURAL, roles);
    body.addProperty("rfc", rfc);
    body.addProperty("firstName", firstName);
    body.addProperty("lastName", lastName);
    // Foreign nationals need no CURP; the migration fixtures cover Mexican nationals.
    body.addProperty("nationalityId", code("NACIONALIDAD", "EXTRANJERA"));
    body.getAsJsonObject("identification")
        .addProperty("idTypeId", code("Customer Identifier", "CEDULA PROFESIONAL"));
    if (roles.contains(SHAREHOLDER)) {
      body.getAsJsonObject("shareholding").addProperty("industryClassId", industryClassId);
      body.getAsJsonObject("shareholding").addProperty("occupationId", occupationId);
    }
    if (roles.contains(BOARD_MEMBER)) {
      body.getAsJsonObject("position")
          .addProperty("boardPositionId", code("BOARD_POSITION", "MEMBER"));
    }
    return body;
  }

  private static void ine(JsonObject body, String folio, String expiryDate) {
    var identification = body.getAsJsonObject("identification");
    identification.addProperty("idTypeId", code("Customer Identifier", "INE"));
    identification.addProperty("folio", folio);
    identification.addProperty("expiryDate", expiryDate);
  }

  private static long code(String catalog, String value) {
    return Long.parseLong(
        query(
            """
            SELECT v.id FROM m_code_value v JOIN m_code c ON c.id=v.code_id
            WHERE c.code_name=%s AND UPPER(v.code_value)=%s
            """
                .formatted(sqlLiteral(catalog), sqlLiteral(value))));
  }

  private static List<Long> ids(Response response) {
    response.then().log().ifValidationFails().statusCode(200);
    return response.jsonPath().getList("pageItems.id", Long.class);
  }

  private static String row(long figureId) {
    return "pageItems.find { it.id == " + figureId + " }";
  }

  private static String change(int entry, String field) {
    return "pageItems[" + entry + "].changes.find { it.field == '" + field + "' }";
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
    return request(user, body.toString()).post(root(company));
  }

  private static Response get(String user, String path, Object... parameters) {
    var spec = spec(user);
    for (int i = 0; i < parameters.length; i += 2) {
      spec.queryParam((String) parameters[i], parameters[i + 1]);
    }
    return spec.get(path);
  }

  private static RequestSpecification request(String user, Object body) {
    return spec(user).contentType("application/json").body(body.toString());
  }

  private static RequestSpecification spec(String user) {
    return given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .auth()
        .preemptive()
        .basic(user, "password")
        .header("Fineract-Platform-TenantId", TENANT)
        .accept("application/json");
  }

  private static void executeSql(String sql, Object... parameters) {
    String[] literals =
        java.util.Arrays.stream(parameters)
            .map(SavingsIntegrationTestBase::sqlLiteral)
            .toArray(String[]::new);
    String statement = parameters.length == 0 ? sql : sql.formatted((Object[]) literals);
    query("BEGIN; " + statement + "\n; COMMIT;");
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
}
