/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.api;

import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.HELD_APPLICATION_LOAN_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.HELD_LOAN_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.ID_HASH;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.LOAN_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.UNREPORTED_HOLD_LOAN_ID;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** WEB-1841 against a migrated Fineract, its own document endpoints and synthetic sources. */
class FinancialPanelRegulatoryApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String FILES = "/v2/financial-panel/regulatory/files";
  private static final long PRODUCT_ID = 9_184_100L;

  /** Settled in 2010: its ten years are over, and its source reports no hold. */
  private static final long ENDED_LOAN_ID = 9_184_101L;

  /** Settled in 2026, no hold. */
  private static final long RETAINED_LOAN_ID = 9_184_104L;

  private static final long ACTIVE_LOAN_ID = 9_184_105L;
  private static final long SUBMITTED_LOAN_ID = 9_184_106L;

  private static final String PANEL_USER = "web1841-panel";
  private static final String LOANS_USER = "web1841-loans";

  @BeforeAll
  static void seed() {
    executeSqlInPostgres(
        """
        INSERT INTO m_product_loan (
          id, name, short_name, currency_code, currency_digits, principal_amount,
          interest_method_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, accounting_type
        ) VALUES (%s, 'WEB-1841 Credit', 'W41C', 'USD', 2, 1500.00, 0, 1, 2, 12, 1, 1);

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, fullname, display_name,
          submittedon_date, activation_date, legal_form_enum, created_on_utc, created_by,
          last_modified_on_utc, last_modified_by
        ) VALUES (%s, '9183901', 300, 1, 'Synthetic Company', 'Synthetic Company',
          DATE '2008-01-01', DATE '2008-01-01', 2, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1)
        ON CONFLICT (id) DO NOTHING;
        """,
        PRODUCT_ID, LOAN_CLIENT_ID);
    loan(ENDED_LOAN_ID, 600, "2009-01-04", "2010-03-15");
    loan(HELD_LOAN_ID, 600, "2009-01-04", "2010-03-15");
    loan(UNREPORTED_HOLD_LOAN_ID, 600, "2009-01-04", "2010-03-15");
    loan(RETAINED_LOAN_ID, 600, "2025-01-04", "2026-03-15");
    loan(ACTIVE_LOAN_ID, 300, "2025-01-04", null);
    loan(SUBMITTED_LOAN_ID, 100, null, null);
    loan(HELD_APPLICATION_LOAN_ID, 100, null, null);
    user(PANEL_USER, "READ_FINANCIAL_PANEL", "READ_LOAN");
    user(LOANS_USER, "READ_LOAN", "READ_AUDIT");
  }

  // --- Protection of the documents ---------------------------------------------------------------

  @Test
  void theDocumentsOfAProtectedCreditCannotBeDeletedOrReplaced() {
    refused(ACTIVE_LOAN_ID, "obligations.not.terminated");
    refused(RETAINED_LOAN_ID, "retention.active");
    refused(HELD_LOAN_ID, "legal.hold");
    refused(UNREPORTED_HOLD_LOAN_ID, "legal.hold.unknown");
  }

  @Test
  void aDocumentCanBeDeletedOnceThePeriodEndedWithoutAHold() {
    final long document = upload("loans", ENDED_LOAN_ID);

    delete("loans", ENDED_LOAN_ID, document).statusCode(200);

    assertEquals(0, stored(document));
  }

  @Test
  void theFileOfAnApplicationWithoutACreditIsNotRetained() {
    final long document = upload("loans", SUBMITTED_LOAN_ID);

    delete("loans", SUBMITTED_LOAN_ID, document).statusCode(200);

    assertEquals(0, stored(document));
  }

  @Test
  void anApplicationUnderAHoldCannotBeDeletedWithItsFile() {
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .delete(API + "/v1/loans/" + HELD_APPLICATION_LOAN_ID)
        .then()
        .statusCode(403)
        .body(containsString("error.msg.credit.file.protected.legal.hold\""));

    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_loan WHERE id = " + HELD_APPLICATION_LOAN_ID));
  }

  @Test
  void anotherParentInTheUrlDoesNotAvoidTheProtection() {
    final long document = upload("loans", RETAINED_LOAN_ID);

    delete("loans", ENDED_LOAN_ID, document)
        .statusCode(403)
        .body(containsString("error.msg.credit.file.protected.retention.active"));
    delete("clients", LOAN_CLIENT_ID, document)
        .statusCode(403)
        .body(containsString("error.msg.credit.file.protected.retention.active"));

    assertEquals(1, stored(document));
  }

  @Test
  void theDescriptionOfAProtectedDocumentMayChangeAndOtherDocumentsAreNotAffected() {
    final long document = upload("loans", RETAINED_LOAN_ID);
    form("Renamed", null)
        .put(API + "/v1/loans/" + RETAINED_LOAN_ID + "/documents/" + document)
        .then()
        .statusCode(200);
    assertEquals(
        "Renamed",
        querySingleValueInDefaultTenant("SELECT name FROM m_document WHERE id = " + document));

    final long ofClient = upload("clients", LOAN_CLIENT_ID);
    delete("clients", LOAN_CLIENT_ID, ofClient).statusCode(200);
  }

  private static void refused(final long loanId, final String block) {
    final long document = upload("loans", loanId);
    final String location = location(document);

    delete("loans", loanId, document)
        .statusCode(403)
        .body(containsString("error.msg.credit.file.protected." + block + "\""));
    form("Replaced", "other")
        .put(API + "/v1/loans/" + loanId + "/documents/" + document)
        .then()
        .statusCode(403)
        .body(containsString("error.msg.credit.file.protected." + block + "\""));

    assertEquals(1, stored(document));
    assertEquals(location, location(document));
    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .accept(ContentType.ANY)
        .get(API + "/v1/loans/" + loanId + "/documents/" + document + "/attachment")
        .then()
        .statusCode(200)
        .body(containsString("%content"));
  }

  // --- Panel
  // ---------------------------------------------------------------------------------------

  @Test
  void theSummaryNamesItsSourcesAndOmitsWhatNobodyReports() {
    final long before = logged();

    get("/v2/financial-panel/regulatory/summary?quarter=2028-Q1", "mifos")
        .statusCode(200)
        .body("files", greaterThanOrEqualTo(6))
        .body("populationComplete", equalTo(false))
        .body("retention.legalHold", greaterThanOrEqualTo(1))
        .body("cnbv.status", equalTo("AVAILABLE"))
        .body("cnbv.recorded", equalTo(2))
        .body("cnbv.fulfilled", equalTo(1))
        .body("cnbv.fulfilledOnTime", equalTo(1))
        .body("cnbv.pending", equalTo(1))
        .body("cnbv.overdue", equalTo(1))
        .body("deadlines.code", equalTo(List.of("R1", "R2", "R3", "R4", "R5", "R6")))
        .body("deadlines[0].status", equalTo("UNKNOWN"))
        .body("deadlines[0]", not(hasKey("dueOn")))
        .body("deadlines[1].status", equalTo("UPCOMING"))
        .body("deadlines[1].dueOn", equalTo("2099-01-01"))
        .body("c0441.quarter", equalTo("2028-Q1"))
        .body("c0441.submission.status", equalTo("NOT_YET_APPLICABLE"))
        .body("c0441.submission.dueOn", equalTo("2028-04-30"))
        .body("c0441.submissions", not(hasKey("onTime")))
        .body("sources.find { it.scope == 'CREDIT_PIPELINE' }.status", equalTo("UNAVAILABLE"))
        .body("sources.find { it.scope == 'CREDIT_FILES' }.status", equalTo("AVAILABLE"))
        .body("sources.find { it.scope == 'C0441_SUBMISSIONS' }.status", equalTo("UNAVAILABLE"));

    assertEquals(before, logged());
  }

  @Test
  void theFilesAreSearchedAndPagedOnTheServerWithoutPersonalData() {
    final long before = logged();
    get(FILES + "?q=SOL-91841&creditStatus=SETTLED&limit=1&orderBy=applicationId", "mifos")
        .statusCode(200)
        .body(not(containsString(ID_HASH)))
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems.fileKey", equalTo(List.of("LOAN-" + HELD_LOAN_ID)))
        .body("facets.creditStatus.find { it.code == 'SETTLED' }.count", equalTo(2))
        .body("facets.creditStatus.find { it.code == 'ACTIVE' }.count", equalTo(0));
    get(FILES + "?q=" + ACTIVE_LOAN_ID, "mifos")
        .statusCode(200)
        .body("pageItems.fileKey", equalTo(List.of("LOAN-" + ACTIVE_LOAN_ID)))
        .body("pageItems[0].creditStatus", equalTo("ACTIVE"));
    get(FILES + "?legalHold=YES", "mifos")
        .statusCode(200)
        .body("pageItems.fileKey", equalTo(List.of("LOAN-" + HELD_LOAN_ID)))
        .body("pageItems[0].retention.extensionReason", equalTo("LITIGATION"))
        .body("pageItems[0].retention.deletionBlock", equalTo("LEGAL_HOLD"));
    get(FILES + "/LOAN-" + HELD_LOAN_ID, "mifos")
        .statusCode(200)
        .body(not(containsString(ID_HASH)))
        .body("applicationId", equalTo("SOL-" + HELD_LOAN_ID))
        .body("creditStatus", equalTo("SETTLED"))
        .body("retention.retainUntil", equalTo("2020-03-15"))
        .body("certification.status", equalTo("UNKNOWN"))
        .body("", not(hasKey("entries")));

    assertEquals(before, logged());
  }

  @Test
  void theFilesNeedBothPermissionsAndAnUnknownFileIsNotFound() {
    for (String path :
        List.of("/v2/financial-panel/regulatory/summary", FILES, FILES + "/LOAN-" + HELD_LOAN_ID)) {
      get(path, LOANS_USER).statusCode(403);
      get(path, PANEL_USER).statusCode(200);
    }
    get("/v2/financial-panel/regulatory/summary", PANEL_USER)
        .body("cnbv.authorized", equalTo(false))
        .body("cnbv", not(hasKey("recorded")))
        .body("sources.scope", not(hasItem("CNBV_REQUESTS")));
    get(FILES + "/LOAN-987654321", "mifos").statusCode(404);
    get(FILES + "/CRM-SOL-UNKNOWN", "mifos").statusCode(503);
    get(FILES + "/987654321", "mifos").statusCode(400);
    get(FILES + "?officeId=987654321", "mifos").statusCode(403);
    get(FILES + "?retentionStatus=OVER", "mifos")
        .statusCode(400)
        .body("errors[0].parameterName", equalTo("retentionStatus"));
    get("/v2/financial-panel/regulatory/summary?quarter=2028-Q5", "mifos").statusCode(400);
  }

  @Test
  void theRegulatoryPanelOffersNoWriteOperation() {
    for (String path : List.of(FILES, FILES + "/LOAN-" + HELD_LOAN_ID)) {
      for (Method method : List.of(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)) {
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body("{}")
            .request(method, API + path)
            .then()
            .statusCode(405);
      }
    }
  }

  // --- Consultations
  // ---------------------------------------------------------------------------------

  @Test
  void aConsultationKeepsItsDeclaredCategoryReasonAndRequest() {
    final String file = "/v2/credit-applications/" + HELD_LOAN_ID + "/origination-board/file-index";
    final long before = logged();

    get(file + "?consultationCategory=CNBV", "mifos")
        .statusCode(400)
        .body("errors[0].parameterName", equalTo("requestReference"));
    get(file + "?consultationCategory=REGULATOR", "mifos").statusCode(400);
    assertEquals(before, logged());

    get(file, "mifos")
        .statusCode(200)
        .body("accessLog[0].category", nullValue())
        .body("accessLog[0].reason", nullValue());
    get(
            file
                + "?consultationCategory=CNBV&requestReference=SYNTHETIC-CNBV-1"
                + "&consultationReason=File of PEGJ850101HDFRRN09",
            "mifos")
        .statusCode(200)
        .body("accessLog[0].category", equalTo("CNBV"))
        .body("accessLog[0].requestReference", equalTo("SYNTHETIC-CNBV-1"))
        .body("accessLog[0].reason", equalTo("File of \u2026"))
        .body("accessLog[1].category", nullValue())
        .body("entries.certification.status", everyItem(not(equalTo("CERTIFIED"))));
    assertEquals(before + 2, logged());

    get("/v2/financial-panel/regulatory/summary", "mifos")
        .body("cnbv.loggedConsultations", equalTo(1))
        .body("cnbv.fulfilled", equalTo(1));
  }

  // --- Fixtures
  // --------------------------------------------------------------------------------------

  private static void loan(
      final long id, final int status, final String disbursedOn, final String closedOn) {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_loan (
          id, account_no, client_id, product_id, loan_status_id, loan_type_enum,
          currency_code, currency_digits, principal_amount_proposed, principal_amount,
          approved_principal, net_disbursal_amount, interest_method_enum, term_frequency,
          term_period_frequency_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, submittedon_date,
          disbursedon_date, closedon_date, created_on_utc, created_by, last_modified_on_utc,
          last_modified_by
        ) VALUES (%s, %s, %s, %s, %s, 1, 'USD', 2, 1500.00, 1500.00,
          1500.00, 1500.00, 0, 12, 2, 1, 2, 12, 1, DATE '2009-01-02',
          %s::date, %s::date, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1);
        """,
        id, Long.toString(id), LOAN_CLIENT_ID, PRODUCT_ID, status, disbursedOn, closedOn);
  }

  private static void user(final String username, final String... permissions) {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role (name, description, is_disabled) VALUES (%s, 'WEB-1841 test role', false);
        INSERT INTO m_appuser (
          office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
          enabled, last_time_password_updated, password_never_expires
        )
        SELECT 1, %s, 'WEB', 'Restricted', password, 'web1841@example.test',
               false, true, true, true, true, CURRENT_DATE, true
        FROM m_appuser WHERE username = 'mifos';
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u, m_role r WHERE u.username = %s AND r.name = %s;
        """,
        username, username, username, username);
    for (String permission : permissions) {
      executeSqlInDefaultTenant(
          """
          INSERT INTO m_role_permission (role_id, permission_id)
          SELECT r.id, p.id FROM m_role r, m_permission p WHERE r.name = %s AND p.code = %s;
          """,
          username, permission);
    }
  }

  private static long upload(final String parent, final long parentId) {
    return form("Synthetic document", "content")
        .post(API + "/v1/" + parent + "/" + parentId + "/documents")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getLong("resourceId");
  }

  private static ValidatableResponse delete(
      final String parent, final long parentId, final long documentId) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .delete(API + "/v1/" + parent + "/" + parentId + "/documents/" + documentId)
        .then();
  }

  /** Fineract refuses an upload without Content-Length, which a chunked multipart does not have. */
  private static RequestSpecification form(final String name, final String content) {
    final String boundary = "synthetic-boundary";
    final String file =
        content == null
            ? ""
            : "--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"synthetic.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n%PDF-1.4\n%"
                + content
                + "\n%%EOF\n\r\n";
    final String body =
        "--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n"
            + name
            + "\r\n"
            + file
            + "--"
            + boundary
            + "--\r\n";
    return RestAssured.given()
        .config(
            RestAssuredConfig.config()
                .encoderConfig(
                    EncoderConfig.encoderConfig()
                        .appendDefaultContentCharsetToContentTypeIfUndefined(false)))
        .relaxedHTTPSValidation()
        .baseUri("https://localhost")
        .port(getFineractPort())
        .header("Authorization", SavingsTestUtils.basicAuthHeader("mifos", "password"))
        .header("Fineract-Platform-TenantId", SavingsTestUtils.DEFAULT_TENANT)
        .contentType("multipart/form-data; boundary=" + boundary)
        .body(body.getBytes(StandardCharsets.UTF_8));
  }

  private static ValidatableResponse get(final String path, final String username) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password")
        .get(API + path)
        .then();
  }

  private static long stored(final long documentId) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_document WHERE id = " + documentId));
  }

  private static String location(final long documentId) {
    return querySingleValueInDefaultTenant(
        "SELECT location FROM m_document WHERE id = " + documentId);
  }

  private static long logged() {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE loan_id = " + HELD_LOAN_ID));
  }
}
