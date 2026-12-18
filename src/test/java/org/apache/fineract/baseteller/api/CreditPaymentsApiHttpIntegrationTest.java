/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.restassured.response.Response;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CreditPaymentsApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/credit-payments";
  private static final String RETURNED_PATH =
      SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/returned-checks";
  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api/v1";
  private static final String USERNAME = "web1253-teller";
  private static final String NO_CLEAR_USERNAME = "web1253-no-clear";
  private static Long clientId;
  private static Long loanId;
  private static Long loanProductId;
  private static Long cashPaymentTypeId;
  private static Long checkPaymentTypeId;
  private static Long bankId;
  private static String currency;
  private static String cashDenomination;
  private static String businessDate;

  @BeforeAll
  static void setUpCreditAndTeller() {
    currency = querySingleValueInDefaultTenant("SELECT code FROM m_organisation_currency ORDER BY code LIMIT 1");
    cashPaymentTypeId = resource(postAdmin("/paymenttypes",
        "{\"name\":\"WEB-1253 Cash\",\"description\":\"Cash credit payment\",\"isCashPayment\":true,\"position\":1}"));
    checkPaymentTypeId = resource(postAdmin("/paymenttypes",
        "{\"name\":\"WEB-1253 Check\",\"description\":\"Check credit payment\",\"isCashPayment\":false,\"position\":2}"));
    // Seed dates from Fineract's tenant clock so cashier windows match the API's business date.
    businessDate =
        given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
            .when()
            .get(
                SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller/cash-allocations/context?officeId=1")
            .then()
            .statusCode(200)
            .extract()
            .path("businessDate");

    executeSqlInDefaultTenant(
        """
        INSERT INTO m_service_payment_denomination
          (identifier,currency_code,value,denomination_type,active)
        VALUES ('web1253-10',%s,10,'BANKNOTE',true)
        ON CONFLICT (currency_code,value) DO UPDATE SET active=true;

        INSERT INTO m_base_teller_bank (code,name,active)
        VALUES ('WEB1253-BANK','WEB-1253 Test Bank',true)
        ON CONFLICT (code) DO UPDATE SET active=true;

        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1253 teller','WEB-1253 integration role',false)
        ON CONFLICT (name) DO NOTHING;

        INSERT INTO m_role (name,description,is_disabled)
        VALUES ('WEB-1253 teller no clear','WEB-1253 restricted integration role',false)
        ON CONFLICT (name) DO NOTHING;

        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE r.name='WEB-1253 teller' AND p.code IN
          ('READ_BASE_TELLER_CREDIT_PAYMENT','CREATE_BASE_TELLER_CREDIT_PAYMENT',
           'REPRINT_BASE_TELLER_CREDIT_PAYMENT','RETURN_BASE_TELLER_CREDIT_PAYMENT_CHECK',
           'AUTHORIZE_BASE_TELLER_CHECK_CLEARING','REPAYMENT_LOAN',
           'READ_BASE_TELLER_RETURNED_CHECK_PAYMENT','CREATE_BASE_TELLER_RETURNED_CHECK_PAYMENT')
        ON CONFLICT DO NOTHING;

        INSERT INTO m_role_permission (role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p
        WHERE r.name='WEB-1253 teller no clear' AND p.code IN
          ('READ_BASE_TELLER_CREDIT_PAYMENT','CREATE_BASE_TELLER_CREDIT_PAYMENT',
           'REPRINT_BASE_TELLER_CREDIT_PAYMENT','RETURN_BASE_TELLER_CREDIT_PAYMENT_CHECK',
           'REPAYMENT_LOAN')
        ON CONFLICT DO NOTHING;

        INSERT INTO m_staff (is_loan_officer,office_id,firstname,lastname,display_name,is_active)
        VALUES (false,1,'WEB1253','Teller','WEB-1253 Teller',true);

        INSERT INTO m_tellers (office_id,name,description,state)
        VALUES (1,'WEB-1253 Window','Credit payment window',300);

        INSERT INTO m_cashiers (staff_id,teller_id,description,full_day)
        SELECT s.id,t.id,'WEB-1253 cashier',true FROM m_staff s,m_tellers t
        WHERE s.display_name='WEB-1253 Teller' AND t.name='WEB-1253 Window';

        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires)
        SELECT 1,s.id,%s,'WEB1253','Teller',u.password,'web1253@example.test',false,
               true,true,true,true,CURRENT_DATE,true
        FROM m_appuser u,m_staff s
        WHERE u.username='mifos' AND s.display_name='WEB-1253 Teller'
        ON CONFLICT (username) DO UPDATE SET staff_id=EXCLUDED.staff_id,office_id=EXCLUDED.office_id;

        INSERT INTO m_appuser (
          office_id,staff_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,
          password_never_expires)
        SELECT 1,s.id,%s,'WEB1253','Restricted',u.password,'web1253-restricted@example.test',false,
               true,true,true,true,CURRENT_DATE,true
        FROM m_appuser u,m_staff s
        WHERE u.username='mifos' AND s.display_name='WEB-1253 Teller'
        ON CONFLICT (username) DO UPDATE SET staff_id=EXCLUDED.staff_id,office_id=EXCLUDED.office_id;

        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username=%s AND r.name='WEB-1253 teller'
        ON CONFLICT DO NOTHING;

        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE u.username=%s AND r.name='WEB-1253 teller no clear'
        ON CONFLICT DO NOTHING;
        """,
        currency,
        USERNAME,
        NO_CLEAR_USERNAME,
        USERNAME,
        NO_CLEAR_USERNAME);
    cashDenomination = querySingleValueInDefaultTenant(
        "SELECT identifier FROM m_service_payment_denomination WHERE currency_code="
            + sqlLiteral(currency) + " AND value=10");
    bankId = Long.valueOf(querySingleValueInDefaultTenant("SELECT id FROM m_base_teller_bank WHERE code='WEB1253-BANK'"));
    createAndDisburseLoan();
  }

  @Test
  void nativeLoanDisbursementIsRejectedUntilItsBranchReopens() {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_office(id,parent_id,hierarchy,name,opening_date)
        VALUES(91743,1,'.1.91743.','MX-743 Loan Branch',DATE '2020-01-01');
        """);
    var admin = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    long branchClient =
        resource(
            postAdmin(
                "/clients",
                """
                {"officeId":91743,"legalFormId":1,"firstname":"MX743","lastname":"Borrower",
                 "active":true,"activationDate":"%s","dateFormat":"yyyy-MM-dd","locale":"en"}
                """
                    .formatted(businessDate)));
    long branchLoan = createApprovedLoan(branchClient);
    String office = SavingsTestUtils.CONTEXT_PATH + "/api/v2/offices/91743";
    given(admin)
        .queryParam("command", "disable")
        .body(
            """
            {"reason":"Seasonal closure","effectiveFrom":"%s","locale":"en","dateFormat":"yyyy-MM-dd"}
            """
                .formatted(businessDate))
        .post(office)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);

    given(admin)
        .body(disbursementBody())
        .post(API + "/loans/" + branchLoan + "?command=disburse")
        .then()
        .log()
        .ifValidationFails()
        .statusCode(403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.disabled"));
    assertEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_loan_transaction WHERE loan_id=" + branchLoan));
    given(admin)
        .queryParam("command", "enable")
        .body("{}")
        .post(office)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);
    postAdmin("/loans/" + branchLoan + "?command=disburse", disbursementBody());
    assertNotEquals(
        "0",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_loan_transaction WHERE loan_id=" + branchLoan));
  }

  @Test
  void cashPendingClearReturnAndIdempotencyUseNativeFinancialState() {
    get(PATH + "/context").then().body("officeId", equalTo(1)).body("cashierId", notNullValue());
    get(PATH + "/loans/" + loanId).then().body("id", equalTo(loanId.intValue()))
        .body("repaymentSchedule", notNullValue()).body("transactions", notNullValue());
    final String beforeCash = outstanding();
    final String cashBody =
        paymentBody("cash-payment-1", "CASH", 20, cashPaymentTypeId,
            "\"denominations\":[{\"denominationId\":\"" + cashDenomination + "\",\"quantity\":2}]");
    final Response cash = post(PATH, cashBody, 200);
    cash.then().body("status", equalTo("COMPLETED")).body("loanTransactionId", notNullValue())
        .body("cashierTransactionId", notNullValue()).body("principalPortion", notNullValue())
        .body("tenderAmount", equalTo(20.0F));
    final String afterCash = outstanding();
    assertNotEquals(beforeCash, afterCash);
    assertEquals("1", querySingleValueInDefaultTenant(
        "SELECT COUNT(*) FROM m_cashier_transactions ct JOIN m_base_teller_credit_payment p"
            + " ON ct.entity_type='BASE_TELLER_CREDIT_PAYMENT' AND ct.entity_id=p.id"
            + " WHERE p.idempotency_key='cash-payment-1'"));
    assertEquals("0.000000", querySingleValueInDefaultTenant(
        "SELECT (SUM(CASE WHEN type_enum=1 THEN amount ELSE 0 END)-"
            + "SUM(CASE WHEN type_enum=2 THEN amount ELSE 0 END))::numeric(19,6)"
            + " FROM acc_gl_journal_entry WHERE loan_transaction_id IN"
            + " (SELECT id FROM m_loan_transaction WHERE loan_id=" + loanId + ")"));
    post(PATH, cashBody, 200).then().body("loanTransactionId", equalTo(cash.path("loanTransactionId")));
    get(PATH + "/" + cash.path("receiptNumber")).then()
        .body("loanTransactionId", equalTo(cash.path("loanTransactionId")))
        .body("denominations[0].quantity", equalTo(2));

    final String pendingBody =
        paymentBody("pending-check-1", "CHECK", 20, checkPaymentTypeId, checkJson("90001", "SUBJECT_TO_COLLECTION"));
    final String beforePending = outstanding();
    final Response pending = post(PATH, pendingBody, 200);
    pending.then().body("status", equalTo("PENDING_COLLECTION")).body("loanTransactionId", equalTo(null));
    assertEquals(beforePending, outstanding());
    final Number pendingCheckId = pending.path("check.id");
    post(PATH, pendingBody, 200).then().body("check.id", equalTo(pendingCheckId));
    final String clearBody = "{\"idempotencyKey\":\"clear-check-1\"}";
    postAs(NO_CLEAR_USERNAME, PATH + "/checks/" + pendingCheckId + "/clear", clearBody, 403);
    assertEquals(beforePending, outstanding());
    final Response cleared = post(PATH + "/checks/" + pendingCheckId + "/clear", clearBody, 200);
    cleared.then().body("status", equalTo("CLEARED")).body("loanTransactionId", notNullValue());
    assertNotEquals(beforePending, outstanding());
    post(PATH + "/checks/" + pendingCheckId + "/clear", clearBody, 200)
        .then().body("loanTransactionId", equalTo(cleared.path("loanTransactionId")));

    final Response returned =
        post(PATH, paymentBody("return-check-1", "CHECK", 20, checkPaymentTypeId,
            checkJson("90002", "SUBJECT_TO_COLLECTION")), 200);
    final String beforeReturn = outstanding();
    final Number returnedCheckId = returned.path("check.id");
    final String returnBody = "{\"idempotencyKey\":\"return-transition-1\",\"reason\":\"NSF\"}";
    post(PATH + "/checks/" + returnedCheckId + "/return", returnBody, 200)
        .then().body("status", equalTo("RETURNED")).body("loanTransactionId", equalTo(null));
    post(PATH + "/checks/" + returnedCheckId + "/return", returnBody, 200)
        .then().body("status", equalTo("RETURNED")).body("loanTransactionId", equalTo(null));
    assertEquals(beforeReturn, outstanding());
    assertEquals("LOAN", querySingleValueInDefaultTenant("SELECT origin_type FROM m_base_teller_returned_check WHERE credit_payment_check_id=" + returnedCheckId));
    assertEquals("1", querySingleValueInDefaultTenant("SELECT COUNT(*) FROM m_base_teller_returned_check WHERE credit_payment_check_id=" + returnedCheckId));

    // WEB-1494: the returned check is retrievable by the Returned Check Payment search.
    final String returnedOn = querySingleValueInDefaultTenant(
        "SELECT returned_on_date::text FROM m_base_teller_returned_check WHERE credit_payment_check_id=" + returnedCheckId);
    final String beforeSearch = returnedCheckSnapshot();
    final Response found = searchReturnedChecks(returnedOn, "  web1253 BORROWER ", tellerId(),
        currency.toLowerCase(Locale.ROOT));
    final String loanReturn = "pageItems.find { it.checkNumber == '90002' }";
    found.then().body(loanReturn + ".originType", equalTo("LOAN")).body(loanReturn + ".status", equalTo("RETURNED"));
    assertEquals(beforeSearch, returnedCheckSnapshot());
    searchReturnedChecks(LocalDate.parse(returnedOn).minusDays(1).toString(), "web1253", tellerId(), currency)
        .then().body("totalFilteredRecords", equalTo(0)).body("pageItems", empty());
    final Number loanReturnId = found.path(loanReturn + ".id");
    get(RETURNED_PATH + "/" + loanReturnId).then().body("originType", equalTo("LOAN"));
    post(RETURNED_PATH + "/" + loanReturnId + "/settle", settleBody("web1494-loan-settle", 2), 403)
        .then().body(containsString("loan.settlement.unsupported"));
    assertEquals(beforeSearch, returnedCheckSnapshot());
  }

  @Test
  void savingsReturnedCheckSettlesOnceWithReceipt() {
    // No API records savings-deposit returns (WEB-1494); this fixture stands in for that producer.
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_base_teller_returned_check
          (deposit_id,deposit_check_detail_id,client_id,check_type,check_bank,check_number,amount,
           currency_code,office_id,teller_id,returned_on_date,return_reason,status,origin_type)
        VALUES (NULL,914940,%s,'PERSONAL','WEB-1253 Test Bank','1494-1',25,%s,1,%s,CURRENT_DATE,
                'NSF','RETURNED','SAVINGS');
        """,
        clientId, currency, tellerId());
    final String returnedOn = querySingleValueInDefaultTenant(
        "SELECT returned_on_date::text FROM m_base_teller_returned_check WHERE deposit_check_detail_id=914940");
    final Response found = searchReturnedChecks(returnedOn, "web1253", tellerId(), currency);
    found.then().body("pageItems.find { it.checkNumber == '1494-1' }.originType", equalTo("SAVINGS"));
    final Number id = found.path("pageItems.find { it.checkNumber == '1494-1' }.id");
    final String body = settleBody("web1494-savings-settle", 3);

    final Response settled = post(RETURNED_PATH + "/" + id + "/settle", body, 200);
    settled.then().body("status", equalTo("SETTLED")).body("changeAmount", equalTo(5.0F))
        .body("cashierTransactionId", notNullValue());
    assertEquals(businessDate, querySingleValueInDefaultTenant(
        "SELECT txn_date::text FROM m_cashier_transactions WHERE id=" + settled.path("cashierTransactionId")));
    post(RETURNED_PATH + "/" + id + "/settle", body, 200)
        .then().body("receiptNumber", equalTo(settled.path("receiptNumber")));
    get(RETURNED_PATH + "/receipts/" + settled.path("receiptNumber")).then().body("status", equalTo("SETTLED"));
    post(RETURNED_PATH + "/" + id + "/settle", settleBody("web1494-savings-settle-again", 3), 403)
        .then().body(containsString("returned.check.not.payable"));
    assertEquals("1", querySingleValueInDefaultTenant(
        "SELECT COUNT(*) FROM m_base_teller_returned_check_payment WHERE returned_check_id=" + id));
    searchReturnedChecks(returnedOn, "web1253", tellerId(), currency)
        .then().body("pageItems.findAll { it.checkNumber == '1494-1' }", empty());
  }

  private static String tellerId() {
    return querySingleValueInDefaultTenant("SELECT id FROM m_tellers WHERE name='WEB-1253 Window'");
  }

  private static Response searchReturnedChecks(
      final String date, final String customerName, final String tellerId, final String currencyCode) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), USERNAME, "password"))
        .queryParam("date", date).queryParam("customerName", customerName)
        .queryParam("tellerId", tellerId).queryParam("currencyCode", currencyCode)
        .when().get(RETURNED_PATH).then().log().ifValidationFails().statusCode(200).extract().response();
  }

  private static String returnedCheckSnapshot() {
    return querySingleValueInDefaultTenant(
        "SELECT COALESCE((SELECT md5(string_agg(rc::text,'|' ORDER BY rc.id)) FROM m_base_teller_returned_check rc),'')"
            + " || ':' || (SELECT COUNT(*) FROM m_base_teller_returned_check_payment)"
            + " || ':' || (SELECT COUNT(*) FROM m_cashier_transactions)");
  }

  private static String settleBody(final String key, final int tens) {
    // Same shape the web app sends: the date in the user's dateFormat and locale.
    final String uiDate =
        LocalDate.parse(businessDate).format(DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH));
    return "{\"idempotencyKey\":\"" + key + "\",\"locale\":\"en\",\"dateFormat\":\"dd MMMM yyyy\","
        + "\"cashReceived\":" + (tens * 10) + ",\"currencyCode\":\""
        + currency + "\",\"paymentTypeId\":" + cashPaymentTypeId + ",\"transactionDate\":\"" + uiDate
        + "\",\"denominations\":[{\"denominationId\":\"" + cashDenomination + "\",\"value\":10,\"quantity\":"
        + tens + "}]}";
  }

  @Test
  void contextConfigurationFailuresAreStructuredAndCannotAuthorizeDirectPayments() {
    final String[] cases = {
      "missing-staff",
      "no-allocation",
      "expired",
      "future",
      "wrong-office",
      "ambiguous",
      "inactive-staff",
      "inactive-teller"
    };
    for (String scenario : cases) {
      final String username = contextUser(scenario);
      final String cashierFilter =
          " WHERE staff_id=(SELECT staff_id FROM m_appuser WHERE username="
              + sqlLiteral(username)
              + ")";
      final String tellerFilter =
          " WHERE id=(SELECT teller_id FROM m_cashiers" + cashierFilter + " LIMIT 1)";
      final String suffix;
      switch (scenario) {
        case "missing-staff" -> {
          contextSql("UPDATE m_appuser SET staff_id=NULL WHERE username=%s", username);
          suffix = "cashier.context.required";
        }
        case "no-allocation" -> {
          contextSql("DELETE FROM m_cashiers" + cashierFilter);
          suffix = "cashier.not.allocated";
        }
        case "expired" -> {
          contextSql("UPDATE m_cashiers SET end_date=%s::date-1" + cashierFilter, businessDate);
          suffix = "cashier.not.allocated";
        }
        case "future" -> {
          contextSql("UPDATE m_cashiers SET start_date=%s::date+1" + cashierFilter, businessDate);
          suffix = "cashier.not.allocated";
        }
        case "wrong-office" -> {
          final Long office =
              resource(
                  postAdmin(
                      "/offices",
                      "{\"name\":\"WEB1496 Other\",\"parentId\":1,\"openingDate\":\""
                          + businessDate
                          + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}"));
          contextSql("UPDATE m_tellers SET office_id=%s" + tellerFilter, office);
          suffix = "cashier.not.allocated";
        }
        case "ambiguous" -> {
          contextSql(
              "INSERT INTO m_cashiers(staff_id,teller_id,full_day) SELECT staff_id,teller_id,true"
                  + " FROM m_cashiers"
                  + cashierFilter);
          suffix = "cashier.allocation.ambiguous";
        }
        case "inactive-staff" -> {
          contextSql(
              "UPDATE m_staff SET is_active=false WHERE id=(SELECT staff_id FROM m_appuser WHERE"
                  + " username=%s)",
              username);
          suffix = "cashier.staff.inactive";
        }
        case "inactive-teller" -> {
          contextSql("UPDATE m_tellers SET state=400" + tellerFilter);
          suffix = "cashier.not.allocated";
        }
        default -> throw new AssertionError(scenario);
      }
      final String before = financialSnapshot();
      final Response response =
          given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
              .when()
              .get(PATH + "/context");
      response
          .then()
          .statusCode(403)
          .body(
              "errors[0].userMessageGlobalisationCode",
              equalTo("error.msg.base.teller.credit.payment." + suffix));
      final String body =
          paymentBody(
              "web1496-" + scenario,
              "CASH",
              10,
              cashPaymentTypeId,
              "\"denominations\":[{\"denominationId\":\""
                  + cashDenomination
                  + "\",\"quantity\":1}]");
      postAs(username, PATH + "/preview", body, 403).then().body(containsString(suffix));
      postAs(username, PATH, body, 403).then().body(containsString(suffix));
      assertEquals(before, financialSnapshot());
    }
    // Authentication and role denial remain native security failures.
    given(SavingsTestUtils.requestSpec(getFineractPort()))
        .auth()
        .none()
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(401);
    final String denied = contextUser("no-permission");
    contextSql(
        "DELETE FROM m_appuser_role WHERE appuser_id=(SELECT id FROM m_appuser WHERE username=%s)",
        denied);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), denied, "password"))
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(403)
        .body("userMessageGlobalisationCode", equalTo("error.msg.not.authorized"));
  }

  @Test
  void administratorCanRepairMissingStaffThroughNativeUserAdministration() {
    final String username = contextUser("admin-recovery");
    final String userId =
        querySingleValueInDefaultTenant(
            "SELECT id FROM m_appuser WHERE username=" + sqlLiteral(username));
    final String staffId =
        querySingleValueInDefaultTenant(
            "SELECT staff_id FROM m_appuser WHERE username=" + sqlLiteral(username));
    contextSql("UPDATE m_appuser SET staff_id=NULL WHERE id=%s", userId);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(403)
        .body(containsString("cashier.context.required"));
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .body("{\"officeId\":1,\"staffId\":" + staffId + "}")
        .when()
        .put(API + "/users/" + userId)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(200);
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(200)
        .body("officeId", equalTo(1))
        .body("cashierId", notNullValue());
  }

  @Test
  void configurationIsMethodSpecificAndExpiredAssignmentsBlockNewPaymentsButAllowReplay() {
    final String username = contextUser("ready");
    final String beforeContext = financialSnapshot();
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
        .when()
        .get(PATH + "/context")
        .then()
        .statusCode(200)
        .body("officeId", equalTo(1))
        .body("businessDate", equalTo(businessDate))
        .body("tellerId", notNullValue())
        .body("cashierId", notNullValue());
    assertEquals(beforeContext, financialSnapshot());
    final String cashBody =
        paymentBody(
            "web1496-valid-cash",
            "CASH",
            10,
            cashPaymentTypeId,
            "\"denominations\":[{\"denominationId\":\"" + cashDenomination + "\",\"quantity\":1}]");
    final String wrongType =
        cashBody
            .replace("web1496-valid-cash", "web1496-wrong-type")
            .replace(
                "\"paymentTypeId\":" + cashPaymentTypeId,
                "\"paymentTypeId\":" + checkPaymentTypeId);
    postAs(username, PATH + "/preview", wrongType, 403)
        .then()
        .body(containsString("payment.type.mismatch"));
    postAs(username, PATH, wrongType, 403).then().body(containsString("payment.type.mismatch"));
    // No check bank must not block cash, including execution.
    final String activeBankIds =
        querySingleValueInDefaultTenant(
            """
            WITH disabled AS (
              UPDATE m_base_teller_bank SET active=false WHERE active RETURNING id
            )
            SELECT ARRAY(SELECT id FROM disabled)::text
            """);
    final Response cash;
    try {
      given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
          .when()
          .get(PATH + "/context")
          .then()
          .statusCode(200)
          .body("banks", empty());
      postAs(username, PATH + "/preview", cashBody, 200);
      cash = postAs(username, PATH, cashBody, 200);
      postAs(
              username,
              PATH + "/preview",
              paymentBody(
                  "web1496-bank-disabled",
                  "CHECK",
                  10,
                  checkPaymentTypeId,
                  checkJson("149600", "SUBJECT_TO_COLLECTION")),
              403)
          .then()
          .body(containsString("bank.invalid"));
      postAs(
              username,
              PATH,
              paymentBody(
                  "web1496-bank-disabled",
                  "CHECK",
                  10,
                  checkPaymentTypeId,
                  checkJson("149600", "SUBJECT_TO_COLLECTION")),
              403)
          .then()
          .body(containsString("bank.invalid"));
    } finally {
      contextSql("UPDATE m_base_teller_bank SET active=true WHERE id=ANY(%s::bigint[])", activeBankIds);
    }
    final Number pendingCheck;
    // Denominations are needed only for cash in the selected loan currency.
    contextSql(
        "UPDATE m_service_payment_denomination SET active=false WHERE identifier=%s AND"
            + " currency_code=%s",
        cashDenomination, currency);
    try {
      postAs(username, PATH + "/preview", cashBody, 403)
          .then()
          .body(containsString("denomination.unsupported"));
      postAs(username, PATH, cashBody.replace("web1496-valid-cash", "web1496-cash-disabled"), 403)
          .then()
          .body(containsString("denomination.unsupported"));
      given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
          .when()
          .get(PATH + "/context")
          .then()
          .statusCode(200);
      final String checkBody =
          paymentBody(
              "web1496-check-no-cash",
              "CHECK",
              10,
              checkPaymentTypeId,
              checkJson("149601", "SUBJECT_TO_COLLECTION"));
      final String balance = outstanding();
      postAs(username, PATH + "/preview", checkBody, 200);
      final Response pending = postAs(username, PATH, checkBody, 200);
      pending.then().body("status", equalTo("PENDING_COLLECTION"));
      pendingCheck = pending.path("check.id");
      assertEquals(balance, outstanding());
    } finally {
      contextSql(
          "UPDATE m_service_payment_denomination SET active=true WHERE identifier=%s AND"
              + " currency_code=%s",
          cashDenomination, currency);
    }
    contextSql(
        "UPDATE m_cashiers SET end_date=%s::date-1 WHERE staff_id=(SELECT staff_id FROM m_appuser"
            + " WHERE username=%s)",
        businessDate, username);
    final String before = financialSnapshot();
    postAs(username, PATH, cashBody, 200)
        .then()
        .body("loanTransactionId", equalTo(cash.path("loanTransactionId")));
    given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
        .when()
        .get(PATH + "/" + cash.path("receiptNumber"))
        .then()
        .statusCode(200);
    final String newBody = cashBody.replace("web1496-valid-cash", "web1496-after-expiry");
    postAs(username, PATH + "/preview", newBody, 403)
        .then()
        .body(containsString("cashier.not.allocated"));
    postAs(username, PATH, newBody, 403).then().body(containsString("cashier.not.allocated"));
    assertEquals(before, financialSnapshot());
    postAs(
            username,
            PATH + "/checks/" + pendingCheck + "/clear",
            "{\"idempotencyKey\":\"web1496-clear-after-expiry\"}",
            200)
        .then()
        .body("status", equalTo("CLEARED"))
        .body("loanTransactionId", notNullValue());
  }

  private static String contextUser(String suffix) {
    final String username = "web1496-" + suffix;
    contextSql(
        """
        INSERT INTO m_staff(is_loan_officer,office_id,firstname,lastname,display_name,is_active)
        VALUES(false,1,'WEB1496',%s,%s,true);
        INSERT INTO m_tellers(office_id,name,state) VALUES(1,%s,300);
        INSERT INTO m_cashiers(staff_id,teller_id,full_day)
        SELECT s.id,t.id,true FROM m_staff s,m_tellers t WHERE s.display_name=%s AND t.name=%s;
        INSERT INTO m_appuser(office_id,staff_id,username,firstname,lastname,password,email,
          firsttime_login_remaining,nonexpired,nonlocked,nonexpired_credentials,enabled,
          last_time_password_updated,password_never_expires)
        SELECT 1,s.id,%s,'WEB1496','Operator',u.password,'web1496@example.test',false,
          true,true,true,true,CURRENT_DATE,true FROM m_appuser u,m_staff s
        WHERE u.username='mifos' AND s.display_name=%s;
        INSERT INTO m_appuser_role(appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r WHERE u.username=%s AND r.name='WEB-1253 teller';
        """,
        suffix, username, username, username, username, username, username, username);
    return username;
  }

  private static void contextSql(String template, Object... parameters) {
    executeSqlInDefaultTenant(template + ";", parameters);
  }

  private static String financialSnapshot() {
    return querySingleValueInDefaultTenant(
        "SELECT concat_ws(':',"
            + "(SELECT COUNT(*) FROM m_base_teller_credit_payment),"
            + "(SELECT COUNT(*) FROM m_loan_transaction),"
            + "(SELECT COUNT(*) FROM m_cashier_transactions),"
            + "(SELECT COUNT(*) FROM acc_gl_journal_entry))");
  }

  private static void createAndDisburseLoan() {
    final Long fund = gl("WEB1253-FUND", "WEB-1253 Fund", 1);
    final Long portfolio = gl("WEB1253-PORT", "WEB-1253 Portfolio", 1);
    final Long interest = gl("WEB1253-INT", "WEB-1253 Interest", 4);
    final Long fee = gl("WEB1253-FEE", "WEB-1253 Fee", 4);
    final Long penalty = gl("WEB1253-PEN", "WEB-1253 Penalty", 4);
    final Long recovery = gl("WEB1253-REC", "WEB-1253 Recovery", 4);
    final Long writeOff = gl("WEB1253-WOFF", "WEB-1253 Write Off", 5);
    final Long suspense = gl("WEB1253-SUSP", "WEB-1253 Suspense", 1);
    final Long overpayment = gl("WEB1253-OVER", "WEB-1253 Overpayment", 2);
    clientId = resource(postAdmin("/clients", "{\"officeId\":1,\"legalFormId\":1,\"firstname\":\"WEB1253\",\"lastname\":\"Borrower\",\"active\":true,\"activationDate\":\"" + businessDate + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}"));
    final String product = "{\"name\":\"WEB-1253 Loan\",\"shortName\":\"W125\",\"currencyCode\":\"" + currency
        + "\",\"digitsAfterDecimal\":2,\"inMultiplesOf\":0,\"principal\":1000,\"minPrincipal\":100,\"maxPrincipal\":2000,"
        + "\"numberOfRepayments\":10,\"repaymentEvery\":1,\"repaymentFrequencyType\":2,\"interestRatePerPeriod\":10,"
        + "\"interestRateFrequencyType\":3,\"amortizationType\":1,\"interestType\":0,\"interestCalculationPeriodType\":1,"
        + "\"daysInYearType\":365,\"daysInMonthType\":30,\"isInterestRecalculationEnabled\":false,"
        + "\"transactionProcessingStrategyCode\":\"mifos-standard-strategy\",\"accountingRule\":2,\"fundSourceAccountId\":" + fund
        + ",\"loanPortfolioAccountId\":" + portfolio + ",\"interestOnLoanAccountId\":" + interest
        + ",\"incomeFromFeeAccountId\":" + fee + ",\"incomeFromPenaltyAccountId\":" + penalty
        + ",\"incomeFromRecoveryAccountId\":" + recovery + ",\"writeOffAccountId\":" + writeOff
        + ",\"transfersInSuspenseAccountId\":" + suspense + ",\"overpaymentLiabilityAccountId\":" + overpayment
        + ",\"locale\":\"en\"}";
    loanProductId = resource(postAdmin("/loanproducts", product));
    loanId = createApprovedLoan(clientId);
    postAdmin("/loans/" + loanId + "?command=disburse", disbursementBody());
  }

  private static long createApprovedLoan(long clientId) {
    final String application =
        "{\"clientId\":"
            + clientId
            + ",\"loanType\":\"individual\",\"productId\":"
            + loanProductId
            + ",\"principal\":1000,\"loanTermFrequency\":10,\"loanTermFrequencyType\":2,\"numberOfRepayments\":10,"
            + "\"repaymentEvery\":1,\"repaymentFrequencyType\":2,\"interestRatePerPeriod\":10,\"interestRateFrequencyType\":3,"
            + "\"amortizationType\":1,\"interestType\":0,\"interestCalculationPeriodType\":1,"
            + "\"transactionProcessingStrategyCode\":\"mifos-standard-strategy\",\"expectedDisbursementDate\":\""
            + businessDate
            + "\",\"submittedOnDate\":\""
            + businessDate
            + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}";
    long approvedLoanId = resource(postAdmin("/loans", application));
    postAdmin(
        "/loans/" + approvedLoanId + "?command=approve",
        "{\"approvedLoanAmount\":1000,\"approvedOnDate\":\""
            + businessDate
            + "\",\"dateFormat\":\"yyyy-MM-dd\",\"locale\":\"en\"}");
    return approvedLoanId;
  }

  private static String disbursementBody() {
    return """
    {"actualDisbursementDate":"%s","transactionAmount":1000,"paymentTypeId":%s,
     "dateFormat":"yyyy-MM-dd","locale":"en"}
    """
        .formatted(businessDate, cashPaymentTypeId);
  }

  private static Long gl(final String code, final String name, final int type) {
    return resource(postAdmin("/glaccounts", "{\"name\":\"" + name + "\",\"glCode\":\"" + code + "\",\"type\":" + type + ",\"usage\":1,\"manualEntriesAllowed\":true}"));
  }

  private static Response postAdmin(final String path, final String body) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .body(body).when().post(API + path).then().log().ifValidationFails().statusCode(200).extract().response();
  }

  private static Response post(final String path, final String body, final int status) {
    return postAs(USERNAME, path, body, status);
  }

  private static Response postAs(final String username, final String path, final String body, final int status) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), username, "password"))
        .body(body).when().post(path).then().log().ifValidationFails().statusCode(status).extract().response();
  }

  private static Response get(final String path) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), USERNAME, "password"))
        .when().get(path).then().log().ifValidationFails().statusCode(200).extract().response();
  }

  private static Long resource(final Response response) {
    return ((Number) response.path("resourceId")).longValue();
  }

  private static String outstanding() {
    return querySingleValueInDefaultTenant("SELECT principal_outstanding_derived::text FROM m_loan WHERE id=" + loanId);
  }

  private static String paymentBody(final String key, final String method, final int amount,
      final Long paymentType, final String detail) {
    return "{\"idempotencyKey\":\"" + key + "\",\"clientId\":" + clientId + ",\"loanId\":" + loanId
        + ",\"paymentMethod\":\"" + method + "\",\"amount\":" + amount + ",\"currencyCode\":\"" + currency
        + "\",\"paymentTypeId\":" + paymentType + "," + detail + "}";
  }

  private static String checkJson(final String number, final String classification) {
    return "\"check\":{\"bankId\":" + bankId + ",\"checkType\":\"PERSONAL\",\"checkNumber\":\"" + number
        + "\",\"accountNumber\":\"ACC-1\",\"routingCode\":\"RT-1\",\"classification\":\"" + classification + "\"}";
  }
}
