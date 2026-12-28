/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.BANK;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.INSTITUTION;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.PASSPHRASE;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.banorte.H2hProperties.Profile;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.H2hProperties.Response;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.file.H2hFileStore;
import org.apache.fineract.treasury.banorte.file.InboundFileService;
import org.apache.fineract.treasury.banorte.file.OutboundFileService;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.layout.OutboundLayout;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.transport.DropFolderTransport;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.provider.TreasurySettlementRule;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Issue;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingMonitor.Filter;
import org.apache.fineract.treasury.stp.StpProperties;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The jobs with the real file exchange: disposable folders, synthetic keys, invented layouts, and a
 * clock that tests set. No bank is contacted.
 */
abstract class TreasuryProcessingSupport extends TreasuryDatabaseSupport {
  static final String PROFILE = "banorte-one";
  static final Filter ALL = new Filter(null, null, null, null, null, 0, 200, null, "ASC");
  private static final ZoneId ZONE = ZoneId.of(TreasuryFixtures.TIMEZONE);

  /** The server disappears: nothing after this point runs, not even error handling. */
  static final class ServerStopped extends Error {}

  static final class SetClock extends Clock {
    private volatile Instant now = at(TODAY, "09:00");

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  /** The folders of the exchange, with something that happens around the moment of publishing. */
  static final class ScriptedTransport implements ExchangeTransport {
    private final ExchangeTransport folders =
        new DropFolderTransport(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(5)));
    volatile Runnable beforePublishing = () -> {};
    volatile Runnable afterPublishing = () -> {};

    @Override
    public Presence publish(H2hProfile profile, String fileName, String sha256) {
      beforePublishing.run();
      var presence = folders.publish(profile, fileName, sha256);
      afterPublishing.run();
      return presence;
    }

    @Override
    public Presence locate(H2hProfile profile, String fileName, String sha256) {
      return folders.locate(profile, fileName, sha256);
    }

    @Override
    public List<Arrival> arrivals(H2hProfile profile) {
      return folders.arrivals(profile);
    }

    @Override
    public Optional<byte[]> read(H2hProfile profile, String fileName) {
      return folders.read(profile, fileName);
    }

    @Override
    public void remove(H2hProfile profile, String fileName, String sha256) {
      folders.remove(profile, fileName, sha256);
    }

    @Override
    public String isolate(H2hProfile profile, String fileName) {
      return folders.isolate(profile, fileName);
    }
  }

  @TempDir Path temp;
  Path root;
  final SetClock clock = new SetClock();
  final ScriptedTransport transport = new ScriptedTransport();
  final List<OutboundLayout> layouts =
      new ArrayList<>(
          List.of(
              new SyntheticLayouts.LinePayments("TEST-PP-1"),
              new SyntheticLayouts.EntityPayments("TEST-ENT-1")));

  /** The tenant's system user, with what the scheduled jobs need and no right to sign. */
  AppUser system;

  /** Starts and corrects runs, and has no part in any batch. */
  AppUser supervisor;

  TreasuryProcessingService processing;
  TreasuryProcessingMonitor monitor;
  TreasuryRecovery recovery;
  TreasuryRuns runs;
  StpIntegrationService stpIntegration;
  StpEvents stpEvents;
  TreasuryStatements statements;
  TreasuryReconciliationService reconciliation;
  TreasuryReconciliationMonitor reconciled;
  TreasurySteps steps;
  private H2hProperties.Crypto crypto;
  private String ledger;

  @BeforeEach
  void jobs() throws Exception {
    system =
        user(
            7,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.RECONCILE_TRANSACTION);
    supervisor =
        user(
            8,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.EXECUTE_PROCESSING,
            TreasuryAccess.RECOVER_PROCESSING);
    root = H2hTestSupport.folders(temp);
    var keys = Files.createDirectory(temp.toRealPath().resolve("keys"));
    crypto =
        H2hTestSupport.crypto(
            List.of(H2hTestSupport.bankKey(keys, BANK)),
            List.of(H2hTestSupport.institutionKey(keys, INSTITUTION, PASSPHRASE)));
    install("one", Environment.TEST, new TreasuryProcessingProperties(null, null, 3, null, null));
    enable(Map.of());
    remember();
  }

  /** What no job may change from here on. */
  void remember() {
    ledger = ledger();
  }

  /** Installs the exchange for one tenant, as an administrator would, and the jobs with it. */
  void install(String tenant, Environment environment, TreasuryProcessingProperties settings) {
    var results = new HashMap<ResponseFamily, Response>();
    for (var family : List.of(ResponseFamily.RES, ResponseFamily.RTP))
      results.put(family, new Response(Protection.SIGNED_AND_ENCRYPTED, "TEST-RES-1"));
    // The same bank could send statements that say everything about their entries.
    results.put(
        ResponseFamily.SYM, new Response(Protection.SIGNED_AND_ENCRYPTED, statementLayout()));
    results.put(ResponseFamily.MT942, new Response(Protection.SIGNED_AND_ENCRYPTED, "TEST-ST-1"));
    var profile =
        new Profile(
            tenant,
            environment,
            root.toString(),
            "keys-1",
            Set.of(BankService.PROVEEDORES),
            null,
            Duration.ofSeconds(30),
            3,
            crypto,
            results);
    var properties = new H2hProperties(true, Map.of(PROFILE, profile));
    var h2h = new H2hAccess(security, properties);
    var registry =
        new LayoutRegistry(
            layouts,
            List.of(
                new SyntheticLayouts.LineResults(ResponseFamily.RES, "TEST-RES-1"),
                new SyntheticLayouts.LineResults(ResponseFamily.SYM, "TEST-RES-1"),
                new SyntheticLayouts.Statement(ResponseFamily.SYM, "TEST-ST-1"),
                new SyntheticLayouts.Statement(ResponseFamily.MT942, "TEST-ST-1")));
    var store = new H2hFileStore(jdbc, transaction.getTransactionManager(), clock);
    var beans = new StaticListableBeanFactory();
    beans.addBean("properties", properties);
    beans.addBean(
        "outbound",
        new OutboundFileService(
            h2h,
            () -> exchange,
            registry,
            new PgpFileProtection(),
            new FileVault(),
            transport,
            store));
    beans.addBean(
        "inbound",
        new InboundFileService(
            h2h,
            () -> exchange,
            registry,
            new PgpFileProtection(),
            new FileVault(),
            transport,
            store));
    wire(beans, settings);
  }

  /** A server without the exchange, which is how the plugin is delivered. */
  void uninstall() {
    wire(
        new StaticListableBeanFactory(),
        new TreasuryProcessingProperties(null, null, null, null, null));
  }

  /** Layout of the daily statement. This one leaves out what is needed to match its entries. */
  String statementLayout() {
    return "TEST-RES-1";
  }

  /** Adds the accounting rules, of which the plugin is delivered with none. */
  void installRules(StaticListableBeanFactory beans) {}

  /** Adds the settings and the contract of STP, which this server does not have. */
  void installStp(StaticListableBeanFactory beans) {}

  /** The money of customers, which only STP payments need. */
  StpFunds funds() {
    return null;
  }

  private void wire(StaticListableBeanFactory beans, TreasuryProcessingProperties settings) {
    installStp(beans);
    installRules(beans);
    var connection =
        new TreasuryExchange(
            beans.getBeanProvider(H2hProperties.class),
            beans.getBeanProvider(OutboundFileService.class),
            beans.getBeanProvider(InboundFileService.class));
    steps = new TreasurySteps(transaction.getTransactionManager(), clock);
    runs = new TreasuryRuns(access, steps, settings, jdbc);
    var issues = new TreasuryIssues(steps, settings, jdbc);
    var responses =
        transactional(new TreasuryResponses(steps, settings, runs, issues, batches, jdbc));
    var preparation = new TreasuryDailyPreparation(steps, runs, batches, jdbc);
    var dispatch = new TreasuryDispatch(steps, settings, runs, issues, jdbc);
    stpIntegration =
        new StpIntegrationService(
            beans.getBeanProvider(StpProperties.class), beans.getBeanProvider(StpProvider.class));
    statements = new TreasuryStatements(access, steps, jdbc);
    stpEvents = new StpEvents(steps, statements, jdbc);
    var stpOrders = new StpOrders(steps, jdbc);
    var orders =
        new StpDispatch(
            access,
            steps,
            settings,
            runs,
            dispatch,
            batches,
            new TreasuryLimits(new LimitTreasuryAuthorizationPolicy(), jdbc),
            new TreasuryReferences(jdbc),
            stpOrders,
            stpEvents,
            funds(),
            audit,
            jdbc);
    var statuses =
        transactional(
            new StpTransactionStatusService(
                steps,
                settings,
                runs,
                issues,
                stpEvents,
                stpOrders,
                new StpInboundTransactionService(
                    access,
                    configurations,
                    stpEvents,
                    new StpReferenceResolver(jdbc),
                    transactions),
                batches));
    var settlements =
        new TreasurySettlement(
            access,
            steps,
            settings,
            runs,
            statements,
            transactions,
            batches,
            stpOrders,
            funds(),
            audit,
            beans.getBeanProvider(TreasurySettlementRule.class),
            jdbc);
    var matching =
        new TreasuryReconciliation(access, steps, settings, runs, statements, transactions, audit);
    reconciliation =
        transactional(
            new TreasuryReconciliationService(
                access,
                configurations,
                statements,
                matching,
                settlements,
                transactions,
                batches,
                audit,
                jdbc));
    reconciled =
        transactional(
            new TreasuryReconciliationMonitor(
                access, configurations, statements, settlements, inbox, jdbc));
    processing =
        new TreasuryProcessingService(
            access,
            configurations,
            steps,
            runs,
            connection,
            preparation,
            dispatch,
            responses,
            stpIntegration,
            orders,
            statuses,
            issues,
            matching,
            settlements,
            new TreasuryDayClose(steps, runs, preparation, jdbc));
    monitor =
        transactional(
            new TreasuryProcessingMonitor(
                access, configurations, connection, stpIntegration, steps, jdbc));
    recovery =
        transactional(
            new TreasuryRecovery(
                access, steps, batches, exchange, responses, orders, statuses, audit, jdbc));
  }

  /** The synthetic configuration, naming the installed profile and an entity layout. */
  long enable(Map<String, ?> changes) {
    var all = new LinkedHashMap<String, Object>();
    all.put("hostToHost.transportProfileReference", "banorte-h2h:" + PROFILE);
    all.put("services.3.layoutVersion", "TEST-ENT-1");
    all.putAll(changes);
    return configure(all);
  }

  /** Whatever a test does, no job may touch the general ledger or a loan. */
  @AfterEach
  void nothingWasPosted() {
    if (ledger == null) return;
    tenant("one");
    assertEquals(ledger, ledger());
  }

  private String ledger() {
    return ""
        + jdbc.queryForList("SELECT * FROM acc_gl_journal_entry ORDER BY id")
        + jdbc.queryForList("SELECT id, account_balance_derived FROM m_savings_account ORDER BY id")
        + jdbc.queryForList("SELECT * FROM m_loan ORDER BY id");
  }

  static Instant at(LocalDate date, String time) {
    return date.atTime(LocalTime.parse(time)).atZone(ZONE).toInstant();
  }

  /** Sets the time of the business date. */
  void time(String time) {
    clock.now = at(TreasuryAccess.today(), time);
  }

  void pass(Duration duration) {
    clock.now = clock.now.plus(duration);
  }

  void newDay(LocalDate date) {
    businessDate(date);
    time("09:00");
  }

  /** Makes a movement look as if it had last changed at a time, which the platform clock sets. */
  long ready(long transaction, LocalDate date, String time) {
    jdbc.update(
        "UPDATE m_treasury_transaction SET updated_at = ? WHERE id = ?",
        TreasurySteps.utc(at(date, time)),
        transaction);
    return transaction;
  }

  /** A customer withdrawal that was ready in the morning. */
  long payment(String amount) {
    var previous = security.authenticatedUser();
    as(maker);
    long id = ready(transactions.record(withdrawal(key(), amount)).id(), TODAY, "08:00");
    as(previous);
    return id;
  }

  Run agent() {
    var attempt = attempt(Job.AGENT_CYCLE);
    assertNull(attempt.skipped(), () -> "skipped: " + attempt);
    return attempt.run();
  }

  TreasuryProcessingService.Attempt attempt(Job job) {
    var previous = security.authenticatedUser();
    as(system);
    try {
      return processing.runScheduled(job);
    } finally {
      as(previous);
    }
  }

  void sign(TreasuryBatch batch) {
    var previous = security.authenticatedUser();
    as(maker);
    authorizations.submit(
        batch.id(),
        batches.find(batch.id()).version(),
        batch.transactionCount() > 3 ? "Month end" : null,
        null);
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, "Reviewed");
    as(previous);
  }

  List<TreasuryBatch> all() {
    var previous = security.authenticatedUser();
    as(operator);
    var found = batches.search(new TreasuryBatchStore.Query(null, null, null, 0, 200));
    as(previous);
    return found;
  }

  TreasuryProcessingStatus statusOf(TreasuryBatch batch) {
    return all().stream()
        .filter(b -> b.id() == batch.id())
        .findFirst()
        .orElseThrow()
        .processingStatus();
  }

  /** Stage, result and code of everything a run reported. */
  List<String> outcomes(Run run) {
    var previous = security.authenticatedUser();
    as(operator);
    var outcomes =
        monitor.outcomes(run.id(), 0, 200).getPageItems().stream()
            .map(
                o ->
                    o.stage()
                        + ":"
                        + o.result()
                        + (o.errorCode() == null ? "" : ":" + o.errorCode()))
            .toList();
    as(previous);
    return outcomes;
  }

  List<String> outcomes(Run run, Stage stage) {
    return outcomes(run).stream().filter(o -> o.startsWith(stage + ":")).toList();
  }

  List<Issue> issues() {
    var previous = security.authenticatedUser();
    as(operator);
    var issues = monitor.issues(ALL, null, null).getPageItems();
    as(previous);
    return issues;
  }

  /** Files the bank could read, including any that it already took. */
  List<String> sent() {
    try (Stream<Path> files = Files.list(root.resolve("envio"))) {
      return files.map(f -> f.getFileName().toString()).sorted().toList();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  String fileOf(TreasuryBatch batch) {
    return jdbc.queryForObject(
        "SELECT file_name FROM m_banorte_h2h_file WHERE batch_reference = ?",
        String.class,
        batch.internalReference());
  }

  String reference(TreasuryBatch batch, int line) {
    var previous = security.authenticatedUser();
    as(operator);
    var reference = transactionOf(batch, line).internalReference();
    as(previous);
    return reference;
  }

  /** The bank leaves a signed and encrypted answer. Each line is reference|bank|code|amount. */
  void answer(String name, String answeredFile, String... lines) {
    var text = new StringBuilder(answeredFile == null ? "" : answeredFile).append('\n');
    Arrays.stream(lines).forEach(line -> text.append(line).append('\n'));
    // The bank's side of the same keys.
    var bank = new H2hProfile("bank", bankSide());
    upload(
        name,
        new PgpFileProtection()
            .seal(bank, text.toString().getBytes(StandardCharsets.UTF_8))
            .content());
  }

  void upload(String name, byte[] content) {
    try {
      Files.write(root.resolve("recepcion").resolve(name), content);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private Profile bankSide() {
    try {
      var keys = Files.createDirectories(temp.toRealPath().resolve("bank-keys"));
      return H2hTestSupport.profile(
          root,
          H2hTestSupport.crypto(
              List.of(H2hTestSupport.bankKey(keys, INSTITUTION)),
              List.of(H2hTestSupport.institutionKey(keys, BANK, null))));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  int count(String from) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
  }
}
