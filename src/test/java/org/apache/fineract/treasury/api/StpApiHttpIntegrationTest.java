/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.apache.fineract.treasury.service.TreasuryFixtures;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpProvider;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpRuntime;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpServer;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpServer.Behaviour;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * STP over HTTP on a real Fineract, with native savings accounts and a native credit. The STP it
 * talks to is synthetic, and so are its protocol, the people and their accounts.
 */
class StpApiHttpIntegrationTest extends TreasuryHttpSupport {
  static final String STP = "/v2/treasury/stp";
  static final String PAYMENTS = STP + "/payments";
  static final String MOVEMENTS = STP + "/transactions";
  static final String NOTICES = STP + "/notifications";
  static final String ACCESSORIES = "/v2/treasury/accessories";
  static final String BENEFICIARY = "999180000000000772";

  private long product;
  private long stranger;
  private long loan;
  private long cash;

  StpApiHttpIntegrationTest() {
    super("web1704stp");
  }

  @Override
  Map<String, ?> configuration(Map<String, ?> changes) {
    Map<String, Object> all = new LinkedHashMap<>();
    all.put("hostToHost.enabled", false);
    all.putAll(changes);
    return TreasuryFixtures.stp("stp:stp-http", SyntheticStpProvider.CONTRACT, all);
  }

  @BeforeAll
  void customers() {
    role("gateway", 1, List.of("RECEIVE_TREASURY_STP"));
    user(
        "operator",
        1,
        "CREATE_TREASURY_TRANSACTION",
        "CREATE_TREASURY_BATCH",
        "CLASSIFY_TREASURY_TRANSACTION",
        "PROCESS_TREASURY_BATCH",
        "EXECUTE_TREASURY_PROCESSING",
        "RECOVER_TREASURY_PROCESSING",
        "READ_CLIENT");
    stranger = customer("Another");
    product = savingsProduct();
    loan = loan(client);
    Map<String, Object> cash = new HashMap<>();
    cash.put("name", "Synthetic cash");
    cash.put("description", "WEB-1704");
    cash.put("isCashPayment", true);
    cash.put("position", 1);
    this.cash = create("/v1/paymenttypes", cash);
    accounting = accounting();
  }

  @BeforeEach
  void stpAnswersNormally() {
    control(Map.of("behaviour", Behaviour.TAKE));
  }

  /** Whatever happened, no account was debited or credited and nothing counts as settled. */
  @AfterEach
  void noMoneyMoved() {
    assertEquals(accounting, accounting());
    assertEquals(
        "0",
        value(
            "SELECT count(*) FROM m_treasury_transaction WHERE processing_status = 'SETTLED' OR"
                + " reconciliation_status <> 'PENDING'"));
  }

  /** A hold is no entry: it reserves money that stays on the account. */
  @Override
  String accounting() {
    return value(
        "SELECT concat_ws('/', (SELECT count(*) FROM acc_gl_journal_entry), (SELECT count(*) FROM"
            + " m_savings_account_transaction WHERE transaction_type_enum NOT IN (20, 21)), (SELECT"
            + " count(*) FROM m_loan_transaction), (SELECT count(*) FROM"
            + " m_account_transfer_transaction), (SELECT sum(account_balance_derived) FROM"
            + " m_savings_account), (SELECT count(*) || ':' || sum(principal_amount) FROM m_loan),"
            + " (SELECT count(*) FROM m_loan_charge))");
  }

  @Test
  void anAuthorizedPaymentLeavesOnceAndIsFollowedToItsEnd() throws Exception {
    long account = account(client, "1000");
    var request = payment(account, "100.10");
    var recorded = call("maker", "POST", PAYMENTS, request, 200);
    long id = recorded.getLong("id");
    assertEquals("STP", recorded.getString("channel"));
    assertEquals("PAYMENT_ORDER", recorded.getString("executionMode"));
    assertEquals("CUSTOMER", recorded.getString("classification"));
    assertEquals("DRAFT", recorded.getString("processingStatus"));
    assertFalse(recorded.prettify().contains(BENEFICIARY));
    assertEquals(id, call("maker", "POST", PAYMENTS, request, 200).getLong("id"), "a repetition");
    request.put("amount", new BigDecimal("100.11"));
    call("maker", "POST", PAYMENTS, request, 409);

    long batch = batch("maker", "STP_PAYMENTS", List.of(id), 200).getLong("id");
    sign(batch);
    assertEquals("0", held(account), "a signature reserves nothing");
    // The agent that already existed sends it, as the user of the jobs.
    allowTheSystemUser();
    var scheduled = nativeRun("TR_AGENT");
    assertEquals("success", scheduled.getFirst(), scheduled::toString);
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id));
    String tracking = tracking(id);
    assertEquals(1, submissions(tracking));
    assertEquals("100.1", held(account), "reserved on the native account");

    var statuses =
        together(4, () -> raw("operator", "POST", RUNS, run("AGENT_CYCLE", null, key())));
    assertTrue(List.of(200, 409).containsAll(statuses), statuses::toString);
    agent();
    assertEquals(1, submissions(tracking), "only sent once");
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id));

    control(Map.of("tracking", tracking, "status", "SYN-PAID"));
    call("operator", "POST", RUNS, run("STP_STATUS", null, key()), 200);
    var paid = call("operator", "GET", MOVEMENTS + "/" + id, null, 200);
    assertEquals("ACCEPTED", paid.getString("movement.transaction.processingStatus"));
    assertEquals("PENDING", paid.getString("movement.transaction.reconciliationStatus"));
    assertEquals("SYN-PAID", paid.getString("movement.providerStatus"), "in the words of STP");
    assertEquals("Synthetic Beneficiary", paid.getString("payment.beneficiaryName"));
    assertEquals("****0772", paid.getString("payment.beneficiaryAccount"));
    assertEquals(true, paid.get("orders[0].fundsHeld"));
    assertEquals("100.1", held(account), "the debit belongs to settlement");

    var history = call("operator", "GET", TRANSACTIONS + "/" + id + "/history", null, 200);
    assertTrue(history.getList("type").contains("FUNDS_HELD"), history::prettify);
    assertEquals("ACCEPTED", history.getString("[-1].toStatus"));
    String reference = paid.getString("movement.providerReference");
    String filter =
        "?direction=OUTGOING&processingStatus=ACCEPTED&classification=CUSTOMER&currencyCode=MXN"
            + "&clientId="
            + client
            + "&businessDate="
            + today;
    for (String external : List.of(tracking, reference))
      assertEquals(
          id,
          call("operator", "GET", MOVEMENTS + filter + "&externalReference=" + external, null, 200)
              .getLong("pageItems[0].transaction.id"));
    var withheld = call("maker", "GET", MOVEMENTS + "/" + id, null, 200);
    assertNull(withheld.get("payment.beneficiaryName"), "needs READ_CLIENT");
    assertNull(withheld.get("movement.transaction.clientId"));
  }

  @Test
  void nothingLeavesWithoutSignaturesFundsOrLimits() {
    long account = account(client, "3000");
    long unsigned = pay(payment(account, "10"));
    long draft = batch("maker", "STP_PAYMENTS", List.of(unsigned), 200).getLong("id");
    long waiting = pay(payment(account, "20"));
    long request =
        submit(batch("maker", "STP_PAYMENTS", List.of(waiting), 200).getLong("id"), null);
    decide("maker", REQUESTS, request, "approve", null, 403);
    long own = call("allrounder", "POST", PAYMENTS, payment(account, "30"), 200).getLong("id");
    long mine = batch("allrounder", "STP_PAYMENTS", List.of(own), 200).getLong("id");
    long selfSigned =
        call("allrounder", "POST", BATCHES + "/" + mine + "/submit", Map.of("version", 0), 200)
            .getLong("request.id");
    assertEquals(
        "error.msg.treasury.self.approval",
        code(decide("allrounder", REQUESTS, selfSigned, "approve", null, 403)));
    agent();
    for (long id : List.of(unsigned, waiting, own)) assertEquals("DRAFT/null/null", state(id));
    assertEquals("0", held(account));
    call("maker", "POST", BATCHES + "/" + draft + "/submit", Map.of("version", 0), 200);

    assertEquals(
        "error.msg.treasury.insufficient.funds",
        code(call("maker", "POST", PAYMENTS, payment(account, "3000.01"), 403)));
    assertEquals(
        "error.msg.treasury.paying.account.not.found",
        code(call("maker", "POST", PAYMENTS, payment(account(stranger, "50"), "10"), 403)));
    call("unauthorized", "POST", PAYMENTS, payment(account, "10"), 403);
    call("gateway", "POST", PAYMENTS, payment(account, "10"), 403);
    assertEquals(401, raw(null, "POST", PAYMENTS, payment(account, "10")).statusCode());

    long large = pay(payment(account, "1000.01"));
    long over = batch("maker", "STP_PAYMENTS", List.of(large), 200).getLong("id");
    call("maker", "POST", BATCHES + "/" + over + "/submit", Map.of("version", 0), 400);
    long exception = submit(over, "Agreed with the customer");
    decide("checker", REQUESTS, exception, "approve", "Contract reviewed", 200);
    agent();
    assertEquals("DRAFT/null/null", state(large), "one signature is missing");
    decide("executive", EXCEPTIONS, exception, "approve", "Single payout", 200);
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(large));
    assertEquals("1000.01", held(account));
    // What is reserved cannot be spent twice.
    call("maker", "POST", PAYMENTS, payment(account, "2000"), 403);
  }

  /** An account can be emptied between the signatures and the order. */
  @Test
  void fundsAreCheckedAgainWhenTheOrderLeaves() {
    long account = account(client, "100");
    long first = signed(payment(account, "80"));
    long second = signed(payment(account, "80"));
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(first));
    assertEquals("FAILED/NOT_SENT/null", state(second));
    assertEquals(0, submissions(tracking(second)));
    assertEquals("80", held(account));
  }

  @Test
  void aRefusalReturnsTheReservedFunds() {
    long account = account(client, "500");
    control(Map.of("behaviour", Behaviour.REFUSE));
    long id = signed(payment(account, "60"));
    agent();
    assertEquals("REJECTED/SUBMITTED/SYN-NO", state(id));
    assertEquals("0", held(account), "released on the native account");
    control(Map.of("behaviour", Behaviour.TAKE));
    agent();
    assertEquals(1, submissions(tracking(id)), "a refused order is not repeated");
  }

  /** The order arrived, and the answer did not. */
  @ParameterizedTest
  @EnumSource(
      value = Behaviour.class,
      names = {"STALL", "HANG_UP", "GARBLE"})
  void anUnknownOutcomeIsAskedAboutAndNeverSentAgain(Behaviour behaviour) {
    long account = account(client, "500");
    long id = signed(payment(account, "70"));
    control(Map.of("behaviour", behaviour));
    agent();
    String tracking = tracking(id);
    // The same run asked what became of it.
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id));
    var history = call("operator", "GET", TRANSACTIONS + "/" + id + "/history", null, 200);
    assertTrue(history.getList("toStatus").contains("UNCERTAIN"), history::prettify);
    assertEquals(1, submissions(tracking));
    assertEquals("70", held(account));
    control(Map.of("behaviour", Behaviour.TAKE));
    agent();
    assertEquals(1, submissions(tracking), "never sent again");
    assertEquals(tracking, tracking(id), "nor under another reference");
  }

  @Test
  void aCodeThatNobodyDefinedWaitsForAPerson() {
    long id = signed(payment(account(client, "500"), "15"));
    agent();
    control(Map.of("tracking", tracking(id), "status", "SYN-SOMETHING-NEW"));
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id), "nothing was guessed");
    var event = call("operator", "GET", MOVEMENTS + "/" + id, null, 200);
    assertEquals("SYN-SOMETHING-NEW", event.getString("events[0].providerStatus"));
    assertEquals("REVIEW", event.getString("events[0].status"));
    assertEquals("RESULT_CODE_UNKNOWN", event.getString("movement.reviewCode"));
    String issue = "pageItems.find { it.stp?.transactionId == " + id + " }.";
    var issues = call("operator", "GET", PROCESSING + "/issues?status=OPEN", null, 200);
    assertEquals("RESULT_CODE_UNKNOWN", issues.getString(issue + "errorCode"), issues::prettify);
    var decision =
        Map.of(
            "version",
            issues.getLong(issue + "version"),
            "reason",
            "Asked STP by telephone",
            "resolution",
            "REVIEWED");
    String close = PROCESSING + "/issues/" + issues.getLong(issue + "id") + "/close";
    call("checker", "POST", close, decision, 403);
    call("operator", "POST", close, decision, 200);
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id));
  }

  @Test
  void olderNewsNeverMovesAPaymentBack() {
    long id = signed(payment(account(client, "500"), "25"));
    agent();
    String tracking = tracking(id);
    notice(news("N-2", tracking, "SYN-PAID"));
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", state(id));
    notice(news("N-1", tracking, "SYN-WORKING"), news("N-3", tracking, "SYN-NO"));
    agent();
    assertEquals("ACCEPTED/SUBMITTED/SYN-PAID", state(id));
    var events = call("operator", "GET", NOTICES + "?trackingReference=" + tracking, null, 200);
    assertEquals(
        List.of(
            "NOTICE:APPLIED:SYN-PAID",
            "NOTICE:REVIEW:SYN-NO",
            "NOTICE:SUPERSEDED:SYN-WORKING",
            "QUERY:APPLIED:SYN-WAIT"),
        events.<Map<String, Object>>getList("pageItems").stream()
            .map(e -> e.get("source") + ":" + e.get("status") + ":" + e.get("providerStatus"))
            .sorted()
            .toList());
    // A notice about a payment that nobody signed is evidence, and nothing else.
    long unsigned = pay(payment(account(client, "500"), "35"));
    notice(news("N-4", "STP-OF-NOBODY", "SYN-PAID"));
    agent();
    assertEquals("DRAFT/null/null", state(unsigned));
  }

  @Test
  void aVerifiedDepositIsRecordedOnceForItsCustomer() throws Exception {
    long account = account(client, "10");
    var deposit = deposit("D-1", "75.50", clabe(account));
    var receipt = notice(deposit);
    assertEquals(1, receipt.getInt("received"));
    assertEquals(1, notice(deposit).getInt("repeated"));
    assertEquals(0, deposits("D-1").getInt("totalFilteredRecords"), "the notice records nothing");
    agent();
    assertEquals(1, notice(deposit).getInt("repeated"));
    agent();
    var movements = deposits("D-1");
    assertEquals(1, movements.getInt("totalFilteredRecords"));
    String recorded = "pageItems[0].transaction.";
    assertEquals("CUSTOMER", movements.getString(recorded + "classification"));
    assertEquals("STP_INCOMING", movements.getString(recorded + "type"));
    assertEquals("ACCEPTED", movements.getString(recorded + "processingStatus"));
    assertEquals("PENDING", movements.getString(recorded + "reconciliationStatus"));
    assertEquals(client, movements.getLong(recorded + "clientId"));
    assertEquals(today, movements.getString(recorded + "businessDate"));
    assertEquals(75.5f, movements.getFloat(recorded + "amount"));
    assertEquals("SYN-IN-D-1", movements.getString("pageItems[0].providerReference"));
    assertEquals(
        "10.000000",
        value("SELECT account_balance_derived FROM m_savings_account WHERE id = " + account),
        "a notice is not a credit");
    assertEquals(
        "409", "" + deliver(authentic(deposit("D-1", "7550", clabe(account)))).statusCode());

    byte[] body = body(deposit("D-2", "5", clabe(account)));
    var statuses = together(5, () -> deliver(new Notice(body, sign(body))));
    assertTrue(statuses.stream().allMatch(s -> s == 200 || s == 409), statuses::toString);
    agent();
    assertEquals(1, deposits("D-2").getInt("totalFilteredRecords"));
  }

  @Test
  void onlyAnAuthenticNoticeOfThePermittedUserIsRead() {
    long account = account(client, "10");
    byte[] body = body(deposit("D-3", "75.50", clabe(account)));
    String events = value("SELECT count(*) FROM m_treasury_stp_event");
    for (String signature : new String[] {null, "0".repeat(64), sign(new byte[] {1})})
      assertEquals(
          "error.msg.treasury.message.not.authentic",
          code(deliver(new Notice(body, signature)).jsonPath()));
    byte[] altered =
        new String(body, StandardCharsets.UTF_8)
            .replace("75.50", "95.50")
            .getBytes(StandardCharsets.UTF_8);
    assertEquals(403, deliver(new Notice(altered, sign(body))).statusCode());
    byte[] malformed = "{\"events\":[{}]}".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        "error.msg.treasury.message.not.readable",
        code(deliver(new Notice(malformed, sign(malformed))).jsonPath()));
    // A valid signature is not enough without a permitted user, and the other way round.
    assertEquals(401, deliver(null, new Notice(body, sign(body))).statusCode());
    for (String user : List.of("maker", "operator", "unauthorized"))
      assertEquals(403, deliver(user, new Notice(body, sign(body))).statusCode(), user);
    assertEquals(events, value("SELECT count(*) FROM m_treasury_stp_event"));
    assertEquals(
        "f",
        value(
            "SELECT bool_or(concat(details_json, reason) LIKE '%"
                + clabe(account)
                + "%') FROM m_treasury_audit_event"),
        "what was refused is only known by its digest");
  }

  @Test
  void moneyWithoutACertainOwnerWaitsForAPerson() {
    String unopened = clabe(submittedAccount(client));
    var named = deposit("D-4", "12", "999180000000099994");
    // The right name on the wrong account identifies nobody.
    named.put("to", Map.of("account", "999180000000099994", "name", "Synthetic Customer"));
    notice(named, deposit("D-5", "13", unopened));
    agent();
    for (var expected :
        Map.of("D-4", "ACCOUNT_NOT_FOUND", "D-5", "ACCOUNT_NOT_ACTIVE").entrySet()) {
      var found = deposits(expected.getKey());
      String recorded = "pageItems[0].transaction.";
      assertEquals("UNCLASSIFIED", found.getString(recorded + "classification"));
      assertNull(found.get(recorded + "clientId"), "nobody was guessed");
      assertEquals(expected.getValue(), found.getString("pageItems[0].reviewCode"));
    }
    var unmatched =
        call("operator", "GET", MOVEMENTS + "?unmatched=true&businessDate=" + today, null, 200);
    assertEquals(2, unmatched.getInt("totalFilteredRecords"));

    var found = deposits("D-4");
    long id = found.getLong("pageItems[0].transaction.id");
    var decision =
        Map.of(
            "version",
            found.getLong("pageItems[0].transaction.version"),
            "type",
            "OPERATIONAL_INCOME",
            "reason",
            "Refund of a supplier");
    String classify = TRANSACTIONS + "/" + id + "/classify";
    call("maker", "POST", classify, decision, 403);
    assertEquals(
        "ENTITY", call("operator", "POST", classify, decision, 200).getString("classification"));
  }

  @Test
  void customersAndTheInstitutionAreNeverMixed() {
    long account = account(client, "500");
    long customer = pay(payment(account, "10"));
    long supplier = pay(institutional("ERP", "SUPPLIER", "20"));
    batch("maker", "STP_PAYMENTS", List.of(customer, supplier), 403);
    batch("maker", "STP_SUPPLIERS", List.of(customer), 403);
    batch("maker", "CUSTOMER_PAYMENTS", List.of(customer), 403);
    for (String category : List.of("PAYROLL", "OTHER"))
      assertEquals(
          "error.msg.treasury.classification.not.transmissible",
          code(call("maker", "POST", PAYMENTS, institutional("HR", category, "30"), 403)));
    long unknown = pay(institutional("ERP", "WHATEVER", "40"));
    batch("maker", "STP_SUPPLIERS", List.of(unknown), 403);

    // The general interface takes no orders, so it cannot go round these rules.
    Map<String, Object> order = new HashMap<>();
    order.put("sourceSystem", "STP");
    order.put("sourceCategory", "OUTGOING");
    order.put("idempotencyKey", key());
    order.put("officeId", 1);
    order.put("businessDate", today);
    order.put("direction", "OUTGOING");
    order.put("channel", "STP");
    order.put("executionMode", "PAYMENT_ORDER");
    order.put("currencyCode", "MXN");
    order.put("amount", 10);
    order.put("clientId", client);
    order.put("sourceAccountReference", "STP-CUSTOMERS");
    order.put("destinationAccountReference", "BENEFICIARY-1");
    call("maker", "POST", TRANSACTIONS, order, 400);

    long entity = batch("maker", "STP_SUPPLIERS", List.of(supplier), 200).getLong("id");
    sign(entity);
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(supplier));
    assertEquals("0", held(account), "the institution pays its own suppliers");

    notice(deposit("D-6", "75", clabe(account)));
    call("operator", "POST", RUNS, run("END_OF_DAY", null, key()), 200);
    var day = call("operator", "GET", PROCESSING + "/days/" + today, null, 200);
    assertEquals(
        List.of("STP/ENTITY"),
        day.<Map<String, Object>>getList("[0].figures.batches").stream()
            .map(b -> b.get("channel") + "/" + b.get("classification"))
            .distinct()
            .toList(),
        day::prettify);
    assertEquals("STP", day.getString("[0].figures.externalMovements[0].channel"));
    assertEquals("CUSTOMER", day.getString("[0].figures.externalMovements[0].classification"));
  }

  @Test
  void anExpenseOfACreditKeepsItsFolio() throws Exception {
    var request = expense("250.50", key());
    var issued = call("maker", "POST", ACCESSORIES, request, 200);
    String folio = issued.getString("folio");
    assertEquals(folio, call("maker", "POST", ACCESSORIES, request, 200).getString("folio"));
    var other = new HashMap<>(request);
    other.put("amount", 251);
    call("maker", "POST", ACCESSORIES, other, 409);
    var foreign = new HashMap<>(expense("5", key()));
    foreign.put("clientId", stranger);
    call("maker", "POST", ACCESSORIES, foreign, 404);

    var payment = institutional("CORE", "ACCESSORY", "250.50");
    payment.put("settlementAccountReference", "STP-ACCESSORIES");
    payment.put("clientId", client);
    payment.put("loanId", loan);
    payment.put("accessoryFolio", folio);
    long id = pay(payment);
    payment.put("idempotencyKey", key());
    assertEquals(
        "error.msg.treasury.folio.not.available",
        code(call("maker", "POST", PAYMENTS, payment, 403)));
    batch("maker", "STP_PAYMENTS", List.of(id), 403);
    sign(batch("maker", "STP_ACCESSORIES", List.of(id), 200).getLong("id"));
    agent();

    call("maker", "GET", ACCESSORIES + "/" + folio, null, 403);
    var found = call("operator", "GET", ACCESSORIES + "/" + folio, null, 200);
    assertEquals("LINKED", found.getString("reference.status"));
    assertEquals(loan, found.getLong("reference.loanId"));
    assertEquals(id, found.getLong("payment.transactionId"));
    assertEquals("STP", found.getString("payment.channel"));
    assertEquals("AUTHORIZED", found.getString("payment.authorizationStatus"));
    assertEquals("ACKNOWLEDGED", found.getString("payment.processingStatus"));
    assertEquals(tracking(id), found.getString("payment.trackingReference"));
    String filter =
        "?channel=STP&status=LINKED&type=APPRAISAL&clientId="
            + client
            + "&loanId="
            + loan
            + "&externalReference="
            + tracking(id);
    assertEquals(
        folio,
        call("operator", "GET", ACCESSORIES + filter, null, 200)
            .getString("pageItems[0].reference.folio"));

    var next = new AtomicInteger();
    List<Map<String, Object>> many = new ArrayList<>();
    for (int i = 0; i < 6; i++) many.add(expense("1", key()));
    // Each request is repeated until it is answered, as a client has to after a conflict.
    var statuses =
        together(
            many.size(),
            () -> {
              var one = many.get(next.getAndIncrement());
              Response response;
              do response = raw("maker", "POST", ACCESSORIES, one);
              while (response.statusCode() == 409);
              return response;
            });
    assertEquals(List.of(200), statuses.stream().distinct().toList());
    assertEquals(
        "7/7",
        value("SELECT count(*) || '/' || count(DISTINCT folio) FROM m_treasury_credit_accessory"));
  }

  @Test
  void tenantsAndOfficesShareNothing() {
    long id = signed(payment(account(client, "500"), "45"));
    agent();
    call("northern", "GET", MOVEMENTS + "/" + id, null, 404);
    assertEquals(0, call("northern", "GET", MOVEMENTS, null, 200).getInt("totalFilteredRecords"));
    call("northern", "GET", NOTICES, null, 403);

    // The administrator of the default tenant may do everything there, and it has no STP.
    byte[] body = body(news("N-9", tracking(id), "SYN-PAID"));
    var stranger = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    var delivered =
        given(stranger)
            .header(SyntheticStpServer.SIGNATURE, sign(body))
            .body(body)
            .post(SavingsTestUtils.CONTEXT_PATH + "/api" + NOTICES);
    assertTrue(List.of(403, 404).contains(delivered.statusCode()), delivered::asString);
    assertEquals(
        404,
        given(stranger)
            .get(SavingsTestUtils.CONTEXT_PATH + "/api" + MOVEMENTS + "/" + id)
            .statusCode());
    agent();
    assertEquals("ACKNOWLEDGED/SUBMITTED/SYN-WAIT", state(id));
    assertEquals("0", querySingleValueInDefaultTenant("SELECT count(*) FROM m_treasury_stp_event"));
  }

  record Notice(byte[] body, String signature) {}

  @SafeVarargs
  static byte[] body(Map<String, Object>... events) {
    return new Gson().toJson(Map.of("events", List.of(events))).getBytes(StandardCharsets.UTF_8);
  }

  @SafeVarargs
  static Notice authentic(Map<String, Object>... events) {
    byte[] body = body(events);
    return new Notice(body, sign(body));
  }

  static String sign(byte[] body) {
    return SyntheticStpServer.sign(SyntheticStpRuntime.SECRET, body);
  }

  @SafeVarargs
  final JsonPath notice(Map<String, Object>... events) {
    var response = deliver(authentic(events));
    assertEquals(200, response.statusCode(), response::asString);
    return response.jsonPath();
  }

  Response deliver(Notice notice) {
    return deliver("gateway", notice);
  }

  Response deliver(String user, Notice notice) {
    Map<String, String> headers = new HashMap<>();
    if (notice.signature() != null) headers.put(SyntheticStpServer.SIGNATURE, notice.signature());
    return request(user).headers(headers).body(notice.body()).post(path(NOTICES));
  }

  static Map<String, Object> news(String id, String tracking, String status) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("kind", "ORDER_STATUS");
    event.put("id", id);
    event.put("tracking", tracking);
    event.put("status", status);
    return event;
  }

  static Map<String, Object> deposit(String id, String amount, String to) {
    var event = news(id, "T-" + id, "SYN-PAID");
    event.put("kind", "DEPOSIT");
    event.put("reference", "SYN-IN-" + id);
    event.put("amount", new BigDecimal(amount));
    event.put("currency", "MXN");
    event.put(
        "from",
        Map.of("account", BENEFICIARY, "name", "Synthetic Sender", "institution", "SYN-999"));
    event.put("to", Map.of("account", to, "name", "Synthetic Receiver"));
    event.put("concept", "Payment");
    return event;
  }

  JsonPath deposits(String id) {
    return call(
        "operator", "GET", MOVEMENTS + "?direction=INCOMING&externalReference=T-" + id, null, 200);
  }

  String key() {
    return "KEY-" + numbers.incrementAndGet();
  }

  Map<String, Object> payment(long account, String amount) {
    var body = institutional("STP", "OUTGOING", amount);
    body.put("clientId", client);
    body.put("savingsAccountId", account);
    body.put("settlementAccountReference", "STP-CUSTOMERS");
    return body;
  }

  Map<String, Object> institutional(String system, String category, String amount) {
    Map<String, Object> body = new HashMap<>();
    body.put("sourceSystem", system);
    body.put("sourceCategory", category);
    body.put("idempotencyKey", key());
    body.put("currencyCode", "MXN");
    body.put("amount", new BigDecimal(amount));
    body.put("settlementAccountReference", "STP-OPERATING");
    body.put("beneficiaryName", "Synthetic Beneficiary");
    body.put("beneficiaryAccount", BENEFICIARY);
    body.put("beneficiaryInstitution", "SYN-999");
    body.put("concept", "Synthetic payment");
    return body;
  }

  Map<String, Object> expense(String amount, String key) {
    Map<String, Object> body = new HashMap<>();
    body.put("clientId", client);
    body.put("loanId", loan);
    body.put("type", "APPRAISAL");
    body.put("currencyCode", "MXN");
    body.put("amount", new BigDecimal(amount));
    body.put("idempotencyKey", key);
    return body;
  }

  long pay(Map<String, Object> payment) {
    return call("maker", "POST", PAYMENTS, payment, 200).getLong("id");
  }

  /** A payment of a customer in a batch with all its signatures. */
  long signed(Map<String, Object> payment) {
    long id = pay(payment);
    sign(batch("maker", "STP_PAYMENTS", List.of(id), 200).getLong("id"));
    return id;
  }

  void sign(long batch) {
    decide("checker", REQUESTS, submit(batch, null), "approve", null, 200);
  }

  long submit(long batch, String exceptionReason) {
    return submit("maker", new Draft(batch, null, null), exceptionReason).getLong("request.id");
  }

  JsonPath agent() {
    return call("operator", "POST", RUNS, run("AGENT_CYCLE", null, key()), 200);
  }

  /** Status of the movement, status of its latest order, and the last word of STP. */
  String state(long id) {
    var movement = call("operator", "GET", MOVEMENTS + "/" + id, null, 200);
    return movement.getString("movement.transaction.processingStatus")
        + "/"
        + movement.getString("movement.orderStatus")
        + "/"
        + movement.getString("movement.providerStatus");
  }

  String tracking(long id) {
    return call("operator", "GET", MOVEMENTS + "/" + id, null, 200)
        .getString("movement.trackingReference");
  }

  static String code(JsonPath error) {
    return error.getString("errors[0].userMessageGlobalisationCode");
  }

  void control(Map<String, ?> scene) {
    given()
        .port(getSyntheticStpPort())
        .body(new Gson().toJson(scene))
        .post("/control")
        .then()
        .statusCode(200);
  }

  long submissions(String tracking) {
    return given()
        .port(getSyntheticStpPort())
        .get("/control")
        .jsonPath()
        .getList("submissions", String.class)
        .stream()
        .filter(tracking::equals)
        .count();
  }

  String held(long account) {
    return value(
        "SELECT trim_scale(COALESCE(total_savings_amount_on_hold, 0)) FROM m_savings_account WHERE id"
            + " = "
            + account);
  }

  /** The account number by which the institution knows a savings account, as its external id. */
  String clabe(long account) {
    return value("SELECT external_id FROM m_savings_account WHERE id = " + account);
  }

  private String newClabe() {
    String number = "999180%011d".formatted(numbers.incrementAndGet());
    int sum = 0;
    for (int i = 0; i < number.length(); i++)
      sum += (number.charAt(i) - '0') * new int[] {3, 7, 1}[i % 3] % 10;
    return number + (10 - sum % 10) % 10;
  }

  private void allowTheSystemUser() {
    long role = create("/v1/roles", Map.of("name", "Treasury jobs", "description", "WEB-1704"));
    call(
        "mifos",
        "PUT",
        "/v1/roles/" + role + "/permissions",
        Map.of(
            "permissions",
            Map.of(
                "PROCESS_TREASURY_BATCH",
                true,
                "CREATE_TREASURY_BATCH",
                true,
                "CREATE_TREASURY_TRANSACTION",
                true)),
        200);
    long system = Long.parseLong(value("SELECT id FROM m_appuser WHERE username = 'system'"));
    call("mifos", "PUT", "/v1/users/" + system, Map.of("roles", List.of(role)), 200);
  }

  long account(long owner, String balance) {
    long id = submittedAccount(owner);
    String path = "/v1/savingsaccounts/" + id;
    call("mifos", "POST", path + "?command=approve", dated("approvedOnDate", "2020-02-01"), 200);
    call("mifos", "POST", path + "?command=activate", dated("activatedOnDate", "2020-02-01"), 200);
    call(
        "mifos",
        "POST",
        path + "/transactions?command=deposit",
        dated(
            "transactionDate",
            "2020-02-02",
            "transactionAmount",
            new BigDecimal(balance),
            "paymentTypeId",
            cash),
        200);
    accounting = accounting();
    return id;
  }

  long submittedAccount(long owner) {
    long id =
        create(
            "/v1/savingsaccounts",
            dated(
                "clientId",
                owner,
                "productId",
                product,
                "externalId",
                newClabe(),
                "submittedOnDate",
                "2020-02-01"));
    accounting = accounting();
    return id;
  }

  private long customer(String name) {
    return create(
        "/v1/clients",
        dated(
            "officeId",
            1,
            "legalFormId",
            1,
            "firstname",
            name,
            "lastname",
            "Customer",
            "active",
            true,
            "activationDate",
            "2020-01-02"));
  }

  /** With cash accounting, so that a debit or a credit would leave journal entries. */
  private long savingsProduct() {
    Map<String, Object> body = new HashMap<>();
    body.put("locale", "en");
    body.put("name", "STP savings");
    body.put("shortName", "STP1");
    body.put("description", "WEB-1704");
    body.put("currencyCode", "MXN");
    body.put("digitsAfterDecimal", 2);
    body.put("nominalAnnualInterestRate", 0);
    body.put("interestCompoundingPeriodType", 1);
    body.put("interestPostingPeriodType", 4);
    body.put("interestCalculationType", 1);
    body.put("interestCalculationDaysInYearType", 365);
    body.put("accountingRule", 2);
    body.put("savingsReferenceAccountId", ledger(1));
    body.put("overdraftPortfolioControlId", ledger(1));
    body.put("savingsControlAccountId", ledger(2));
    body.put("transfersInSuspenseAccountId", ledger(2));
    body.put("interestOnSavingsAccountId", ledger(5));
    body.put("writeOffAccountId", ledger(5));
    body.put("incomeFromFeeAccountId", ledger(4));
    body.put("incomeFromPenaltyAccountId", ledger(4));
    body.put("incomeFromInterestId", ledger(4));
    return create("/v1/savingsproducts", body);
  }

  private long ledger(int type) {
    int number = numbers.incrementAndGet();
    return create(
        "/v1/glaccounts",
        Map.of(
            "name",
            "Synthetic ledger " + number,
            "glCode",
            "WEB1704-" + number,
            "type",
            type,
            "usage",
            1,
            "manualEntriesAllowed",
            true));
  }

  private long loan(long owner) {
    Map<String, Object> terms = new HashMap<>();
    terms.put("locale", "en");
    terms.put("principal", 1000);
    terms.put("numberOfRepayments", 10);
    terms.put("repaymentEvery", 1);
    terms.put("repaymentFrequencyType", 2);
    terms.put("interestRatePerPeriod", 10);
    terms.put("interestRateFrequencyType", 3);
    terms.put("amortizationType", 1);
    terms.put("interestType", 0);
    terms.put("interestCalculationPeriodType", 1);
    terms.put("transactionProcessingStrategyCode", "mifos-standard-strategy");
    var offer = new HashMap<>(terms);
    offer.put("name", "STP loan");
    offer.put("shortName", "STP2");
    offer.put("currencyCode", "MXN");
    offer.put("digitsAfterDecimal", 2);
    offer.put("inMultiplesOf", 0);
    offer.put("daysInYearType", 365);
    offer.put("daysInMonthType", 30);
    offer.put("isInterestRecalculationEnabled", false);
    offer.put("accountingRule", 1);
    terms.put("productId", create("/v1/loanproducts", offer));
    terms.put("clientId", owner);
    terms.put("loanType", "individual");
    terms.put("loanTermFrequency", 10);
    terms.put("loanTermFrequencyType", 2);
    terms.put("dateFormat", "yyyy-MM-dd");
    terms.put("submittedOnDate", "2020-02-01");
    terms.put("expectedDisbursementDate", "2020-02-01");
    return create("/v1/loans", terms);
  }
}
