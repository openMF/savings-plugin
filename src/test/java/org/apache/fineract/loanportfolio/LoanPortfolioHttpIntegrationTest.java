/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonParser;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.math.BigDecimal;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LoanPortfolioHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final String PATH = SavingsTestUtils.CONTEXT_PATH + "/api/v2/loans/search";

  @BeforeAll
  static void seedPortfolio() {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_office (id, name, opening_date, parent_id, hierarchy)
        VALUES (8158710, 'WEB-1587 branch', DATE '2025-01-01', 1, '.8158710.'),
               (8158711, 'WEB-1587 other office', DATE '2025-01-01', 1, '.8158711.');

        INSERT INTO m_client (id, account_no, office_id, status_enum, display_name, legal_form_enum,
            created_on_utc, created_by, last_modified_on_utc, last_modified_by)
        VALUES (8158720, 'WEB1587-C20', 8158710, 300, 'Borrower 2', 1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1),
               (8158721, 'WEB1587-C21', 8158711, 300, 'Borrower 10', 1, CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1);

        INSERT INTO m_product_loan (id, name, short_name, currency_code, currency_digits, principal_amount,
            interest_method_enum, repay_every, repayment_period_frequency_enum, number_of_repayments,
            amortization_method_enum, accounting_type)
        VALUES (8158730, 'WEB-1587 ordinary loan', 'W87A', 'USD', 2, 1200, 0, 1, 2, 12, 1, 1),
               (8158731, 'WEB-1587 rare loan', 'W87B', 'USD', 2, 1200, 0, 1, 2, 12, 1, 1);

        INSERT INTO m_group (id, office_id, level_id, display_name, account_no)
        VALUES (8158722, 8158710, 2, 'Group 12', 'WEB1587-G22');

        INSERT INTO m_loan (id, account_no, client_id, group_id, product_id, loan_status_id, loan_type_enum,
            currency_code, currency_digits, principal_amount_proposed, principal_amount, approved_principal,
            net_disbursal_amount, interest_method_enum, repay_every, repayment_period_frequency_enum,
            number_of_repayments, amortization_method_enum, submittedon_date, created_on_utc, created_by,
            last_modified_on_utc, last_modified_by, principal_outstanding_derived, total_outstanding_derived)
        SELECT id, CONCAT('WB-', id), client_id, group_id, product_id, status_id,
               CASE WHEN id = 8158742 THEN 3 WHEN group_id IS NULL THEN 1 ELSE 2 END, 'USD', 2,
               principal, principal, principal, principal, 0, 1, 2, 12, 1, DATE '2026-09-01',
               CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1, 91.234567, 95.123456
        FROM (VALUES
          (8158740, 8158720, NULL, 8158730, 100, 1200.00),
          (8158741, 8158720, NULL, 8158731, 300, 10.99),
          (8158742, 8158720, 8158722, 8158731, 600, 500.00),
          (8158743, 8158721, NULL, 8158731, 300, 1500.00),
          (8158744, NULL, 8158722, 8158731, 300, 1200.00)
        ) AS fixture(id, client_id, group_id, product_id, status_id, principal);

        CREATE TABLE web1587_http_flags (id bigint PRIMARY KEY, loan_id bigint NOT NULL,
            note varchar(80), score integer, review_date date, verified boolean);
        INSERT INTO x_registered_table (registered_table_name, application_table_name)
        VALUES ('web1587_http_flags', 'm_loan');
        INSERT INTO web1587_http_flags VALUES
            (1, 8158741, 'Alpha', 12, DATE '2026-09-01', true),
            (2, 8158741, 'Later', 100, DATE '2026-09-02', false),
            (3, 8158744, 'Top', 15, DATE '2026-09-01', false);

        INSERT INTO m_role (id, name, description, is_disabled)
        VALUES (8158750, 'WEB-1587 loan reader', 'Read loans', false),
               (8158751, 'WEB-1587 no loan access', 'No loan access', false);
        INSERT INTO m_role_permission (role_id, permission_id)
        SELECT 8158750, id FROM m_permission WHERE code = 'READ_LOAN';
        WITH users AS (
            INSERT INTO m_appuser (office_id, username, firstname, lastname, password, email,
                firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
                enabled, last_time_password_updated, password_never_expires)
            SELECT 8158710, fixture.username, 'WEB', 'Tester', app.password,
                   CONCAT(fixture.username, '@example.test'), false, true, true, true, true, CURRENT_DATE, true
            FROM m_appuser app
            CROSS JOIN (VALUES ('web1587-reader'), ('web1587-restricted')) AS fixture(username)
            WHERE app.username = 'mifos'
            RETURNING id, username
        )
        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT id, CASE WHEN username = 'web1587-reader' THEN 8158750 ELSE 8158751 END FROM users;
        """);
  }

  @Test
  void filtersBeforeGlobalSortAndPaginationAndReturnsExactTotals() {
    String query =
        """
        {"productId":8158731, "officeId":8158710, "limit":1, "offset":%d,
         "sort":{"field":{"column":"principal"},"direction":"desc"}}
        """;
    post("mifos", query.formatted(0))
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems.id", contains(8158744))
        .body("pageItems[0].group.id", equalTo(8158722))
        .body("pageItems[0].loanType.value", equalTo("Group"));
    String response =
        post("mifos", query.formatted(1))
            .statusCode(200)
            .body("totalFilteredRecords", equalTo(2))
            .body("pageItems.id", contains(8158741))
            .body("pageItems[0].loanType.value", equalTo("Individual"))
            .extract()
            .asString();
    var summary =
        JsonParser.parseString(response)
            .getAsJsonObject()
            .getAsJsonArray("pageItems")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("summary");
    assertEquals(
        0,
        summary.get("totalOutstanding").getAsBigDecimal().compareTo(new BigDecimal("95.123456")));
    post("mifos", query.formatted(2))
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems", hasSize(0));
  }

  @Test
  void returnsNativeLoanTypeForAClientLoanAssociatedWithAGroup() {
    post(
            "mifos",
            """
        {"includeClosed":true,"search":"WB-8158742"}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems[0].clientId", equalTo(8158720))
        .body("pageItems[0].group.id", equalTo(8158722))
        .body("pageItems[0].loanType.id", equalTo(3))
        .body("pageItems[0].loanType.value", equalTo("JLG"));
  }

  @Test
  void combinesNativeStatusDatesAmountsAndLiteralSearch() {
    post(
            "mifos",
            """
        {"productId":8158731, "includeClosed":true, "search":"rare loan Closed",
         "statuses":[600], "filters":[
          {"field":{"column":"principal"},"min":500,"max":500},
          {"field":{"column":"std:submittedDate"},"from":"2026-09-01","to":"2026-09-01"}]}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems.id", contains(8158742));
    post(
            "mifos",
            """
        {"productId":8158731, "search":"WB-%_!"}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(0))
        .body("pageItems", hasSize(0));
  }

  @Test
  void onlyTheDisplayedDatatableRowParticipatesInSortAndFilters() {
    post(
            "mifos",
            """
        {"officeId":8158710,"productId":8158731,
         "filters":[
          {"field":{"table":"web1587_http_flags","column":"score"},"min":12,"max":15},
          {"field":{"table":"web1587_http_flags","column":"review_date"},"to":"2026-09-01"}],
         "sort":{"field":{"table":"web1587_http_flags","column":"note"},"direction":"desc"},
         "columns":[{"table":"web1587_http_flags","column":"note"}]}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems.id", contains(8158744, 8158741))
        .body("pageItems[1].datatables.web1587_http_flags.note", equalTo("Alpha"));
    post(
            "mifos",
            """
        {"filters":[{"field":{"table":"web1587_http_flags","column":"note"},"text":"Later"}]}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(0));
  }

  @Test
  void enforcesOfficeScopeAndLoanAndDatatablePermissions() {
    post(
            "web1587-reader",
            """
        {"productId":8158731,"includeClosed":true}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(3))
        .body("pageItems.id", contains(8158741, 8158742, 8158744));
    post(
            "web1587-reader",
            """
        {"officeId":8158711,"productId":8158731}
        """)
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(0));
    post(
            "web1587-reader",
            """
        {"columns":[{"table":"web1587_http_flags","column":"note"}]}
        """)
        .statusCode(403);
    post("web1587-restricted", "{}").statusCode(403);
  }

  @Test
  void validatesPagingSortAndFilterInputs() {
    post("mifos", "{\"limit\":501}").statusCode(400);
    post("mifos", "{\"offset\":-1}").statusCode(400);
    post("mifos", "{\"unknownParameter\":true}").statusCode(400);
    post("mifos", "{\"includeClosed\":\"typo\"}").statusCode(400);
    post(
            "mifos",
            """
        {"sort":{"field":{"column":"unknown"},"direction":"desc"}}
        """)
        .statusCode(400);
    post(
            "mifos",
            """
        {"filters":[{"field":{"column":"principal"},"text":"100"}]}
        """)
        .statusCode(400);
    post(
            "mifos",
            """
        {"columns":[{"table":"web1587_http_flags","column":"missing column"}]}
        """)
        .statusCode(400);
  }

  private ValidatableResponse post(String user, String json) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), user, "password"))
        .contentType(ContentType.JSON)
        .body(json)
        .post(PATH)
        .then();
  }
}
