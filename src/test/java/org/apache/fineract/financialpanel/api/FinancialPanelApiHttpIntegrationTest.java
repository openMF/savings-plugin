/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.restassured.http.ContentType;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** WEB-1671 endpoints against the migrated Fineract schema and the plugin's changelogs. */
class FinancialPanelApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String PANEL_PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/financial-panel";
  private static final long STAFF_ID = 9_167_100L;
  private static final long CLIENT_ID = 9_167_101L;
  private static final long PRODUCT_ID = 9_167_102L;
  private static final long LOAN_ID = 9_167_103L;
  private static final String NO_AUDIT_USERNAME = "web1671-no-audit";
  private static final String NO_PANEL_USERNAME = "web1671-no-panel";

  @BeforeAll
  static void seedDisbursedLoanAndRestrictedUsers() {
    executeSqlInPostgres(
        """
        INSERT INTO m_staff (id, office_id, firstname, lastname, display_name, is_loan_officer,
          is_active)
        VALUES (%1$s, 1, 'Rosa', 'Cobranza', 'Rosa Cobranza', true, true);

        INSERT INTO m_product_loan (
          id, name, short_name, currency_code, currency_digits, principal_amount,
          interest_method_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, accounting_type
        ) VALUES (
          %3$s, 'WEB-1671 Collections Loan', 'W671', 'USD', 2, 1000.00,
          0, 1, 2, 12, 1, 1
        );

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, firstname, lastname, display_name,
          submittedon_date, legal_form_enum, created_on_utc, created_by,
          last_modified_on_utc, last_modified_by
        ) VALUES (
          %2$s, '9167101', 300, 1, 'Panel', 'Debtor', 'Panel Debtor',
          DATE '2026-06-01', 1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        );

        INSERT INTO m_loan (
          id, account_no, client_id, product_id, loan_officer_id, loan_status_id, loan_type_enum,
          currency_code, currency_digits, principal_amount_proposed, principal_amount,
          approved_principal, net_disbursal_amount, interest_method_enum, term_frequency,
          term_period_frequency_enum, repay_every, repayment_period_frequency_enum,
          number_of_repayments, amortization_method_enum, submittedon_date, approvedon_date,
          approvedon_userid, disbursedon_date, disbursedon_userid, created_on_utc,
          created_by, last_modified_on_utc, last_modified_by
        ) VALUES (
          %4$s, '9167103', %2$s, %3$s, %1$s, 300, 1,
          'USD', 2, 1000.00, 1000.00,
          1000.00, 1000.00, 0, 12,
          2, 1, 2,
          12, 1, DATE '2026-06-01', DATE '2026-06-02',
          1, DATE '2026-06-03', 1, TIMESTAMP WITH TIME ZONE '2026-06-01 15:00:00+00',
          1, CURRENT_TIMESTAMP, 1
        );

        INSERT INTO m_loan_arrears_aging (
          loan_id, principal_overdue_derived, interest_overdue_derived,
          fee_charges_overdue_derived, penalty_charges_overdue_derived, total_overdue_derived,
          overdue_since_date_derived
        ) VALUES (%4$s, 90.00, 10.00, 0, 0, 100.00, DATE '2026-07-03');

        INSERT INTO m_portfolio_command_source (
          action_name, entity_name, loan_id, api_get_url, command_as_json, maker_id,
          made_on_date_utc, status, idempotency_key
        ) VALUES (
          'REPAYMENT', 'LOAN', %4$s, '/loans/%4$s/transactions', '{}', 1,
          TIMESTAMP WITH TIME ZONE '2026-07-05 16:00:00+00', 1, 'web1671-repayment'
        );

        WITH new_role AS (
          INSERT INTO m_role (name, description, is_disabled)
          VALUES ('WEB-1671 panel without audit', 'HTTP permission test role', false)
          RETURNING id
        ), granted AS (
          INSERT INTO m_role_permission (role_id, permission_id)
          SELECT new_role.id, p.id FROM new_role CROSS JOIN m_permission p
          WHERE p.code IN ('READ_FINANCIAL_PANEL', 'READ_LOAN', 'READ_PROSPECT')
          RETURNING role_id
        ), new_user AS (
          INSERT INTO m_appuser (
            office_id, username, firstname, lastname, password, email,
            firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
            enabled, last_time_password_updated, password_never_expires
          )
          SELECT 1, '%5$s', 'WEB', 'NoAudit', password, 'web1671-no-audit@example.test',
                 false, true, true, true,
                 true, CURRENT_DATE, true
          FROM m_appuser
          WHERE username = 'mifos'
          RETURNING id
        )
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT new_user.id, new_role.id FROM new_user CROSS JOIN new_role;

        WITH new_role AS (
          INSERT INTO m_role (name, description, is_disabled)
          VALUES ('WEB-1671 loans without panel', 'HTTP permission test role', false)
          RETURNING id
        ), granted AS (
          INSERT INTO m_role_permission (role_id, permission_id)
          SELECT new_role.id, p.id FROM new_role CROSS JOIN m_permission p
          WHERE p.code IN ('READ_LOAN', 'READ_PROSPECT', 'READ_AUDIT')
          RETURNING role_id
        ), new_user AS (
          INSERT INTO m_appuser (
            office_id, username, firstname, lastname, password, email,
            firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
            enabled, last_time_password_updated, password_never_expires
          )
          SELECT 1, '%6$s', 'WEB', 'NoPanel', password, 'web1671-no-panel@example.test',
                 false, true, true, true,
                 true, CURRENT_DATE, true
          FROM m_appuser
          WHERE username = 'mifos'
          RETURNING id
        )
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT new_user.id, new_role.id FROM new_user CROSS JOIN new_role;
        """
            .formatted(
                STAFF_ID, CLIENT_ID, PRODUCT_ID, LOAN_ID, NO_AUDIT_USERNAME, NO_PANEL_USERNAME));
  }

  @Test
  void summaryAndTasksRunAgainstTheMigratedFineractSchema() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PANEL_PATH + "/summary")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("agingUnit", equalTo("CALENDAR_DAYS"))
        .body("inactiveThresholdDays", equalTo(10))
        .body("sections.section", equalTo(java.util.List.of("PROSPECTS", "CREDITS", "COLLECTIONS")))
        .body("sections.authorized", everyItem(equalTo(true)))
        .body("sections[2].pending", notNullValue())
        .body("prospectTenDayTarget.target", equalTo(0))
        .body("sources.status", hasItem("UNAVAILABLE"));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("section", "COLLECTIONS")
        .queryParam("q", "9167103")
        .when()
        .get(PANEL_PATH + "/tasks")
        .then()
        .statusCode(200)
        .body("filters.orderBy", equalTo("daysSinceLastAction"))
        .body("filters.sortOrder", equalTo("DESC"))
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems[0].taskKey", equalTo("LOAN-" + LOAN_ID))
        .body("pageItems[0].section", equalTo("COLLECTIONS"))
        .body("pageItems[0].stage.code", equalTo("IN_ARREARS"))
        .body("pageItems[0].collection.status", equalTo("IN_ARREARS"))
        .body("pageItems[0].collection.overdueAmount", equalTo(100.0f))
        .body("pageItems[0].pendingTask.code", equalTo("OVERDUE_REPAYMENT"))
        .body("pageItems[0].lastAction.occurredOn", notNullValue())
        .body("pageItems[0].lastAction.source", equalTo("m_portfolio_command_source"))
        .body("pageItems[0].aging.basis", equalTo("LAST_RECORDED_ACTION"))
        .body("pageItems[0].aging.trafficLight", not(equalTo("UNKNOWN")))
        .body("pageItems[0].responsible.name", equalTo("Rosa Cobranza"))
        .body("pageItems[0].score", nullValue());
  }

  @Test
  void historyAndReportListRecordedTransitions() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PANEL_PATH + "/tasks/LOAN-" + LOAN_ID + "/history")
        .then()
        .statusCode(200)
        .body("taskKey", equalTo("LOAN-" + LOAN_ID))
        .body("customerName", equalTo("Panel Debtor"))
        .body("transitions.type", hasItem("LOAN_SUBMITTED"))
        .body("transitions.type", hasItem("LOAN_DISBURSED"))
        .body("transitions.type", hasItem("COLLECTION_ACTION"))
        .body("complete", equalTo(false));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("fromDate", "2026-06-01")
        .queryParam("toDate", "2026-07-31")
        .when()
        .get(PANEL_PATH + "/time-and-motion-report")
        .then()
        .statusCode(200)
        .body("scope.from", equalTo("2026-06-01"))
        .body("timeZone", equalTo("UTC"))
        .body("transitions.taskKey", hasItem("LOAN-" + LOAN_ID))
        .body("transitions.responsible", everyItem(notNullValue()))
        .body("transitions.occurredOn", everyItem(notNullValue()));

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PANEL_PATH + "/tasks/LOAN-987654321/history")
        .then()
        .statusCode(404);

    // No CRM adapter is deployed: an Opportunity cannot be verified, so it fails closed.
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PANEL_PATH + "/tasks/CRM-SOL-26-04812/history")
        .then()
        .statusCode(503);
  }

  @Test
  void invalidRequestsAndMissingPermissionsAreRefused() {
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("section", "COLLECTIONS")
        .queryParam("stage", "PARAMETRIC_SCORE")
        .when()
        .get(PANEL_PATH + "/tasks")
        .then()
        .statusCode(400)
        .body("errors[0].parameterName", equalTo("stage"));
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("fromDate", "2026-01-01")
        .queryParam("toDate", "2026-12-31")
        .when()
        .get(PANEL_PATH + "/time-and-motion-report")
        .then()
        .statusCode(400);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .when()
        .get(PANEL_PATH + "/tasks/LOAN-abc/history")
        .then()
        .statusCode(400);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .queryParam("officeId", 987_654_321L)
        .when()
        .get(PANEL_PATH + "/summary")
        .then()
        .statusCode(403);

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), NO_AUDIT_USERNAME, "password"))
        .when()
        .get(PANEL_PATH + "/summary")
        .then()
        .statusCode(200)
        .body("sections[1].authorized", equalTo(true))
        .body("sections[2].section", equalTo("COLLECTIONS"))
        .body("sections[2].authorized", equalTo(false))
        .body("sections[2].pending", nullValue());
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), NO_AUDIT_USERNAME, "password"))
        .queryParam("section", "COLLECTIONS")
        .when()
        .get(PANEL_PATH + "/tasks")
        .then()
        .statusCode(403);

    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), NO_PANEL_USERNAME, "password"))
        .when()
        .get(PANEL_PATH + "/summary")
        .then()
        .statusCode(403);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), NO_PANEL_USERNAME, "password"))
        .when()
        .get(PANEL_PATH + "/time-and-motion-report")
        .then()
        .statusCode(403);
  }
}
