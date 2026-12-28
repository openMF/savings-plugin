/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.CreditAccessoryReferenceGenerator.NewAccessory;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Two disposable tenant databases per test, cloned from one migrated template and set to the
 * platform's REPEATABLE READ isolation. The native tables are minimal fixtures with the pinned
 * Fineract column names; the native HTTP suites apply the same migration to the real schema. All
 * people, accounts and amounts are synthetic.
 */
abstract class TreasuryDatabaseSupport {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 23);
  private static final String PARTS = "db/changelog/tenant/module/savings/parts/";
  static final String DOMAIN = PARTS + "127-treasury-domain.xml";
  static final String EXCHANGE = PARTS + "128-banorte-h2h-exchange.xml";
  static final String LIMITS = PARTS + "129-treasury-limit-evaluation.xml";
  static final String PROCESSING = PARTS + "130-treasury-processing.xml";
  static final String STP = PARTS + "132-treasury-stp.xml";
  static final String ENTRIES = PARTS + "133-banorte-statement-entry.xml";
  static final String RECONCILIATION = PARTS + "133-treasury-reconciliation.xml";
  static final long HEAD_OFFICE = 1, NORTH = 2, SOUTH = 3;
  static final long NORTH_CLIENT = 10, SOUTH_CLIENT = 11;
  static final long NORTH_LOAN = 100, SOUTH_LOAN = 101, DOLLAR_LOAN = 102;
  static final long NORTH_SAVINGS = 20, SOUTH_SAVINGS = 21;
  private static final AtomicInteger DATABASES = new AtomicInteger();

  private static PostgreSQLContainer<?> postgres;
  private static DriverManagerDataSource admin;

  private final ThreadLocal<AppUser> user = new ThreadLocal<>();
  private final AtomicInteger keys = new AtomicInteger();
  Map<String, DataSource> sources;
  JdbcTemplate jdbc;
  TransactionTemplate transaction;
  PlatformSecurityContext security;

  AppUser maker, checker, director, operator, north, south;

  TreasuryAuditTrail audit;
  TreasuryConfigurationService configurations;
  JdbcCreditAccessoryReferences accessories;
  JdbcTreasuryTransactionStore transactions;
  JdbcTreasuryBatchStore batches;
  TreasuryAuthorizationService authorizations;
  TreasuryAuthorizationInbox inbox;
  AuthorizedTreasuryBatches exchange;
  JdbcTreasuryFileStore files;
  TreasuryAccess access;
  private TransactionInterceptor interceptor;

  @BeforeAll
  static void template() throws Exception {
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is required for the disposable PostgreSQL tenant databases.");
    postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    postgres.start();
    admin =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    var template = database("treasury_template", "template1");
    nativeSchema(new JdbcTemplate(template));
    migrate(template);
  }

  static DataSource database(String name, String template) {
    var sql = new JdbcTemplate(admin);
    sql.execute("CREATE DATABASE " + name + " TEMPLATE " + template);
    sql.execute(
        "ALTER DATABASE " + name + " SET default_transaction_isolation TO 'repeatable read'");
    String base = admin.getUrl().substring(0, admin.getUrl().lastIndexOf('/') + 1);
    return new DriverManagerDataSource(base + name, admin.getUsername(), admin.getPassword());
  }

  static String databaseName(String label) {
    return "treasury_" + label + "_" + DATABASES.incrementAndGet();
  }

  static void nativeSchema(JdbcTemplate sql) {
    sql.execute(
        "CREATE TABLE m_appuser(id bigint PRIMARY KEY, username varchar(100), firstname"
            + " varchar(100), lastname varchar(100))");
    sql.execute(
        "CREATE TABLE m_office(id bigint PRIMARY KEY, hierarchy varchar(50), name varchar(50))");
    sql.execute(
        "CREATE TABLE m_client(id bigint PRIMARY KEY, office_id bigint NOT NULL REFERENCES"
            + " m_office(id), status_enum int NOT NULL DEFAULT 300)");
    sql.execute(
        "CREATE TABLE m_savings_account(id bigint PRIMARY KEY, account_no varchar(20) NOT NULL,"
            + " external_id varchar(100), client_id bigint REFERENCES m_client(id), group_id"
            + " bigint, currency_code varchar(3) NOT NULL, status_enum smallint NOT NULL DEFAULT"
            + " 300, account_balance_derived numeric(19,6) NOT NULL DEFAULT 0)");
    sql.execute(
        "CREATE TABLE m_loan(id bigint PRIMARY KEY, client_id bigint REFERENCES m_client(id),"
            + " currency_code varchar(3), total_outstanding_derived numeric(19,6))");
    sql.execute(
        "CREATE TABLE m_currency(id bigserial PRIMARY KEY, code varchar(3) NOT NULL UNIQUE)");
    sql.execute(
        "CREATE TABLE m_organisation_currency(id bigserial PRIMARY KEY, code varchar(3) NOT NULL,"
            + " decimal_places smallint NOT NULL)");
    sql.execute(
        "CREATE TABLE m_permission(id bigserial PRIMARY KEY, grouping varchar(45), code"
            + " varchar(100) UNIQUE, entity_name varchar(100), action_name varchar(100),"
            + " can_maker_checker boolean NOT NULL)");
    sql.execute(
        "CREATE TABLE m_role_permission(role_id bigint, permission_id bigint NOT NULL REFERENCES"
            + " m_permission(id))");
    sql.execute(
        "CREATE TABLE acc_gl_journal_entry(id bigint PRIMARY KEY, amount numeric(19,6),"
            + " transaction_id varchar(50))");
    sql.execute(
        "INSERT INTO m_appuser VALUES (1, 'maker', 'Mia', 'Maker'), (2, 'checker', 'Carl',"
            + " 'Checker'), (3, 'director', 'Dora', 'Director'), (4, 'operator', 'Omar',"
            + " 'Operator'), (5, 'north', 'Nora', 'North'), (6, 'south', NULL, NULL), (7,"
            + " 'system', 'system', 'system'), (8, 'supervisor', 'Sue', 'Supervisor'), (9,"
            + " 'gateway', 'Gil', 'Gateway')");
    sql.execute(
        "CREATE TABLE job(id bigserial PRIMARY KEY, name varchar(100), display_name varchar(100),"
            + " short_name varchar(8) UNIQUE, cron_expression varchar(20), node_id int, create_time"
            + " timestamp, next_run_time timestamp, is_active boolean, currently_running boolean,"
            + " updates_allowed boolean, is_misfired boolean, is_mismatched_job boolean)");
    sql.execute("CREATE TABLE scheduler_detail(id smallserial PRIMARY KEY, is_suspended boolean)");
    sql.execute("INSERT INTO scheduler_detail(is_suspended) VALUES (false)");
    sql.execute(
        "INSERT INTO m_office VALUES (1, '.', 'Head'), (2, '.2.', 'North'), (3, '.3.', 'South')");
    sql.execute("INSERT INTO m_client VALUES (10, 2), (11, 3)");
    sql.execute(
        "INSERT INTO m_savings_account VALUES (20, '000000020', '999180000000000206', 10, NULL,"
            + " 'MXN', 300, 1000), (21, '000000021', '999180000000000219', 11, NULL, 'MXN', 300,"
            + " 1000)");
    sql.execute(
        "INSERT INTO m_loan VALUES (100, 10, 'MXN', 5000), (101, 11, 'MXN', 6000.123456),"
            + " (102, 10, 'USD', 700)");
    sql.execute("INSERT INTO m_currency(code) VALUES ('MXN'), ('USD'), ('EUR')");
    sql.execute(
        "INSERT INTO m_organisation_currency(code, decimal_places) VALUES ('MXN', 2), ('USD', 2)");
    sql.execute(
        "INSERT INTO m_permission(grouping, code, entity_name, action_name, can_maker_checker)"
            + " VALUES ('portfolio', 'READ_LOAN', 'LOAN', 'READ', false)");
    sql.execute("INSERT INTO m_role_permission VALUES (1, 1)");
    sql.execute("INSERT INTO acc_gl_journal_entry VALUES (1, 1234.560000, 'L1')");
  }

  static void migrate(DataSource source) throws Exception {
    for (String changelog :
        List.of(DOMAIN, EXCHANGE, LIMITS, PROCESSING, STP, ENTRIES, RECONCILIATION))
      withLiquibase(
          source, changelog, liquibase -> liquibase.update(new Contexts(), new LabelExpression()));
  }

  interface Migration {
    void run(Liquibase liquibase) throws Exception;
  }

  static void withLiquibase(DataSource source, String changelog, Migration migration)
      throws Exception {
    try (var connection = source.getConnection()) {
      var database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var liquibase = new Liquibase(changelog, new ClassLoaderResourceAccessor(), database)) {
        migration.run(liquibase);
      }
    }
  }

  @BeforeEach
  void services() {
    sources =
        Map.of(
            "one", database(databaseName("one"), "treasury_template"),
            "two", database(databaseName("two"), "treasury_template"));
    var routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            return ThreadLocalContextUtil.getTenant().getTenantIdentifier();
          }
        };
    routing.setTargetDataSources(new HashMap<>(sources));
    routing.setLenientFallback(false);
    routing.afterPropertiesSet();
    jdbc = new JdbcTemplate(routing);

    security = mock(PlatformSecurityContext.class);
    when(security.authenticatedUser()).thenAnswer(call -> user.get());
    maker =
        user(
            1,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.CREATE_TRANSACTION,
            TreasuryAccess.CLASSIFY_TRANSACTION,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.UPDATE_CONFIGURATION);
    // Holds every signing permission, so that only segregation of duties can stop it.
    checker =
        user(
            2,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.CREATE_TRANSACTION,
            TreasuryAccess.CREATE_BATCH,
            TreasuryAccess.APPROVE_BATCH,
            TreasuryAccess.APPROVE_EXCEPTION,
            TreasuryAccess.UPDATE_CONFIGURATION,
            TreasuryAccess.APPROVE_CONFIGURATION);
    director = user(3, HEAD_OFFICE, ".", TreasuryAccess.READ, TreasuryAccess.APPROVE_EXCEPTION);
    operator =
        user(
            4,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.PROCESS_BATCH,
            TreasuryAccess.RECONCILE_TRANSACTION);
    String[] everything = {
      TreasuryAccess.READ,
      TreasuryAccess.CREATE_TRANSACTION,
      TreasuryAccess.CLASSIFY_TRANSACTION,
      TreasuryAccess.RECONCILE_TRANSACTION,
      TreasuryAccess.CREATE_BATCH,
      TreasuryAccess.APPROVE_BATCH,
      TreasuryAccess.APPROVE_EXCEPTION,
      TreasuryAccess.PROCESS_BATCH
    };
    north = user(5, NORTH, ".2.", everything);
    south = user(6, SOUTH, ".3.", everything);

    var manager = new DataSourceTransactionManager(routing);
    transaction = new TransactionTemplate(manager);
    interceptor = new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource());
    access = new TreasuryAccess(security, jdbc);
    var references = new TreasuryReferences(jdbc);
    var limits = new TreasuryLimits(new LimitTreasuryAuthorizationPolicy(), jdbc);
    audit = proxy(new TreasuryAuditTrail(access, jdbc), interceptor);
    configurations = proxy(new TreasuryConfigurationService(access, audit, jdbc), interceptor);
    accessories =
        proxy(
            new JdbcCreditAccessoryReferences(access, configurations, references, audit, jdbc),
            interceptor);
    transactions =
        proxy(
            new JdbcTreasuryTransactionStore(
                access,
                configurations,
                new RuleBasedTreasuryTransactionClassifier(),
                accessories,
                references,
                audit,
                jdbc),
            interceptor);
    batches =
        proxy(
            new JdbcTreasuryBatchStore(access, configurations, references, audit, jdbc),
            interceptor);
    authorizations =
        proxy(
            new TreasuryAuthorizationService(access, configurations, limits, batches, audit, jdbc),
            interceptor);
    inbox =
        proxy(
            new TreasuryAuthorizationInbox(
                access, configurations, authorizations, batches, limits, audit, jdbc),
            interceptor);
    files =
        proxy(new JdbcTreasuryFileStore(access, configurations, batches, audit, jdbc), interceptor);
    exchange =
        proxy(
            new AuthorizedTreasuryBatches(access, configurations, batches, files, limits, jdbc),
            interceptor);
    tenant("one");
    as(maker);
  }

  /** Gives a service the transactions that its annotations ask for. */
  <T> T transactional(T target) {
    return proxy(target, interceptor);
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(T target, TransactionInterceptor interceptor) {
    var factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(interceptor);
    return (T) factory.getProxy();
  }

  static AppUser user(long id, long officeId, String hierarchy, String... permissions) {
    var office = mock(Office.class);
    when(office.getId()).thenReturn(officeId);
    when(office.getHierarchy()).thenReturn(hierarchy);
    var user = mock(AppUser.class);
    when(user.getId()).thenReturn(id);
    when(user.getOffice()).thenReturn(office);
    doThrow(new NoAuthorizationException("denied")).when(user).validateHasPermissionTo(anyString());
    for (String permission : permissions)
      doNothing().when(user).validateHasPermissionTo(permission);
    return user;
  }

  void as(AppUser actor) {
    user.set(actor);
  }

  static void tenant(String name) {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(name);
    when(tenant.getTimezoneId()).thenReturn(TreasuryFixtures.TIMEZONE);
    ThreadLocalContextUtil.setTenant(tenant);
    businessDate(TODAY);
  }

  static void businessDate(LocalDate date) {
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, date)));
  }

  /** Installations differ in their isolation level, so the first tenant can be set to either. */
  void isolation(String level) {
    String name = jdbc.queryForObject("SELECT current_database()", String.class);
    jdbc.execute(
        "ALTER DATABASE " + name + " SET default_transaction_isolation TO '" + level + "'");
    assertEquals(level, jdbc.queryForObject("SHOW transaction_isolation", String.class));
  }

  /** Puts a configuration in force through the proposal and approval of two users. */
  long configure(Map<String, ?> changes) {
    var previous = user.get();
    long base = configurations.active().map(version -> version.version()).orElse(0L);
    as(maker);
    var proposal = configurations.propose(base, TreasuryFixtures.json(changes));
    as(checker);
    configurations.decide(proposal.version(), true, null);
    as(previous);
    return proposal.version();
  }

  String key() {
    return "KEY-" + keys.incrementAndGet();
  }

  static BigDecimal money(String value) {
    return new BigDecimal(value);
  }

  NewTransaction withdrawal(String key, String amount) {
    return customer(key, amount, "MXN", "BANORTE-CUSTOMERS");
  }

  NewTransaction customer(String key, String amount, String currency, String account) {
    return new NewTransaction(
        "CORE",
        "WITHDRAWAL",
        key,
        NORTH,
        TODAY,
        TreasuryDirection.OUTGOING,
        TreasuryChannel.BANORTE,
        TreasuryExecutionMode.HOST_TO_HOST,
        currency,
        money(amount),
        NORTH_CLIENT,
        null,
        null,
        account,
        "BENEFICIARY-NORTH-1",
        null);
  }

  NewTransaction entity(String system, String category, String amount) {
    return new NewTransaction(
        system,
        category,
        key(),
        HEAD_OFFICE,
        TODAY,
        TreasuryDirection.OUTGOING,
        TreasuryChannel.BANORTE,
        TreasuryExecutionMode.HOST_TO_HOST,
        "MXN",
        money(amount),
        null,
        null,
        null,
        "BANORTE-OPERATING",
        "SUPPLIER-1",
        null);
  }

  NewTransaction incoming(String system, String category, TreasuryChannel channel, String bank) {
    return new NewTransaction(
        system,
        category,
        key(),
        NORTH,
        TODAY,
        TreasuryDirection.INCOMING,
        channel,
        TreasuryExecutionMode.EXTERNAL,
        "MXN",
        money("50.25"),
        NORTH_CLIENT,
        null,
        null,
        null,
        "BANORTE-CUSTOMERS",
        bank);
  }

  static NewAccessory accessory(String key, String amount) {
    return new NewAccessory(
        NORTH_CLIENT,
        NORTH_LOAN,
        CreditAccessoryReference.Type.APPRAISAL,
        "MXN",
        money(amount),
        key);
  }

  NewTransaction accessoryPayment(String folio, String amount) {
    return new NewTransaction(
        "CORE",
        "ACCESSORY",
        key(),
        NORTH,
        TODAY,
        TreasuryDirection.OUTGOING,
        TreasuryChannel.BANORTE,
        TreasuryExecutionMode.HOST_TO_HOST,
        "MXN",
        money(amount),
        NORTH_CLIENT,
        NORTH_LOAN,
        folio,
        "BANORTE-OPERATING",
        "SUPPLIER-APPRAISER",
        null);
  }

  /** A draft of customer withdrawals, recorded and batched by the maker. */
  TreasuryBatch draft(String... amounts) {
    var previous = user.get();
    as(maker);
    List<Long> ids = new ArrayList<>();
    for (String amount : amounts) ids.add(transactions.record(withdrawal(key(), amount)).id());
    var batch = batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), ids));
    as(previous);
    return batch;
  }

  /** A batch signed by a maker and an independent checker. */
  TreasuryBatch authorized(String... amounts) {
    var previous = user.get();
    var batch = draft(amounts);
    as(maker);
    authorizations.submit(batch.id(), batch.version());
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, null);
    batch = batches.find(batch.id());
    as(previous);
    return batch;
  }

  TreasuryTransaction transactionOf(TreasuryBatch batch, int line) {
    return transactions.find(batches.items(batch.id()).get(line).transactionId());
  }

  List<String> trail(TreasuryAuditEvent.Resource resource, long id) {
    return audit.history(resource, id, 0, 200).stream()
        .map(
            e ->
                e.type()
                    + (e.dimension() == null
                        ? ""
                        : ":" + e.dimension() + ":" + e.fromStatus() + ">" + e.toStatus()))
        .toList();
  }

  static void refused(String code, Executable action) {
    var failure = assertThrows(GeneralPlatformDomainRuleException.class, action);
    assertEquals("error.msg.treasury." + code, failure.getGlobalisationMessageCode());
  }

  static void invalid(String field, Executable action) {
    var failure = assertThrows(PlatformApiDataValidationException.class, action);
    assertEquals(field, failure.getErrors().getFirst().getParameterName());
  }

  static void denied(Executable action) {
    assertThrows(NoAuthorizationException.class, action);
  }

  /** Runs the same number of calls at the same moment and returns every result or failure. */
  <T> List<Object> together(AppUser actor, List<Callable<T>> calls) throws Exception {
    var barrier = new CyclicBarrier(calls.size());
    List<Object> results = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(calls.size())) {
      List<Future<Object>> futures = new ArrayList<>();
      for (var call : calls)
        futures.add(
            pool.submit(
                () -> {
                  tenant("one");
                  as(actor);
                  try {
                    barrier.await(20, TimeUnit.SECONDS);
                    return call.call();
                  } catch (RuntimeException e) {
                    return e;
                  } finally {
                    ThreadLocalContextUtil.reset();
                  }
                }));
      for (var future : futures) results.add(future.get(60, TimeUnit.SECONDS));
    }
    return results;
  }

  static Set<Class<?>> conflicts() {
    return Set.of(
        TreasuryErrors.Conflict.class,
        GeneralPlatformDomainRuleException.class,
        org.springframework.dao.CannotAcquireLockException.class,
        org.springframework.dao.ConcurrencyFailureException.class,
        org.springframework.dao.PessimisticLockingFailureException.class);
  }

  @AfterEach
  void clearTenant() {
    ThreadLocalContextUtil.reset();
    user.remove();
  }

  @AfterAll
  static void stop() {
    if (postgres != null) {
      postgres.stop();
      postgres = null;
    }
  }
}
