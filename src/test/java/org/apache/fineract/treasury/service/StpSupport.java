/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import com.google.gson.Gson;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.StpData.Detail;
import org.apache.fineract.treasury.service.StpData.Receipt;
import org.apache.fineract.treasury.service.StpOutboundTransactionService.NewPayment;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.stp.StpProperties;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpProvider;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpRuntime;
import org.apache.fineract.treasury.stp.synthetic.SyntheticStpServer;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The jobs with a synthetic STP on this machine, next to the synthetic bank. Native accounts are a
 * minimal fixture here; the HTTP suite uses the ones of a real Fineract.
 */
abstract class StpSupport extends TreasuryProcessingSupport {
  static final String STP_PROFILE = "stp-one";

  /** Accounts of nobody: 999 is not the code of any bank. */
  static final String NORTH_CLABE = "999180000000000206",
      SOUTH_CLABE = "999180000000000219",
      BENEFICIARY = "999180000000000772";

  final SyntheticStpServer stp =
      new SyntheticStpServer(new InetSocketAddress("127.0.0.1", 0), SyntheticStpRuntime.SECRET);
  final List<StpProvider> contracts = new ArrayList<>(List.of(new SyntheticStpProvider()));
  final Map<String, StpProperties.Profile> profiles = new HashMap<>();
  URI endpoint = stp.address();

  /** Delivers notices, and may do nothing else. */
  AppUser gateway;

  StpOutboundTransactionService payments;
  StpNotificationHandler notifications;
  StpMonitor stpMonitor;
  CreditAccessoryMonitor accessoryMonitor;

  @Override
  StpFunds funds() {
    return new FixtureFunds(jdbc);
  }

  @Override
  void installStp(StaticListableBeanFactory beans) {
    try {
      Path secret = temp.toRealPath().resolve("stp-secret");
      SyntheticStpRuntime.write(secret);
      profiles.putIfAbsent(
          STP_PROFILE,
          new StpProperties.Profile(
              "one",
              Environment.TEST,
              endpoint,
              "SYNTHETIC-ONE",
              Map.of(SyntheticStpProvider.SECRET, secret.toString()),
              Duration.ofSeconds(1),
              Duration.ofSeconds(1),
              Duration.ofMinutes(5),
              null,
              4096));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    beans.addBean("stpProperties", new StpProperties(true, profiles));
    for (int i = 0; i < contracts.size(); i++) beans.addBean("contract" + i, contracts.get(i));
  }

  @BeforeEach
  void customers() {
    for (String tenant : List.of("two", "one")) {
      tenant(tenant);
      jdbc.execute(
          "CREATE TABLE test_hold(id bigserial PRIMARY KEY, savings_id bigint NOT NULL, amount"
              + " numeric(19,6) NOT NULL, reference varchar(100), released boolean NOT NULL DEFAULT"
              + " false)");
    }
    // Deposits are movements, so whoever runs the jobs has to be allowed to record them.
    system =
        user(
            7,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.CREATE_TRANSACTION,
            TreasuryAccess.RECONCILE_TRANSACTION);
    supervisor =
        user(
            8,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAuthorizationInbox.READ_CLIENT,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.CREATE_TRANSACTION,
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.EXECUTE_PROCESSING,
            TreasuryAccess.RECOVER_PROCESSING);
    gateway = user(9, HEAD_OFFICE, ".", TreasuryAccess.RECEIVE_STP);
    connect(stpIntegration);
    enableStp(Map.of());
  }

  /** After another {@link #install}, which builds another integration. */
  void connect(StpIntegrationService integration) {
    payments =
        transactional(
            new StpOutboundTransactionService(
                access, configurations, integration, transactions, funds(), jdbc));
    notifications =
        new StpNotificationHandler(access, configurations, integration, stpEvents, steps, audit);
    stpMonitor = transactional(new StpMonitor(access, inbox, jdbc));
    accessoryMonitor = transactional(new CreditAccessoryMonitor(access, jdbc));
  }

  /** The next cycle of the agent. */
  @Override
  Run agent() {
    pass(Duration.ofMinutes(15));
    return super.agent();
  }

  /** What every customer has, as a deposit or a withdrawal elsewhere would leave it. */
  void balance(String amount) {
    jdbc.update("UPDATE m_savings_account SET account_balance_derived = ?", money(amount));
    remember();
  }

  /** Files are switched off unless a test needs both channels. */
  long enableStp(Map<String, ?> changes) {
    Map<String, Object> all = new LinkedHashMap<>();
    all.put("hostToHost.enabled", false);
    all.putAll(changes);
    return enable(TreasuryFixtures.stp("stp:" + STP_PROFILE, SyntheticStpProvider.CONTRACT, all));
  }

  @AfterEach
  void hangUp() {
    stp.close();
  }

  NewPayment transfer(String key, String amount) {
    return payment(key, amount, "Rent", BENEFICIARY);
  }

  NewPayment payment(String key, String amount, String concept, String beneficiary) {
    return new NewPayment(
        "STP",
        "OUTGOING",
        key,
        "MXN",
        money(amount),
        NORTH_CLIENT,
        null,
        null,
        NORTH_SAVINGS,
        "STP-CUSTOMERS",
        "Synthetic Beneficiary",
        beneficiary,
        "SYN-999",
        concept);
  }

  /** What the institution pays for a credit: a folio, and no account of the customer. */
  NewPayment expense(String key, String folio, String amount) {
    return new NewPayment(
        "CORE",
        "ACCESSORY",
        key,
        "MXN",
        money(amount),
        NORTH_CLIENT,
        NORTH_LOAN,
        folio,
        null,
        "STP-ACCESSORIES",
        "Synthetic Appraiser",
        BENEFICIARY,
        null,
        "Appraisal " + folio);
  }

  TreasuryBatch transfers(String... amounts) {
    List<TreasuryTransaction> all = new ArrayList<>();
    for (String amount : amounts) all.add(payments.create(transfer(key(), amount)));
    return batchOf("STP_PAYMENTS", all);
  }

  TreasuryBatch batchOf(String service, List<TreasuryTransaction> all) {
    return batches.create(
        new NewBatch(service, key(), all.stream().map(TreasuryTransaction::id).toList()));
  }

  TreasuryBatch signed(String... amounts) {
    var batch = transfers(amounts);
    sign(batch);
    return batch;
  }

  /** The latest order of a line. */
  String tracking(TreasuryBatch batch, int line) {
    return jdbc.queryForObject(
        "SELECT o.tracking_reference FROM m_treasury_stp_order o JOIN m_treasury_batch_item i ON"
            + " i.batch_id = o.batch_id AND i.transaction_id = o.transaction_id WHERE o.batch_id ="
            + " ? AND i.line_number = ?",
        String.class,
        batch.id(),
        line + 1);
  }

  Detail detail(TreasuryBatch batch, int line) {
    var previous = security.authenticatedUser();
    as(supervisor);
    var detail = stpMonitor.movement(batches.items(batch.id()).get(line).transactionId());
    as(previous);
    return detail;
  }

  String line(TreasuryBatch batch, int line) {
    var detail = detail(batch, line);
    return detail.movement().transaction().processingStatus()
        + "/"
        + detail.movement().orderStatus()
        + "/"
        + detail.movement().providerStatus();
  }

  /** Amounts that are still reserved on the customer's account. */
  BigDecimal held() {
    return jdbc.queryForObject(
        "SELECT COALESCE(SUM(amount), 0) FROM test_hold WHERE NOT released", BigDecimal.class);
  }

  static Map<String, Object> event(String kind, String id, String tracking, String status) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("kind", kind);
    event.put("id", id);
    event.put("tracking", tracking);
    event.put("status", status);
    return event;
  }

  static Map<String, Object> deposit(String id, String tracking, String amount, String to) {
    var event = event("DEPOSIT", id, tracking, "SYN-PAID");
    event.put("reference", "SYN-IN-" + id);
    event.put("amount", new BigDecimal(amount));
    event.put("currency", "MXN");
    event.put("at", "2026-12-23T16:00:00Z");
    event.put(
        "from",
        Map.of("account", BENEFICIARY, "name", "Synthetic Sender", "institution", "SYN-999"));
    event.put("to", Map.of("account", to, "name", "Synthetic Receiver"));
    event.put("concept", "Payment");
    return event;
  }

  @SafeVarargs
  final Receipt notice(Map<String, Object>... events) {
    byte[] body = body(events);
    return deliver(body, stp.sign(body));
  }

  @SafeVarargs
  static byte[] body(Map<String, Object>... events) {
    return new Gson().toJson(Map.of("events", List.of(events))).getBytes(StandardCharsets.UTF_8);
  }

  Receipt deliver(byte[] body, String signature) {
    var previous = security.authenticatedUser();
    as(gateway);
    try {
      return notifications.receive(
          signature == null ? Map.of() : Map.of(SyntheticStpServer.SIGNATURE, signature),
          new ByteArrayInputStream(body));
    } finally {
      as(previous);
    }
  }

  /** Kind, code and state of every issue. */
  List<String> problems() {
    return issues().stream().map(i -> i.kind() + ":" + i.errorCode() + ":" + i.status()).toList();
  }
}
