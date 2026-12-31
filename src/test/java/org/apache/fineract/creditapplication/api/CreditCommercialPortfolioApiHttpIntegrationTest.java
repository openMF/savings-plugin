/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.restassured.http.ContentType;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CreditCommercialPortfolioApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String PORTFOLIO_PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/credit-applications/commercial-portfolio";
  private static final long STAFF_ID = 9_167_000L;
  private static final long CLIENT_ID = 9_167_001L;
  private static final long PRODUCT_ID = 9_167_002L;
  private static final long LOAN_ID = 9_167_003L;
  private static final String UNAUTHORIZED_USERNAME = "web1670-no-loan";

  @BeforeAll
  static void seedApplicationAndRestrictedUser() {
    executeSqlInPostgres(
        """
        INSERT INTO m_staff (id, office_id, firstname, lastname, display_name, is_loan_officer,
          is_active)
        VALUES (%s, 1, 'Carla', 'Gomez', 'Carla Gomez', true, true);

        INSERT INTO m_product_loan (
          id, name, short_name, currency_code, currency_digits, principal_amount,
          interest_method_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, accounting_type
        ) VALUES (
          %s, 'WEB-1670 Commercial Loan', 'W670', 'USD', 2, 2500.00,
          0, 1, 2, 12, 1, 1
        );

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, firstname, lastname, display_name,
          submittedon_date, legal_form_enum, created_on_utc, created_by,
          last_modified_on_utc, last_modified_by
        ) VALUES (
          %s, '9167001', 300, 1, 'Portfolio', 'Applicant', 'Portfolio Applicant',
          DATE '2026-09-01', 1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        );

        INSERT INTO m_loan (
          id, account_no, client_id, product_id, loan_officer_id, loan_status_id, loan_type_enum,
          currency_code, currency_digits, principal_amount_proposed, principal_amount,
          approved_principal, net_disbursal_amount, interest_method_enum, term_frequency,
          term_period_frequency_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, submittedon_date, created_on_utc,
          created_by, last_modified_on_utc, last_modified_by
        ) VALUES (
          %s, '9167003', %s, %s, %s, 100, 1,
          'USD', 2, 2500.00, 2500.00,
          2500.00, 2500.00, 0, 12,
          2, 1, 2,
          12, 1, DATE '2026-09-01', CURRENT_TIMESTAMP,
          1, CURRENT_TIMESTAMP, 1
        );

        WITH new_role AS (
          INSERT INTO m_role (name, description, is_disabled)
          VALUES ('WEB-1670 no loan access', 'HTTP permission test role', false)
          RETURNING id
        ), new_user AS (
          INSERT INTO m_appuser (
            office_id, username, firstname, lastname, password, email,
            firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
            enabled, last_time_password_updated, password_never_expires
          )
          SELECT 1, %s, 'WEB', 'Restricted', password, 'web1670-restricted@example.test',
                 false, true, true, true,
                 true, CURRENT_DATE, true
          FROM m_appuser
          WHERE username = 'mifos'
          RETURNING id
        )
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT new_user.id, new_role.id FROM new_user CROSS JOIN new_role;
        """,
        STAFF_ID,
        PRODUCT_ID,
        CLIENT_ID,
        LOAN_ID,
        CLIENT_ID,
        PRODUCT_ID,
        STAFF_ID,
        UNAUTHORIZED_USERNAME);
  }

  @Test
  void portfolioRunsAgainstTheMigratedFineractSchema() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("productId", PRODUCT_ID)
        .queryParam("executiveId", STAFF_ID)
        .queryParam("limit", 10)
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("filters.productId", equalTo((int) PRODUCT_ID))
        .body("filters.executiveId", equalTo((int) STAFF_ID))
        .body("filters.orderBy", equalTo("daysSinceLastAction"))
        .body("agingUnit", equalTo("CALENDAR_DAYS"))
        .body("inactiveThresholdDays", equalTo(10))
        .body("period.from", notNullValue())
        .body("stages.size()", equalTo(8))
        .body("stages[0].code", equalTo("ONBOARDING"))
        .body("stages[7].code", equalTo("DISBURSEMENT"))
        .body("stages[7].sourceStatuses", hasItem("WON"))
        .body("stages[1].applications", equalTo(1))
        .body("metrics.totalApplications", equalTo(1))
        .body("metrics.inOrigination", equalTo(1))
        .body("metrics.inactiveOverThreshold", equalTo(1))
        .body("metrics.tenDayRule.measured", equalTo(1))
        .body("metrics.businessHourSlaCompliance", nullValue())
        .body("metrics.businessHourSlaAvailability", equalTo("UNDEFINED"))
        .body("metrics.scoreDistribution.notScored", equalTo(1))
        .body("crmSync.status", equalTo("UNAVAILABLE"))
        // Without a CRM adapter nothing is assumed: the regulatory values are unknown, not zero.
        .body("regulatory.fileIndex.total", equalTo(1))
        .body("regulatory.fileIndex.unknown", equalTo(1))
        .body("regulatory.fileIndex.complete", equalTo(0))
        .body("regulatory.updatedBureau.total", equalTo(0))
        .body("regulatory.updatedBureau.typeUnknown", equalTo(1))
        .body("regulatory.c0441.effectiveFrom", equalTo("2028-01-01"))
        .body("regulatory.c0441.legalEntities", equalTo(0))
        .body("stages[1].blocked", equalTo(0))
        .body("applications.totalFilteredRecords", equalTo(1))
        .body("applications.pageItems[0].fileIndexSummary.status", equalTo("UNKNOWN"))
        .body("applications.pageItems[0].regulatory.updatedBureau.status", equalTo("UNKNOWN"))
        .body("applications.pageItems[0].application.type", nullValue())
        // The start of 1 September 2026 in the timezone of the tenant, Asia/Kolkata.
        .body("applications.pageItems[0].application.submittedOn", equalTo("2026-08-31T18:30:00Z"))
        .body("applications.pageItems[0]", not(hasKey("idHash")))
        .body("applications.pageItems[0].references.loanId", equalTo((int) LOAN_ID))
        .body("applications.pageItems[0].references.loanAccountNo", equalTo("9167003"))
        .body("applications.pageItems[0].applicationId", nullValue())
        .body("applications.pageItems[0].customerName", equalTo("Portfolio Applicant"))
        .body("applications.pageItems[0].productName", equalTo("WEB-1670 Commercial Loan"))
        .body("applications.pageItems[0].officeName", notNullValue())
        .body("applications.pageItems[0].executive.staffId", equalTo((int) STAFF_ID))
        .body("applications.pageItems[0].executive.name", equalTo("Carla Gomez"))
        .body("applications.pageItems[0].currentStage", equalTo("COMPLIANCE"))
        .body("applications.pageItems[0].currentStageOrder", equalTo(2))
        .body("applications.pageItems[0].responsibleDepartment", equalTo("COMPLIANCE"))
        .body("applications.pageItems[0].progress.totalStages", equalTo(8))
        .body("applications.pageItems[0].aging.trafficLight", equalTo("RED"))
        .body("applications.pageItems[0].crmSync.status", equalTo("UNAVAILABLE"))
        .body("applications.pageItems[0].board.type", equalTo("CREDIT_APPLICATION"))
        .body(
            "applications.pageItems[0].board.path",
            equalTo("/v2/credit-applications/" + LOAN_ID + "/origination-board"));
  }

  @Test
  void loanHistoryAndProspectHistoryAreServed() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PORTFOLIO_PATH + "/applications/" + LOAN_ID + "/history")
        .then()
        .statusCode(200)
        .body("creditApplicationId", equalTo((int) LOAN_ID))
        .body("clientId", equalTo((int) CLIENT_ID))
        .body("events.type", hasItem("LOAN_SUBMITTED"))
        .body("truncated", equalTo(false))
        .body("crmSync.status", equalTo("UNAVAILABLE"));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PORTFOLIO_PATH + "/applications/987654321/history")
        .then()
        .statusCode(404);

    // No CRM adapter is deployed: a prospect history fails closed instead of guessing a loan.
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PORTFOLIO_PATH + "/prospects/SOL-26-04812/history")
        .then()
        .statusCode(503);
  }

  @Test
  void invalidFiltersAndUnauthorizedUsersAreRefused() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("stage", "RECOVERY")
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(400)
        .body("errors[0].parameterName", equalTo("stage"));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("limit", 0)
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(400)
        .body("errors[0].parameterName", equalTo("limit"));

    // An executive or branch outside the hierarchy (here: nonexistent) is refused.
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("executiveId", 987_654_321L)
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(403);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("officeId", 987_654_321L)
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(403);

    given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), UNAUTHORIZED_USERNAME, "password"))
        .when()
        .get(PORTFOLIO_PATH)
        .then()
        .statusCode(403);
    given(
            SavingsTestUtils.requestSpecWithAuth(
                getFineractPort(), UNAUTHORIZED_USERNAME, "password"))
        .when()
        .get(PORTFOLIO_PATH + "/applications/" + LOAN_ID + "/history")
        .then()
        .statusCode(403);
  }
}
