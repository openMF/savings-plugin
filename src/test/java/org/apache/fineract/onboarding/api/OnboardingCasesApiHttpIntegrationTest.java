/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.api;

import static io.restassured.RestAssured.given;
import static org.apache.fineract.onboarding.synthetic.SyntheticEnrollmentProjectionReader.ACTION_REQUIRED_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticEnrollmentProjectionReader.ID_HASH;
import static org.apache.fineract.onboarding.synthetic.SyntheticEnrollmentProjectionReader.STALE_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticEnrollmentProjectionReader.WITHOUT_INDEX_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticEnrollmentProjectionReader.WON_CLIENT_ID;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.http.ContentType;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OnboardingCasesApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String ONBOARDING_CASES_PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/onboarding/cases";
  private static final String SECOND_TENANT = "web1667";
  private static final long OFFICE_ID = 9_105_600L;
  private static final long VISIBLE_CLIENT_ID = 9_105_601L;
  private static final long ACTIVE_CLIENT_ID = 9_105_602L;
  private static final long HIDDEN_CLIENT_ID = 9_105_603L;
  private static final String NO_ENROLLMENT_PERMISSION_USERNAME = "web1056-client-only";
  private static final String SCOPED_USERNAME = "web1056-scoped";
  private static final String COMMERCIAL_REGISTRATION_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'COMMERCIAL_REGISTRATION' }";
  private static final String BIOMETRICS_LEVEL_1_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'BIOMETRICS_KYC_LEVEL_1' }";
  private static final String KYC_LEVEL_2_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'KYC_LEVEL_2' }";
  private static final String KYC_LEVEL_3_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'KYC_LEVEL_3' }";
  private static final String COMPLIANCE_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'COMPLIANCE' }";
  private static final String ACTIVATION_STAGE =
      "pageItems[0].enrollmentStages.find { it.name == 'ACTIVATION' }";

  @BeforeAll
  static void seedEnrollmentStatusCasesAndUsers() {
    executeSqlInPostgres(
        """
        INSERT INTO m_office (id, parent_id, hierarchy, name, opening_date)
        VALUES (%s, 1, %s, 'WEB-1056 Office', DATE '2026-09-01')
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, firstname, lastname, display_name,
          submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by
        ) VALUES
        (
          %s, '9105601', 100, %s, 'Visible', 'Pending', 'Visible Pending',
          DATE '2026-09-01', NULL, NULL, 1,
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        ),
        (
          %s, '9105602', 300, %s, 'Visible', 'Active', 'Visible Active',
          DATE '2026-09-01', DATE '2026-09-06', 1, 1,
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        ),
        (
          %s, '9105603', 100, 1, 'Hidden', 'Root', 'Hidden Root',
          DATE '2026-09-01', NULL, NULL, 1,
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, firstname, lastname, display_name,
          submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by
        )
        SELECT id, CAST(id AS VARCHAR), CASE WHEN id = 9183702 THEN 300 ELSE 100 END, 9105600,
          'Synthetic', 'Enrollment', 'Synthetic Enrollment', DATE '2026-09-01',
          CASE WHEN id = 9183702 THEN DATE '2026-09-06' END, CASE WHEN id = 9183702 THEN 1 END, 1,
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        FROM generate_series(9183701, 9183704) AS id
        ON CONFLICT (id) DO NOTHING;
        UPDATE m_client SET date_of_birth = DATE '1987-07-13'
          WHERE id = 9105601 OR id BETWEEN 9183701 AND 9183704;

        INSERT INTO m_client_kyc_verification (
          id, client_id, session_id, workflow_id, workflow_version, webhook_type, kyc_status,
          kyc_timestamp, kyc_created_at, created_by, created_on_utc, last_modified_by,
          last_modified_on_utc
        ) VALUES
        (
          91056010, %s, 'web1056-old', 'workflow-a', 1, 'status.updated', 'Declined',
          1, 1, 1, TIMESTAMP '2026-09-01 00:00:00', 1, TIMESTAMP '2026-09-02 00:00:00'
        ),
        (
          91056011, %s, 'web1056-latest', 'workflow-a', 1, 'status.updated', 'Approved',
          1, 1, 1, TIMESTAMP '2026-09-01 00:00:00', 1, TIMESTAMP '2026-09-03 00:00:00'
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client_kyc_decision (
          id, kyc_verification_id, decision_status, decision_workflow_id, decision_created_at,
          created_by, created_on_utc, last_modified_by, last_modified_on_utc
        ) VALUES
        (
          91056011, 91056011, 'Approved', 'workflow-a', TIMESTAMP '2026-09-03 00:00:00',
          1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client_kyc_face_match (
          id, kyc_decision_id, node_id, match_score, match_status, created_by, created_on_utc,
          last_modified_by, last_modified_on_utc
        ) VALUES
        (
          91056011, 91056011, 'face-a', 99.00, 'Approved',
          1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client_kyc_id_verification (
          id, kyc_decision_id, node_id, verification_status, created_by, created_on_utc,
          last_modified_by, last_modified_on_utc
        ) VALUES
        (
          91056011, 91056011, 'id-a', 'Approved',
          1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_client_kyc_aml_screening (
          id, kyc_decision_id, node_id, screening_status, total_hits, created_by, created_on_utc,
          last_modified_by, last_modified_on_utc
        ) VALUES
        (
          91056011, 91056011, 'aml-a', 'Approved', 0,
          1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP
        )
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_role (name, description, is_disabled)
        VALUES ('WEB-1056 client only', 'Enrollment status permission denial role', false)
        ON CONFLICT (name) DO UPDATE SET description = EXCLUDED.description;

        INSERT INTO m_role (name, description, is_disabled)
        VALUES ('WEB-1056 scoped enrollment', 'Enrollment status scoped role', false)
        ON CONFLICT (name) DO UPDATE SET description = EXCLUDED.description;

        INSERT INTO m_appuser (
          office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
          enabled, last_time_password_updated, password_never_expires
        )
        SELECT 1, %s, 'WEB', 'ClientOnly', password, 'web1056-client-only@example.test',
               false, true, true, true, true, CURRENT_DATE, true
        FROM m_appuser WHERE username = 'mifos'
        ON CONFLICT (username) DO UPDATE SET office_id = EXCLUDED.office_id;

        INSERT INTO m_appuser (
          office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
          enabled, last_time_password_updated, password_never_expires
        )
        SELECT %s, %s, 'WEB', 'Scoped', password, 'web1056-scoped@example.test',
               false, true, true, true, true, CURRENT_DATE, true
        FROM m_appuser WHERE username = 'mifos'
        ON CONFLICT (username) DO UPDATE SET office_id = EXCLUDED.office_id;

        INSERT INTO m_role_permission (role_id, permission_id)
        SELECT r.id, p.id FROM m_role r, m_permission p
        WHERE r.name = 'WEB-1056 client only' AND p.code = 'READ_CLIENT'
        ON CONFLICT DO NOTHING;

        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u, m_role r
        WHERE u.username = %s AND r.name = 'WEB-1056 client only'
        ON CONFLICT DO NOTHING;

        INSERT INTO m_role_permission (role_id, permission_id)
        SELECT r.id, p.id FROM m_role r, m_permission p
        WHERE r.name = 'WEB-1056 scoped enrollment'
        AND p.code IN ('READ_CLIENT', 'READ_ENROLLMENT_STATUS')
        ON CONFLICT DO NOTHING;

        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u, m_role r
        WHERE u.username = %s AND r.name = 'WEB-1056 scoped enrollment'
        ON CONFLICT DO NOTHING;
        """,
        OFFICE_ID,
        ".1." + OFFICE_ID + ".",
        VISIBLE_CLIENT_ID,
        OFFICE_ID,
        ACTIVE_CLIENT_ID,
        OFFICE_ID,
        HIDDEN_CLIENT_ID,
        VISIBLE_CLIENT_ID,
        VISIBLE_CLIENT_ID,
        NO_ENROLLMENT_PERMISSION_USERNAME,
        OFFICE_ID,
        SCOPED_USERNAME,
        NO_ENROLLMENT_PERMISSION_USERNAME,
        SCOPED_USERNAME);
  }

  @Test
  void registeredEndpointReturnsSuccessfulEnrollmentJsonFromPostgresSchema() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("clientId", VISIBLE_CLIENT_ID)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems.size()", equalTo(1))
        .body("pageItems[0].clientId", equalTo((int) VISIBLE_CLIENT_ID))
        .body("pageItems[0].kycEvidence.sessionId", equalTo("web1056-latest"))
        .body("pageItems[0].kycEvidence.providerDecisionStatus", equalTo("Approved"))
        .body("pageItems[0].kycEvidence.faceMatchEvidenceSucceeded", equalTo(true))
        .body("pageItems[0].kycEvidence.idVerificationEvidenceSucceeded", equalTo(true))
        .body("pageItems[0].kycEvidence.amlScreeningEvidenceSucceeded", equalTo(true))
        .body(COMMERCIAL_REGISTRATION_STAGE + ".status", equalTo("UNKNOWN"))
        .body(COMMERCIAL_REGISTRATION_STAGE + ".startedAt", equalTo("2026-09-01"))
        .body(BIOMETRICS_LEVEL_1_STAGE + ".status", equalTo("UNKNOWN"))
        .body(KYC_LEVEL_2_STAGE + ".status", equalTo("UNKNOWN"))
        .body(KYC_LEVEL_3_STAGE + ".status", equalTo("UNKNOWN"))
        .body(COMPLIANCE_STAGE + ".status", equalTo("UNKNOWN"))
        .body("pageItems[0].enrollmentStages.aging", everyItem(equalTo(null)));
  }

  @Test
  void unavailableDashboardReturnsFourUnknownStagesWithoutSensitiveDetails() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("view", "enrollment")
        .queryParam("clientId", VISIBLE_CLIENT_ID)
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body("pageItems[0].enrollmentDashboard.sourceStatus", equalTo("UNAVAILABLE"))
        .body("pageItems[0].enrollmentDashboard.status", equalTo("UNKNOWN"))
        .body(
            "pageItems[0].enrollmentDashboard.stages.name",
            contains("COMMERCIAL_REGISTRATION", "BIOMETRICS_KYC", "COMPLIANCE", "ACTIVATION"))
        .body("pageItems[0].enrollmentDashboard.stages.enteredAt", everyItem(equalTo(null)))
        .body("pageItems[0].enrollmentDashboard.stages.lastActionAt", everyItem(equalTo(null)))
        .body(
            "pageItems[0].enrollmentDashboard.stages.aging.trafficLight",
            everyItem(equalTo("UNKNOWN")))
        .body("pageItems[0].enrollmentDashboard.humanDecisions", equalTo(null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("applicationId", null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("maskedIdHash", null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("timeline", null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("fileIndexSummary", null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("retention", null))
        .body("pageItems[0].enrollmentDashboard", hasEntry("c0441", null))
        .body(not(containsString("1987-07-13")))
        .body(not(containsString("\"dateOfBirth\"")))
        .body(not(containsString("\"curp\"")))
        .body(not(containsString("\"rfc\"")))
        .body(not(containsString("\"documents\"")))
        .body(not(containsString("\"bankStatements\"")))
        .body(not(containsString("\"idHash\"")));
  }

  @Test
  void dashboardShowsTheV13FieldsWithoutTheFullIdHashAndIsNotAFileAccess() {
    final long logged = loggedAccesses(ACTION_REQUIRED_CLIENT_ID);
    for (int refresh = 0; refresh < 3; refresh++) {
      dashboard(ACTION_REQUIRED_CLIENT_ID)
          .body("applicationId", equalTo("SOL-" + ACTION_REQUIRED_CLIENT_ID))
          .body("maskedIdHash", equalTo("7c1e…a93f"))
          .body("timeline.title", contains("Proof of address rejected", "In verification"))
          .body("timeline[0].source", equalTo("TWENTY_CRM"))
          .body("fileIndexSummary.status", equalTo("MISSING_ITEMS"))
          .body("fileIndexSummary.indexedCount", equalTo(1))
          .body("fileIndexSummary.requiredCount", equalTo(2))
          .body("fileIndexSummary.missingCount", equalTo(1))
          .body("retention.status", equalTo("NOT_STARTED"))
          .body("retention", hasEntry("retainUntil", null))
          .body("c0441.status", equalTo("NOT_APPLICABLE"))
          .body("stages.find { it.name == 'BIOMETRICS_KYC' }.aging.days", equalTo(12))
          .body("stages.find { it.name == 'BIOMETRICS_KYC' }.aging.trafficLight", equalTo("RED"));
    }
    dashboard(WON_CLIENT_ID)
        .body("status", equalTo("COMPLETED"))
        .body("timeline", equalTo(List.of()))
        .body("fileIndexSummary.status", equalTo("COMPLETE"))
        .body("retention.status", equalTo("ACTIVE"))
        .body("retention.retainUntil", equalTo("2042-06-30"))
        .body("retention.extensionReason", equalTo("AUDIT"))
        .body("c0441.status", equalTo("COMPLETE"));
    dashboard(STALE_CLIENT_ID)
        .body("sourceStatus", equalTo("STALE"))
        .body("", hasEntry("applicationId", null))
        .body("", hasEntry("fileIndexSummary", null));

    assertEquals(logged, loggedAccesses(ACTION_REQUIRED_CLIENT_ID));
  }

  @Test
  void eachFileIndexReadIsReturnedWithExactlyOneNewLogEntry() {
    final long logged = loggedAccesses(ACTION_REQUIRED_CLIENT_ID);

    final var first =
        fileIndex(ACTION_REQUIRED_CLIENT_ID, SCOPED_USERNAME)
            .statusCode(200)
            .body("status", equalTo("MISSING_ITEMS"))
            .body("indexedCount", equalTo(1))
            .body("requiredCount", equalTo(2))
            .body("missingCount", equalTo(1))
            .body(
                "entries.documentType",
                contains("Official identification", "Proof of address", "AML opinion"))
            .body("entries.status", contains("INDEXED", "MISSING", "NOT_YET_REQUIRED"))
            .body("entries[0].stage", equalTo("COMMERCIAL_REGISTRATION"))
            .body("entries[0].system", equalTo("DIDIT"))
            .body("entries[0].externalId", equalTo("did_1"))
            .body("entries[0].custodian", equalTo("Compliance"))
            .body("entries[1]", hasEntry("externalId", null))
            .body("accessLog[0].user", equalTo("WEB Scoped"))
            .body("accessLog[0].role", equalTo("WEB-1056 scoped enrollment"))
            .body("accessLog[0].resource", equalTo("FILE_INDEX"))
            .body(not(containsString(ID_HASH)))
            .body(not(containsString("1987-07-13")))
            .extract()
            .jsonPath();

    assertEquals(logged + 1, loggedAccesses(ACTION_REQUIRED_CLIENT_ID));
    final Instant accessedAt = Instant.parse(first.getString("accessLog[0].accessedAt"));
    assertTrue(Duration.between(accessedAt, Instant.now()).abs().toMinutes() < 5);
    assertEquals(
        "SOL-" + ACTION_REQUIRED_CLIENT_ID + "|" + SCOPED_USERNAME,
        querySingleValueInDefaultTenant(
            "SELECT a.application_id || '|' || u.username FROM m_enrollment_file_access a"
                + " JOIN m_appuser u ON u.id = a.appuser_id WHERE a.client_id = "
                + ACTION_REQUIRED_CLIENT_ID
                + " ORDER BY a.id DESC LIMIT 1"));

    final var second =
        fileIndex(ACTION_REQUIRED_CLIENT_ID, "mifos").statusCode(200).extract().jsonPath();
    assertEquals(logged + 2, loggedAccesses(ACTION_REQUIRED_CLIENT_ID));
    assertNotEquals("WEB Scoped", second.getString("accessLog[0].user"));
    assertEquals("WEB Scoped", second.getString("accessLog[1].user"));
  }

  @Test
  void aWonFileListsSystemExternalIdAndCustodianOfEveryDocument() {
    fileIndex(WON_CLIENT_ID, SCOPED_USERNAME)
        .statusCode(200)
        .body("status", equalTo("COMPLETE"))
        .body("requiredCount", equalTo(3))
        .body("entries.status", everyItem(equalTo("INDEXED")))
        .body("entries.system", everyItem(notNullValue()))
        .body("entries.externalId", everyItem(notNullValue()))
        .body("entries.custodian", everyItem(notNullValue()));
  }

  @Test
  void aFileIndexThatIsNotCurrentOrNotSuppliedIsNeverComplete() {
    for (long clientId : new long[] {VISIBLE_CLIENT_ID, STALE_CLIENT_ID}) {
      fileIndex(clientId, SCOPED_USERNAME)
          .statusCode(200)
          .body("status", equalTo("UNKNOWN"))
          .body("", hasEntry("requiredCount", null))
          .body("", hasEntry("entries", null))
          .body("", hasEntry("accessLog", null));
      assertEquals(0, loggedAccesses(clientId));
    }

    fileIndex(WITHOUT_INDEX_CLIENT_ID, SCOPED_USERNAME)
        .statusCode(200)
        .body("status", equalTo("UNKNOWN"))
        .body("", hasEntry("entries", null))
        .body("accessLog.size()", equalTo(1));
  }

  @Test
  void aFileIndexIsNotReturnedWhenItsAccessCannotBeLogged() {
    executeSqlInDefaultTenant(
        "ALTER TABLE m_enrollment_file_access RENAME TO m_enrollment_file_access_offline;");
    try {
      fileIndex(WON_CLIENT_ID, SCOPED_USERNAME)
          .statusCode(greaterThanOrEqualTo(400))
          .body(not(containsString("did_1")))
          .body(not(containsString("entries")));
    } finally {
      executeSqlInDefaultTenant(
          "ALTER TABLE m_enrollment_file_access_offline RENAME TO m_enrollment_file_access;");
    }
  }

  @Test
  void forbiddenAndOutOfScopeFileIndexReadsReturnAndLogNothing() {
    fileIndex(ACTION_REQUIRED_CLIENT_ID, NO_ENROLLMENT_PERMISSION_USERNAME)
        .statusCode(403)
        .body(not(containsString("did_1")));

    final String hidden =
        fileIndex(HIDDEN_CLIENT_ID, SCOPED_USERNAME)
            .statusCode(404)
            .body(not(containsString("hidden-external-id")))
            .extract()
            .asString();
    final long unknownClientId = 9_183_799L;
    final String unknown =
        fileIndex(unknownClientId, SCOPED_USERNAME).statusCode(404).extract().asString();
    assertEquals(
        unknown.replace(String.valueOf(unknownClientId), ""),
        hidden.replace(String.valueOf(HIDDEN_CLIENT_ID), ""));

    assertEquals(0, loggedAccesses(HIDDEN_CLIENT_ID));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access a JOIN m_appuser u"
                + " ON u.id = a.appuser_id WHERE u.username = '"
                + NO_ENROLLMENT_PERMISSION_USERNAME
                + "'"));
  }

  @Test
  void enrollmentResourcesOfferNoWriteOperation() {
    for (String path :
        List.of(
            ONBOARDING_CASES_PATH,
            ONBOARDING_CASES_PATH + "/" + ACTION_REQUIRED_CLIENT_ID + "/file-index")) {
      for (Method method : List.of(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)) {
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body("{\"crmState\":\"WON\"}")
            .request(method, path)
            .then()
            .statusCode(405);
      }
    }
    dashboard(ACTION_REQUIRED_CLIENT_ID).body("crmState", equalTo("ACTION_REQUIRED"));
  }

  private static ValidatableResponse fileIndex(long clientId, String username) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password")
        .get(ONBOARDING_CASES_PATH + "/" + clientId + "/file-index")
        .then();
  }

  private static ValidatableResponse dashboard(long clientId) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), SCOPED_USERNAME, "password")
        .queryParam("clientId", clientId)
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body(not(containsString(ID_HASH)))
        .body(not(containsString("1987-07-13")))
        .rootPath("pageItems[0].enrollmentDashboard");
  }

  private static long loggedAccesses(long clientId) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE client_id = " + clientId));
  }

  @Test
  void matchingClientIdsAreIsolatedAcrossTenantDatabases() throws Exception {
    final long accountId = createAcquisitionAccount();
    final String boardPath =
        ONBOARDING_CASES_PATH
            + "/"
            + ACTIVE_CLIENT_ID
            + "/accounts/"
            + accountId
            + "/acquisition-board";
    postgresCommand("createdb", "-U", "postgres", "fineract_web1667");
    postgresCommand(
        "sh",
        "-ec",
        "pg_dump -U postgres -d fineract_default | psql -U postgres -v ON_ERROR_STOP=1 -q -d"
            + " fineract_web1667");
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
          SELECT schema_server, 'fineract_web1667', schema_server_port, schema_username,
            schema_password, schema_connection_parameters, master_password_hash, 1, 1, 8,
            auto_update FROM source RETURNING id
        )
        INSERT INTO tenants (identifier, name, timezone_id, oltp_id, report_id)
          SELECT 'web1667', 'Enrollment test tenant', 'UTC', id, id FROM connection
        """);
    postgresCommand(
        "psql",
        "-U",
        "postgres",
        "-v",
        "ON_ERROR_STOP=1",
        "-d",
        "fineract_web1667",
        "-c",
        """
        UPDATE m_client SET display_name = 'Other Tenant Client', status_enum = 300,
          activation_date = DATE '2026-09-06', activatedon_userid = 1 WHERE id = 9105601;
        UPDATE m_savings_account SET status_enum = 200, approvedon_date = DATE '2026-09-08',
          approvedon_userid = 1 WHERE id = %s;
        """
            .formatted(accountId));
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("tenant", SECOND_TENANT)
        .get(SavingsTestUtils.CONTEXT_PATH + "/api/v1/legal-figure-test-tenant")
        .then()
        .statusCode(204);

    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .queryParam("clientId", VISIBLE_CLIENT_ID)
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body("pageItems[0].clientName", equalTo("Visible Pending"))
        .body("pageItems[0].enrollmentDashboard.mifosClientActive", equalTo(false));
    given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .header("Authorization", SavingsTestUtils.basicAuthHeader("mifos", "password"))
        .header("Fineract-Platform-TenantId", SECOND_TENANT)
        .queryParam("clientId", VISIBLE_CLIENT_ID)
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body("pageItems[0].clientName", equalTo("Other Tenant Client"))
        .body("pageItems[0].enrollmentDashboard.mifosClientActive", equalTo(true))
        .body("pageItems[0].enrollmentDashboard.status", equalTo("UNKNOWN"));

    // The other tenant started as a copy, so compare how many accesses each read adds.
    final String countAccesses =
        "SELECT COUNT(*) FROM m_enrollment_file_access WHERE client_id = " + WON_CLIENT_ID;
    final long loggedHere = loggedAccesses(WON_CLIENT_ID);
    final long loggedThere = Long.parseLong(psql("fineract_web1667", countAccesses));
    given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .header("Authorization", SavingsTestUtils.basicAuthHeader("mifos", "password"))
        .header("Fineract-Platform-TenantId", SECOND_TENANT)
        .get(ONBOARDING_CASES_PATH + "/" + WON_CLIENT_ID + "/file-index")
        .then()
        .statusCode(200)
        .body("accessLog.size()", equalTo((int) loggedThere + 1));
    assertEquals(loggedHere, loggedAccesses(WON_CLIENT_ID));
    fileIndex(WON_CLIENT_ID, "mifos").statusCode(200);
    assertEquals(loggedHere + 1, loggedAccesses(WON_CLIENT_ID));
    assertEquals(loggedThere + 1, Long.parseLong(psql("fineract_web1667", countAccesses)));

    SavingsTestUtils.requestSpecWithAuth(
            getFineractPort(), NO_ENROLLMENT_PERMISSION_USERNAME, "password")
        .get(boardPath)
        .then()
        .statusCode(403);
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .get(boardPath)
        .then()
        .statusCode(200)
        .body("stages.find { it.code == 'APPROVAL' }.status", equalTo("PENDING"))
        .body("stages.find { it.code == 'APPROVAL' }.completedOn", equalTo(null));
    given()
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .header("Authorization", SavingsTestUtils.basicAuthHeader("mifos", "password"))
        .header("Fineract-Platform-TenantId", SECOND_TENANT)
        .get(boardPath)
        .then()
        .statusCode(200)
        .body("stages.find { it.code == 'APPROVAL' }.status", equalTo("COMPLETED"))
        .body("stages.find { it.code == 'APPROVAL' }.completedOn", equalTo("2026-09-08"));
  }

  private static long createAcquisitionAccount() {
    final long productId =
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body(
                """
                {"name":"WEB-1668 Savings","shortName":"W168","description":"Acquisition board test",
                 "currencyCode":"USD","digitsAfterDecimal":2,"nominalAnnualInterestRate":0,
                 "interestCompoundingPeriodType":1,"interestPostingPeriodType":4,
                 "interestCalculationType":1,"interestCalculationDaysInYearType":365,
                 "accountingRule":1,"locale":"en"}
                """)
            .post(SavingsTestUtils.CONTEXT_PATH + "/api/v1/savingsproducts")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getLong("resourceId");
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .body(
            """
            {"clientId":%s,"productId":%s,"submittedOnDate":"2026-09-07","dateFormat":"yyyy-MM-dd",
             "locale":"en"}
            """
                .formatted(ACTIVE_CLIENT_ID, productId))
        .post(SavingsTestUtils.CONTEXT_PATH + "/api/v1/savingsaccounts")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getLong("resourceId");
  }

  private static String psql(String database, String query) throws Exception {
    var result = postgres.execInContainer("psql", "-U", "postgres", "-d", database, "-tAc", query);
    assertEquals(0, result.getExitCode(), result.getStderr());
    return result.getStdout().trim();
  }

  private static void postgresCommand(String... command) throws Exception {
    var result = postgres.execInContainer(command);
    assertEquals(0, result.getExitCode(), result.getStderr());
  }

  @Test
  void clientIdFilteringCanReturnEmptyResult() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("clientId", 9_105_699L)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("totalFilteredRecords", equalTo(0))
        .body("pageItems.size()", equalTo(0));
  }

  @Test
  void officeScopingDoesNotLeakRootOfficeCaseToScopedChildOfficeUser() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), SCOPED_USERNAME, "password"))
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("pageItems.clientId", hasItems((int) VISIBLE_CLIENT_ID, (int) ACTIVE_CLIENT_ID))
        .body("pageItems.clientId", not(hasItems((int) HIDDEN_CLIENT_ID)))
        .body(not(containsString("\"enrollmentDashboard\"")));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), SCOPED_USERNAME, "password"))
        .queryParam("clientId", HIDDEN_CLIENT_ID)
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(0))
        .body("pageItems.size()", equalTo(0));
  }

  @Test
  void userWithoutEnrollmentStatusPermissionIsForbidden() {
    given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), NO_ENROLLMENT_PERMISSION_USERNAME, "password"))
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(403);

    given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), NO_ENROLLMENT_PERMISSION_USERNAME, "password"))
        .queryParam("clientId", VISIBLE_CLIENT_ID)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(403);
  }

  @Test
  void unsupportedViewAndInvalidPagingUseValidationResponse() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("view", "workflow")
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(400)
        .contentType(ContentType.JSON)
        .body("errors[0].parameterName", equalTo("view"));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("limit", 0)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(400)
        .contentType(ContentType.JSON)
        .body("errors[0].parameterName", equalTo("limit"));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("offset", -1)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(400)
        .contentType(ContentType.JSON)
        .body("errors[0].parameterName", equalTo("offset"));
  }

  @Test
  void activationSourceComesFromFineractClientLifecycle() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("clientId", ACTIVE_CLIENT_ID)
        .when()
        .get(ONBOARDING_CASES_PATH)
        .then()
        .statusCode(200)
        .body(ACTIVATION_STAGE + ".status", equalTo("COMPLETED"))
        .body(ACTIVATION_STAGE + ".completedAt", equalTo("2026-09-06"))
        .body(ACTIVATION_STAGE + ".source", notNullValue())
        .body("pageItems[0].enrollmentDashboard.mifosClientActive", equalTo(true))
        .body("pageItems[0].enrollmentDashboard.status", equalTo("UNKNOWN"));
  }
}
