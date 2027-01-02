/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.api;

import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.CURP;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.HIDDEN;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.ID_HASH;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.LOAN_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.RENEWAL;
import static org.apache.fineract.onboarding.synthetic.SyntheticCreditOriginationProjectionReader.STALE;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** WEB-1839 against a migrated Fineract and a synthetic CRM. */
class CreditOriginationFileIndexApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String APPLICATIONS = "/v2/credit-applications";
  private static final String LOANS_ONLY = "web1839-loans-only";
  private static final long PRODUCT_ID = 9_183_902L;
  private static final long CLOSED_LOAN_ID = 9_183_903L;

  @BeforeAll
  static void seed() {
    executeSqlInPostgres(
        """
        INSERT INTO m_product_loan (
          id, name, short_name, currency_code, currency_digits, principal_amount,
          interest_method_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, accounting_type
        ) VALUES (%s, 'WEB-1839 Credit', 'W39C', 'USD', 2, 1500.00, 0, 1, 2, 12, 1, 1);

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, fullname, display_name,
          submittedon_date, activation_date, legal_form_enum, created_on_utc, created_by,
          last_modified_on_utc, last_modified_by
        ) VALUES (%s, '9183901', 300, 1, 'Synthetic Company', 'Synthetic Company',
          DATE '2025-01-01', DATE '2025-01-01', 2, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1)
        ON CONFLICT (id) DO NOTHING;

        INSERT INTO m_loan (
          id, account_no, client_id, product_id, loan_status_id, loan_type_enum,
          currency_code, currency_digits, principal_amount_proposed, principal_amount,
          approved_principal, net_disbursal_amount, interest_method_enum, term_frequency,
          term_period_frequency_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, submittedon_date, approvedon_date,
          disbursedon_date, closedon_date, created_on_utc, created_by, last_modified_on_utc,
          last_modified_by
        ) VALUES (%s, '9183903', %s, %s, 600, 1, 'USD', 2, 1500.00, 1500.00,
          1500.00, 1500.00, 0, 12, 2, 1, 2, 12, 1, DATE '2025-01-02', DATE '2025-01-03',
          DATE '2025-01-04', DATE '2026-03-15', CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1);

        INSERT INTO m_role (name, description, is_disabled)
        VALUES ('WEB-1839 loans only', 'Origination board without the file index', false);
        INSERT INTO m_appuser (
          office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
          enabled, last_time_password_updated, password_never_expires
        )
        SELECT 1, %s, 'WEB', 'LoansOnly', password, 'web1839@example.test',
               false, true, true, true, true, CURRENT_DATE, true
        FROM m_appuser WHERE username = 'mifos';
        INSERT INTO m_role_permission (role_id, permission_id)
        SELECT r.id, p.id FROM m_role r, m_permission p
        WHERE r.name = 'WEB-1839 loans only' AND p.code = 'READ_LOAN';
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u, m_role r
        WHERE u.username = 'web1839-loans-only' AND r.name = 'WEB-1839 loans only';
        """,
        PRODUCT_ID, LOAN_CLIENT_ID, CLOSED_LOAN_ID, LOAN_CLIENT_ID, PRODUCT_ID, LOANS_ONLY);
  }

  @Test
  void aRenewalWithAnObsoleteBureauQueryShowsWhatItsScoreCanStillBecome() {
    get("/prospects/" + RENEWAL + "/origination-board", "mifos")
        .statusCode(200)
        .body(not(containsString(ID_HASH)))
        .body(not(containsString(CURP)))
        .body("application.type", equalTo("RENEWAL"))
        .body("application.maskedIdHash.length()", equalTo(9))
        .body("application.previousLoan.reference", equalTo("CR-2025-1"))
        .body("application.officeName", equalTo("Head Office"))
        .body("currentStage", equalTo("PARAMETRIC_SCORE"))
        .body("currentStageAging.trafficLight", equalTo("RED"))
        .body("parametricScore.state", equalTo("FILTERS_PENDING"))
        .body("parametricScore.finalScore", nullValue())
        .body("parametricScore.accumulatedPoints", nullValue())
        .body("parametricScore.provisionalPoints", equalTo(55))
        .body("parametricScore.projection.minimumPoints", equalTo(55))
        .body("parametricScore.projection.maximumPoints", equalTo(95))
        .body("parametricScore.projection.provisional", equalTo(true))
        .body("parametricScore.projection.scenarios.points", contains(95, 85, 65, 55))
        .body("regulatory.updatedBureau.status", equalTo("MISSING_CONSULTATION"))
        .body("regulatory.updatedBureau.blocks", equalTo("PROPOSAL"))
        .body("regulatory.c0441.status", equalTo("NOT_APPLICABLE"))
        .body("regulatory.microcredit.status", equalTo("NOT_APPLICABLE"))
        .body("regulatory.retention.status", equalTo("NOT_STARTED"))
        .body("humanDecisions[0].reason", equalTo("Identity of \u2026 confirmed"))
        .body("fileIndexSummary.status", equalTo("MISSING_ITEMS"))
        .body(
            "fileIndexSummary.missingDocuments",
            hasItems("PROOF_OF_ADDRESS", "BUREAU_CONSULTATION"));

    get("/commercial-portfolio/prospects/" + RENEWAL + "/history", "mifos")
        .statusCode(200)
        .body(not(containsString(CURP)))
        .body("events.find { it.type == 'CRM_HUMAN_DECISION' }.stage", equalTo("ONBOARDING"));
  }

  @Test
  void onlyOpeningTheFileOfAProspectIsLoggedAndNeedsNoClient() {
    final long before = logged(RENEWAL);
    for (int refresh = 0; refresh < 3; refresh++) {
      get("/prospects/" + RENEWAL + "/origination-board", "mifos").statusCode(200);
    }
    assertEquals(before, logged(RENEWAL));

    get("/prospects/" + RENEWAL + "/origination-board/file-index", "mifos")
        .statusCode(200)
        .body(not(containsString(CURP)))
        .body(not(containsString(ID_HASH)))
        .body("applicationId", equalTo(RENEWAL))
        .body("entries.find { it.document == 'IDENTIFICATION' }.externalId", equalTo("did_1"))
        .body("entries.find { it.document == 'BUREAU_CONSULTATION' }.status", equalTo("MISSING"))
        .body("accessLog[0].user", equalTo("App Administrator"))
        .body("accessLog[0].role", equalTo("Super user"))
        .body("accessLog[0].resource", equalTo("FILE_INDEX"));

    assertEquals(before + 1, logged(RENEWAL));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE application_id = '"
                + RENEWAL
                + "' AND (client_id IS NOT NULL OR loan_id IS NOT NULL)"));
  }

  @Test
  void theFileIsNotReturnedWhenItsQueryCannotBeLogged() {
    final long before = logged(RENEWAL);
    executeSqlInDefaultTenant(
        "ALTER TABLE m_enrollment_file_access RENAME COLUMN file_scope TO offline;");
    try {
      get("/prospects/" + RENEWAL + "/origination-board/file-index", "mifos")
          .statusCode(greaterThanOrEqualTo(400))
          .body(not(containsString("did_1")))
          .body(not(containsString("entries")));
      get("/prospects/" + RENEWAL + "/origination-board", "mifos").statusCode(200);
    } finally {
      executeSqlInDefaultTenant(
          "ALTER TABLE m_enrollment_file_access RENAME COLUMN offline TO file_scope;");
    }
    assertEquals(before, logged(RENEWAL));
  }

  @Test
  void theFileNeedsItsPermissionAndACurrentVisibleApplication() {
    get("/prospects/" + RENEWAL + "/origination-board", LOANS_ONLY).statusCode(200);
    get("/prospects/" + RENEWAL + "/origination-board/file-index", LOANS_ONLY)
        .statusCode(403)
        .body(not(containsString("did_1")));
    get("/" + CLOSED_LOAN_ID + "/origination-board/file-index", LOANS_ONLY).statusCode(403);
    for (String suffix : List.of("", "/file-index")) {
      get("/prospects/" + HIDDEN + "/origination-board" + suffix, "mifos").statusCode(404);
      get("/prospects/" + STALE + "/origination-board" + suffix, "mifos").statusCode(503);
    }
    assertEquals(0, logged(HIDDEN));
    assertEquals(0, logged(STALE));
  }

  @Test
  void aClosedCreditIsRetainedTenYearsAndCannotBeDeleted() {
    get("/" + CLOSED_LOAN_ID + "/origination-board", "mifos")
        .statusCode(200)
        .body("application.type", equalTo("NEW"))
        .body("regulatory.updatedBureau.status", equalTo("NOT_APPLICABLE"))
        .body("regulatory.c0441.reason", equalTo("BEFORE_EFFECTIVE_DATE"))
        .body("regulatory.retention.status", equalTo("ACTIVE"))
        .body("regulatory.retention.terminatedOn", equalTo("2026-03-15"))
        .body("regulatory.retention.retainUntil", equalTo("2036-03-15"))
        .body("fileIndexSummary.status", equalTo("MISSING_ITEMS"));

    get("/" + CLOSED_LOAN_ID + "/origination-board/file-index", "mifos")
        .statusCode(200)
        .body("entries.find { it.document == 'NATIVE_LOAN' }.system", equalTo("MIFOS_X"))
        .body("entries.find { it.document == 'NATIVE_LOAN' }.externalId", equalTo("9183903"));
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE file_scope = 'CREDIT_APPLICATION'"
                + " AND loan_id = "
                + CLOSED_LOAN_ID
                + " AND client_id = "
                + LOAN_CLIENT_ID));

    SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
        .delete(API + "/v1/loans/" + CLOSED_LOAN_ID)
        .then()
        .statusCode(403)
        .body(containsString("error.msg.loan.cannot.delete.loan.in.its.present.state"));
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_loan WHERE id = " + CLOSED_LOAN_ID));
  }

  @Test
  void theFileIndexOffersNoWriteOperation() {
    for (Method method : List.of(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)) {
      SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
          .body("{}")
          .request(
              method,
              API + APPLICATIONS + "/prospects/" + RENEWAL + "/origination-board/file-index")
          .then()
          .statusCode(405);
    }
  }

  private static ValidatableResponse get(String path, String username) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password")
        .get(API + APPLICATIONS + path)
        .then();
  }

  private static long logged(String applicationId) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE application_id = '"
                + applicationId
                + "'"));
  }
}
