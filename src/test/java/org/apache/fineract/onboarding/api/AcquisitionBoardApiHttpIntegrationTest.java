/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.api;

import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.ACTION_REQUIRED_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.AMBIGUOUS_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.HIDDEN_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.ID_HASH;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.OTHER_ACCOUNT_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.OUTAGE_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.REASON;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.STALE_CLIENT_ID;
import static org.apache.fineract.onboarding.synthetic.SyntheticAcquisitionProjectionReader.WON_CLIENT_ID;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.http.Method;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import java.util.List;
import java.util.Map;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AcquisitionBoardApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String SCOPED_USERNAME = "web1838-scoped";
  private static final String WITHOUT_ACCOUNTS_USERNAME = "web1838-without-accounts";
  private static final String BIRTH_DATE = "1987-07-13";

  private static long savingsProductId;
  private static long paymentTypeId;

  @BeforeAll
  static void seedClientsAndUsers() {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_office (id, parent_id, hierarchy, name, opening_date)
        VALUES (9183800, 1, '.1.9183800.', 'WEB-1838 South', DATE '2026-08-01');

        INSERT INTO m_client (
          id, account_no, status_enum, office_id, firstname, lastname, display_name, date_of_birth,
          submittedon_date, activation_date, activatedon_userid, legal_form_enum,
          created_on_utc, created_by, last_modified_on_utc, last_modified_by
        )
        SELECT id, CAST(id AS VARCHAR), 300, CASE WHEN id = 9183807 THEN 1 ELSE 9183800 END,
          'Synthetic', 'Acquisition', 'Synthetic Acquisition', DATE '1987-07-13',
          DATE '2026-08-01', DATE '2026-08-01', 1, 1,
          CURRENT_TIMESTAMP, 1, CURRENT_TIMESTAMP, 1
        FROM generate_series(9183801, 9183807) AS id;

        INSERT INTO m_role (name, description, is_disabled) VALUES
          ('WEB-1838 scoped', 'Acquisition board reader', false),
          ('WEB-1838 without accounts', 'Enrollment reader without savings accounts', false);

        INSERT INTO m_appuser (
          office_id, username, firstname, lastname, password, email,
          firsttime_login_remaining, nonexpired, nonlocked, nonexpired_credentials,
          enabled, last_time_password_updated, password_never_expires
        )
        SELECT 9183800, added.name, 'WEB', added.surname, mifos.password,
               added.name || '@example.test',
               false, true, true, true, true, CURRENT_DATE, true
        FROM m_appuser mifos, (VALUES (%s, 'Scoped'), (%s, 'NoAccounts')) AS added(name, surname)
        WHERE mifos.username = 'mifos';

        INSERT INTO m_role_permission (role_id, permission_id)
        SELECT r.id, p.id FROM m_role r, m_permission p
        WHERE (r.name = 'WEB-1838 scoped'
            AND p.code IN ('READ_CLIENT', 'READ_SAVINGSACCOUNT', 'READ_ENROLLMENT_STATUS'))
          OR (r.name = 'WEB-1838 without accounts'
            AND p.code IN ('READ_CLIENT', 'READ_ENROLLMENT_STATUS'));

        INSERT INTO m_appuser_role (appuser_id, role_id)
        SELECT u.id, r.id FROM m_appuser u, m_role r
        WHERE (u.username = 'web1838-scoped' AND r.name = 'WEB-1838 scoped')
          OR (u.username = 'web1838-without-accounts' AND r.name = 'WEB-1838 without accounts');
        """,
        SCOPED_USERNAME, WITHOUT_ACCOUNTS_USERNAME);
    // Cash according to its payment type, but not posted at a teller of Mifos X.
    paymentTypeId =
        post(
                "/v1/paymenttypes",
                "{\"name\":\"WEB-1838 cash\",\"isCashPayment\":true,\"position\":1}")
            .getLong("resourceId");
    savingsProductId =
        post(
                "/v1/savingsproducts",
                """
                {"name":"WEB-1838 Wallet","shortName":"W838","description":"Synthetic Wallet",
                 "currencyCode":"USD","digitsAfterDecimal":2,"nominalAnnualInterestRate":0,
                 "interestCompoundingPeriodType":1,"interestPostingPeriodType":4,
                 "interestCalculationType":1,"interestCalculationDaysInYearType":365,
                 "accountingRule":1,"locale":"en"}
                """)
            .getLong("resourceId");
  }

  @Test
  void realTransactionsAndTheirReversalsMoveTheLastTwoStages() {
    final long account = application(WON_CLIENT_ID);
    dashboard(WON_CLIENT_ID, account)
        .body("crmState", equalTo("WON"))
        .body("status", equalTo("IN_PROGRESS"))
        .body("currentStage", equalTo("ACTIVATION"))
        .body("stages.status", contains(statuses("CURRENT", "PENDING", "PENDING")))
        .body("account.status", equalTo("SUBMITTED_AND_PENDING_APPROVAL"))
        .body("account", hasEntry("activatedOn", null))
        .body("originatingCreditApplicationId", equalTo("SOL-26-03980"));

    activate(account);
    dashboard(WON_CLIENT_ID, account)
        .body("currentStage", equalTo("DEPOSIT"))
        .body("stages.status", contains(statuses("COMPLETED", "CURRENT", "PENDING")))
        .body("stages[3].completedAt", equalTo("2026-09-08"))
        .body("account.activatedOn", equalTo("2026-09-08"))
        .body("account.depositType", equalTo("SAVINGS"))
        .body("account.branch", equalTo("WEB-1838 South"))
        .body("operations.depositCount", equalTo(0))
        .body("operations", hasEntry("firstDeposit", null));

    final long deposit = transaction(account, "deposit", "2026-09-10", "20000.50");
    dashboard(WON_CLIENT_ID, account)
        .body("stages.status", contains(statuses("COMPLETED", "COMPLETED", "CURRENT")))
        // Recorded today with an earlier date, so the time of the deposit is not known.
        .body("stages[4].completedAt", equalTo("2026-09-10"))
        .body("operations.firstDeposit.transactionId", equalTo((int) deposit))
        .body("operations.firstDeposit.occurredAt", equalTo("2026-09-10"))
        .body("operations.firstDeposit.amount", equalTo("20000.500000"))
        .body("operations.firstDeposit.runningBalance", equalTo("20000.500000"))
        .body("operations.firstDeposit.paymentType", equalTo("WEB-1838 cash"))
        .body("operations.firstDeposit", hasEntry("channel", null))
        .body("operations.firstDeposit", hasEntry("teller", null))
        .body("operations.daysFromOnboardingToFirstDeposit", equalTo(9))
        .body("account.balance", equalTo("20000.500000"));

    final long withdrawal = transaction(account, "withdrawal", "2026-09-12", "2000");
    dashboard(WON_CLIENT_ID, account)
        .body("status", equalTo("COMPLETED"))
        .body("", hasEntry("currentStage", null))
        .body("stages.status", everyItem(equalTo("COMPLETED")))
        .body("operations.totalWithdrawals", equalTo("2000.000000"))
        .body(
            "timeline.type",
            contains("WITHDRAWAL", "FIRST_DEPOSIT", "ACCOUNT_ACTIVATED", "WON", "HUMAN_REVIEW"))
        .body("timeline.find { it.type == 'HUMAN_REVIEW' }.actor", equalTo("R. Salas"));

    undo(account, withdrawal);
    dashboard(WON_CLIENT_ID, account)
        .body("status", equalTo("IN_PROGRESS"))
        .body("stages.status", contains(statuses("COMPLETED", "COMPLETED", "CURRENT")))
        .body("operations", hasEntry("firstWithdrawal", null))
        .body("operations.withdrawalCount", equalTo(0))
        .body("timeline.type", not(hasItem("WITHDRAWAL")));

    undo(account, deposit);
    dashboard(WON_CLIENT_ID, account)
        .body("currentStage", equalTo("DEPOSIT"))
        .body("stages.status", contains(statuses("COMPLETED", "CURRENT", "PENDING")))
        .body("operations", hasEntry("firstDeposit", null));

    // The v1.2 fields of the same response follow the account as before.
    board(WON_CLIENT_ID, account, SCOPED_USERNAME)
        .statusCode(200)
        .body("stages.find { it.code == 'ACTIVATION' }.status", equalTo("COMPLETED"))
        .body("stages.find { it.code == 'DEPOSIT' }.status", equalTo("PENDING"));
  }

  @Test
  void pendingFixedDepositExplainsTheRequiredActionWithoutPersonalData() {
    final long account = fixedDeposit(ACTION_REQUIRED_CLIENT_ID);
    dashboard(ACTION_REQUIRED_CLIENT_ID, account)
        .body("sourceStatus", equalTo("AVAILABLE"))
        .body("applicationId", equalTo("SOL-" + account))
        .body("maskedIdHash", equalTo("7c1e…a93f"))
        .body("account.depositType", equalTo("FIXED_DEPOSIT"))
        .body("account.legalForm", equalTo("PERSON"))
        .body("currentStage", equalTo("COMPLIANCE"))
        .body("stages[1].status", equalTo("ACTION_REQUIRED"))
        .body("stages[1].actionRequiredReason", equalTo(REASON))
        .body("stages[1].aging.days", equalTo(12))
        .body("stages[1].aging.trafficLight", equalTo("RED"))
        .body("stages[2].status", equalTo("PENDING"))
        .body(
            "requirements.find { it.document == 'PROOF_OF_ADDRESS' }.status",
            equalTo("ACTION_REQUIRED"))
        .body("requirements.find { it.document == 'BANK_STATEMENTS' }.required", equalTo(false))
        .body("requirements.find { it.document == 'BANK_STATEMENTS' }.status", equalTo("OPTIONAL"))
        .body("fileIndexSummary.status", equalTo("MISSING_ITEMS"))
        .body("retention", hasEntry("periodYears", null));
  }

  @Test
  void onlyTheExplicitFileIndexRequestIsLoggedAndTheLogBelongsToOneAccount() {
    final long account = application(ACTION_REQUIRED_CLIENT_ID);
    final long otherAccount = application(ACTION_REQUIRED_CLIENT_ID);
    for (int refresh = 0; refresh < 3; refresh++) {
      dashboard(ACTION_REQUIRED_CLIENT_ID, account);
    }
    assertEquals(0, loggedAccesses(account));

    fileIndex(ACTION_REQUIRED_CLIENT_ID, account, SCOPED_USERNAME)
        .statusCode(200)
        .body("applicationId", equalTo("SOL-" + account))
        .body("status", equalTo("MISSING_ITEMS"))
        .body("indexedCount", equalTo(2))
        .body("requiredCount", equalTo(3))
        .body("missingCount", equalTo(1))
        .body(
            "entries.document",
            contains(
                "IDENTIFICATION",
                "TAX_CERTIFICATE",
                "PROOF_OF_ADDRESS",
                "BANK_STATEMENTS",
                "INTERNAL_CONTROL_APPROVAL",
                "SIGNED_CONTRACT",
                "ACCOUNT_RECORD"))
        .body(
            "entries.status",
            contains(
                "INDEXED",
                "INDEXED",
                "MISSING",
                "OPTIONAL",
                "NOT_YET_REQUIRED",
                "NOT_YET_REQUIRED",
                "NOT_YET_REQUIRED"))
        .body("entries[0].system", equalTo("DIDIT"))
        .body("entries[0].externalId", equalTo("did_1"))
        .body("entries[0].custodian", equalTo("Compliance"))
        .body("accessLog.size()", equalTo(1))
        .body("accessLog[0].user", equalTo("WEB Scoped"))
        .body("accessLog[0].role", equalTo("WEB-1838 scoped"))
        .body("accessLog[0].resource", equalTo("FILE_INDEX"))
        .body(not(containsString(ID_HASH)))
        .body(not(containsString(BIRTH_DATE)));
    assertEquals(1, loggedAccesses(account));

    fileIndex(ACTION_REQUIRED_CLIENT_ID, otherAccount, "mifos")
        .statusCode(200)
        .body("accessLog.size()", equalTo(1))
        .body("accessLog.user", not(hasItem("WEB Scoped")));
    assertEquals(1, loggedAccesses(account));
    fileIndex(ACTION_REQUIRED_CLIENT_ID, account, SCOPED_USERNAME)
        .statusCode(200)
        .body("accessLog.size()", equalTo(2));
  }

  @Test
  void wonFileOfAnIndividualIsComplete() {
    final long account = application(WON_CLIENT_ID);

    fileIndex(WON_CLIENT_ID, account, SCOPED_USERNAME)
        .statusCode(200)
        .body("status", equalTo("COMPLETE"))
        .body("requiredCount", equalTo(6))
        .body("entries.find { it.document == 'BANK_STATEMENTS' }.status", equalTo("OPTIONAL"));
  }

  @Test
  void withoutACurrentLinkedOpportunityOnlyTheAccountIsShownAndNothingIsLogged() {
    for (var expected :
        Map.of(
                STALE_CLIENT_ID, "STALE",
                AMBIGUOUS_CLIENT_ID, "AMBIGUOUS",
                OTHER_ACCOUNT_CLIENT_ID, "NOT_LINKED",
                OUTAGE_CLIENT_ID, "UNAVAILABLE")
            .entrySet()) {
      final long client = expected.getKey();
      final long account = application(client);
      activate(account);
      transaction(account, "deposit", "2026-09-10", "100");

      dashboard(client, account)
          .body("sourceStatus", equalTo(expected.getValue()))
          .body("status", equalTo("UNKNOWN"))
          .body("", hasEntry("applicationId", null))
          .body("", hasEntry("maskedIdHash", null))
          .body("", hasEntry("fileIndexSummary", null))
          .body("stages[1].status", equalTo("UNAVAILABLE"))
          .body("stages[4].status", equalTo("COMPLETED"))
          .body("account.balance", equalTo("100.000000"))
          .body("operations.totalDeposits", equalTo("100.000000"));
      fileIndex(client, account, SCOPED_USERNAME)
          .statusCode(200)
          .body("status", equalTo("UNKNOWN"))
          .body("", hasEntry("entries", null))
          .body("", hasEntry("accessLog", null));
      assertEquals(0, loggedAccesses(account));
    }
  }

  @Test
  void fileIndexIsNotReturnedWhenItsAccessCannotBeLogged() {
    final long account = application(WON_CLIENT_ID);
    executeSqlInDefaultTenant(
        "ALTER TABLE m_enrollment_file_access RENAME COLUMN savings_account_id TO offline;");
    try {
      fileIndex(WON_CLIENT_ID, account, SCOPED_USERNAME)
          .statusCode(greaterThanOrEqualTo(400))
          .body(not(containsString("did_1")))
          .body(not(containsString("entries")));
      dashboard(WON_CLIENT_ID, account).body("crmState", equalTo("WON"));
    } finally {
      executeSqlInDefaultTenant(
          "ALTER TABLE m_enrollment_file_access RENAME COLUMN offline TO savings_account_id;");
    }
  }

  @Test
  void permissionsOfficeAndAccountOwnershipApplyToTheBoardAndTheFileIndex() {
    final long account = application(ACTION_REQUIRED_CLIENT_ID);
    final long foreignAccount = application(WON_CLIENT_ID);
    final long hiddenAccount = application(HIDDEN_CLIENT_ID);

    for (String suffix : List.of("", "/file-index")) {
      read(ACTION_REQUIRED_CLIENT_ID, account, suffix, WITHOUT_ACCOUNTS_USERNAME)
          .statusCode(403)
          .body(not(containsString("SOL-")));
      read(ACTION_REQUIRED_CLIENT_ID, foreignAccount, suffix, SCOPED_USERNAME)
          .statusCode(403)
          .body(not(containsString("SOL-")));
      read(HIDDEN_CLIENT_ID, hiddenAccount, suffix, SCOPED_USERNAME)
          .statusCode(404)
          .body(not(containsString("SOL-")));
      read(ACTION_REQUIRED_CLIENT_ID, 99_999_999L, suffix, SCOPED_USERNAME).statusCode(404);
    }
    for (long unread : new long[] {account, foreignAccount, hiddenAccount}) {
      assertEquals(0, loggedAccesses(unread));
    }
  }

  @Test
  void boardAndFileIndexOfferNoWriteOperation() {
    final long account = application(ACTION_REQUIRED_CLIENT_ID);
    for (String suffix : List.of("", "/file-index")) {
      for (Method method : List.of(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)) {
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body("{\"crmState\":\"WON\"}")
            .request(method, path(ACTION_REQUIRED_CLIENT_ID, account, suffix))
            .then()
            .statusCode(405);
      }
    }
    dashboard(ACTION_REQUIRED_CLIENT_ID, account).body("crmState", equalTo("ACTION_REQUIRED"));
  }

  /** The three CRM stages are completed; the others are given. */
  private static String[] statuses(String activation, String deposit, String withdrawal) {
    return new String[] {"COMPLETED", "COMPLETED", "COMPLETED", activation, deposit, withdrawal};
  }

  private static ValidatableResponse dashboard(long clientId, long accountId) {
    return board(clientId, accountId, SCOPED_USERNAME)
        .statusCode(200)
        .body(not(containsString(ID_HASH)))
        .body(not(containsString(BIRTH_DATE)))
        .rootPath("dashboard");
  }

  private static ValidatableResponse board(long clientId, long accountId, String username) {
    return read(clientId, accountId, "", username);
  }

  private static ValidatableResponse fileIndex(long clientId, long accountId, String username) {
    return read(clientId, accountId, "/file-index", username);
  }

  private static ValidatableResponse read(
      long clientId, long accountId, String suffix, String username) {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password")
        .get(path(clientId, accountId, suffix))
        .then();
  }

  private static String path(long clientId, long accountId, String suffix) {
    return API
        + "/v2/onboarding/cases/%d/accounts/%d/acquisition-board%s"
            .formatted(clientId, accountId, suffix);
  }

  private static long application(long clientId) {
    return post(
            "/v1/savingsaccounts",
            """
            {"clientId":%d,"productId":%d,"submittedOnDate":"2026-09-01",
             "dateFormat":"yyyy-MM-dd","locale":"en"}
            """
                .formatted(clientId, savingsProductId))
        .getLong("resourceId");
  }

  private static long fixedDeposit(long clientId) {
    final long productId =
        post(
                "/v1/fixeddepositproducts",
                """
                {"name":"WEB-1838 UltraTasas","shortName":"U838","description":"Synthetic UltraTasas",
                 "currencyCode":"USD","digitsAfterDecimal":2,"nominalAnnualInterestRate":8,
                 "interestCompoundingPeriodType":4,"interestPostingPeriodType":4,
                 "interestCalculationType":1,"interestCalculationDaysInYearType":365,
                 "accountingRule":1,"minDepositTerm":1,"maxDepositTerm":1825,
                 "minDepositTermTypeId":0,"maxDepositTermTypeId":0,"depositAmount":1000,
                 "minDepositAmount":100,"maxDepositAmount":100000,
                 "preClosurePenalApplicable":false,"locale":"en",
                 "charts":[{"name":"Synthetic","fromDate":"2020-01-01","dateFormat":"yyyy-MM-dd",
                   "locale":"en","isPrimaryGroupingByAmount":false,"chartSlabs":[
                     {"periodType":0,"fromPeriod":1,"annualInterestRate":8,"locale":"en"}]}]}
                """)
            .getLong("resourceId");
    return post(
            "/v1/fixeddepositaccounts",
            """
            {"clientId":%d,"productId":%d,"submittedOnDate":"2026-09-01","depositAmount":1000,
             "depositPeriod":90,"depositPeriodFrequencyId":0,"transferInterestToSavings":false,
             "maturityInstructionId":100,"dateFormat":"yyyy-MM-dd","locale":"en"}
            """
                .formatted(clientId, productId))
        .getLong("resourceId");
  }

  private static void activate(long accountId) {
    for (String command : List.of("approve", "activate")) {
      post(
          "/v1/savingsaccounts/" + accountId + "?command=" + command,
          """
          {"%sdOnDate":"2026-09-08","dateFormat":"yyyy-MM-dd","locale":"en"}
          """
              .formatted(command));
    }
  }

  private static long transaction(long accountId, String command, String date, String amount) {
    return post(
            "/v1/savingsaccounts/" + accountId + "/transactions?command=" + command,
            """
            {"transactionDate":"%s","transactionAmount":%s,"paymentTypeId":%d,
             "dateFormat":"yyyy-MM-dd","locale":"en"}
            """
                .formatted(date, amount, paymentTypeId))
        .getLong("resourceId");
  }

  private static void undo(long accountId, long transactionId) {
    post(
        "/v1/savingsaccounts/%d/transactions/%d?command=undo".formatted(accountId, transactionId),
        "{}");
  }

  private static JsonPath post(String path, String body) {
    final var response =
        SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password")
            .body(body)
            .post(API + path);
    assertEquals(200, response.statusCode(), response.asString());
    return response.jsonPath();
  }

  private static long loggedAccesses(long accountId) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_enrollment_file_access WHERE savings_account_id = "
                + accountId));
  }
}
