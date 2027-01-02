package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.service.CreditPaymentCashierResolver;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.core.service.tenant.TenantDetailsService;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.teller.data.CashierData;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class TellerAmlPersistenceIntegrationTest {
  @Container
  private static final PostgreSQLContainer<?> DATABASE =
      new PostgreSQLContainer<>("postgres:16-alpine");

  private DataSource routing;
  private JdbcTemplate jdbc;
  private TellerAmlStore store;
  private TellerAmlIntegrations integrations;
  private TellerAmlScreeningService screening;
  private TellerAmlAccess access;
  private AppUser actor;
  private AppUser reviewer;
  private TellerAmlProviderAdapter provider;
  private TellerAmlIntegrations.PartyDirectory directory;
  private TellerAmlIntegrations.NotificationSink sink;
  private TellerAmlIntegrations.SignatureVerifier verifier;

  @BeforeEach
  void setup() throws Exception {
    var db =
        new DriverManagerDataSource(
            DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
    String schemaA = schema(db);
    String schemaB = schema(db);
    var sourceA =
        new DriverManagerDataSource(
            DATABASE.getJdbcUrl() + "&currentSchema=" + schemaA,
            DATABASE.getUsername(),
            DATABASE.getPassword());
    var sourceB =
        new DriverManagerDataSource(
            DATABASE.getJdbcUrl() + "&currentSchema=" + schemaB,
            DATABASE.getUsername(),
            DATABASE.getPassword());
    var tenantRouter =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            return TellerAmlAccess.tenant();
          }
        };
    tenantRouter.setTargetDataSources(Map.of("tenant-a", sourceA, "tenant-b", sourceB));
    tenantRouter.setLenientFallback(false);
    tenantRouter.afterPropertiesSet();
    routing = tenantRouter;
    jdbc = new JdbcTemplate(routing);
    setupTenant("tenant-a");
    initialize(sourceA);
    setupTenant("tenant-b");
    initialize(sourceB);
    setupTenant("tenant-a");

    AppUser teller = mock(AppUser.class);
    Office office = mock(Office.class);
    when(office.getId()).thenReturn(1L);
    when(office.getHierarchy()).thenReturn(".1.");
    when(teller.getId()).thenReturn(3L);
    when(teller.getOffice()).thenReturn(office);
    when(teller.getUsername()).thenReturn("teller-test");
    actor = teller;
    reviewer = mock(AppUser.class);
    when(reviewer.getId()).thenReturn(4L);
    when(reviewer.getOffice()).thenReturn(office);
    when(reviewer.getUsername()).thenReturn("reviewer-test");
    var security = mock(PlatformSecurityContext.class);
    when(security.authenticatedUser()).thenReturn(actor);
    var cashier = mock(CreditPaymentCashierResolver.class);
    when(cashier.resolve(actor))
        .thenReturn(new CashierData().setId(5L).setTellerId(6L).setOfficeId(1L));
    access = new TellerAmlAccess(jdbc, security, cashier);
    store = transactional(new TellerAmlStore(jdbc), TellerAmlStore.class);
    provider = mock(TellerAmlProviderAdapter.class);
    directory = mock(TellerAmlIntegrations.PartyDirectory.class);
    sink = mock(TellerAmlIntegrations.NotificationSink.class);
    verifier = mock(TellerAmlIntegrations.SignatureVerifier.class);
    integrations =
        new TellerAmlIntegrations(
            bean(TellerAmlProviderAdapter.class, provider),
            bean(TellerAmlIntegrations.PartyDirectory.class, directory),
            bean(TellerAmlIntegrations.NotificationSink.class, sink),
            bean(TellerAmlIntegrations.SignatureVerifier.class, verifier));
    screening =
        new TellerAmlScreeningService(access, store, integrations, new TellerAmlDecisionService());
    when(directory.resolve(anyString(), anyLong(), eq(CustomerType.INDIVIDUAL)))
        .thenAnswer(
            invocation -> new RelatedParties(true, Instant.now().plusSeconds(600), Set.of()));
    when(directory.resolve(anyString(), anyLong(), eq(CustomerType.LEGAL_ENTITY)))
        .thenAnswer(
            invocation ->
                new RelatedParties(
                    true,
                    Instant.now().plusSeconds(600),
                    Set.of(new Subject(7, Role.LEGAL_REPRESENTATIVE))));
    when(provider.synchronize(anyString(), anyString()))
        .thenAnswer(
            invocation ->
                new SourceVersion(
                    invocation.getArgument(1), "list-test", Instant.now().plusSeconds(600)));
    when(provider.screen(any())).thenAnswer(invocation -> clear(invocation.getArgument(0)));
    maintenance().refresh();
  }

  @AfterEach
  void cleanup() {
    if (integrations != null) integrations.shutdown();
    ThreadLocalContextUtil.clearTenant();
  }

  @Test
  void screenedDepositsWithdrawalsAndRepaymentsHoldBeforeAnyFinancialOperation() {
    var guard = new TellerAmlTransactionGuard(screening);
    ReflectionTestUtils.setField(guard, "mode", TellerAmlTransactionGuard.Mode.HOLD);
    for (var op : Operation.values()) {
      var transaction = transaction(op, Method.CASH, "300000", 1);
      assertEquals(
          Decision.ALLOW,
          screening.screen(transaction, "native-" + op, actor, "PREVIEW").decision());
      assertThrows(
          org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException
              .class,
          () ->
              new TransactionTemplate(new DataSourceTransactionManager(routing))
                  .executeWithoutResult(
                      status -> {
                        guard.beforePosting(transaction, "native-" + op, actor, "digest");
                        jdbc.update("INSERT INTO synthetic_native_ledger VALUES (1)");
                      }));
    }
    var check = transaction(Operation.CREDIT_PAYMENT, Method.CHECK, "10", 1);
    for (String intent : List.of("check-receipt", "check-clearing")) {
      assertThrows(
          org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException
              .class,
          () -> guard.beforePosting(check, intent, actor, "digest"));
    }
    assertEquals(0, count("synthetic_native_ledger"));
    assertEquals(
        5,
        jdbc.queryForObject(
            """
        SELECT count(*) FROM m_teller_aml_audit WHERE event_type='EXECUTION_HELD'
        """,
            Integer.class));
    assertEquals(1, count("m_teller_aml_escalation"));
    assertEquals(7, count("m_permission"));
  }

  @Test
  void missingRepresentativeAndFailedOrStaleSynchronizationPreventClearance() {
    var entity = transaction(Operation.DEPOSIT, Method.CASH, "500000", 2);
    when(directory.resolve("tenant-a", 2, CustomerType.LEGAL_ENTITY))
        .thenReturn(new RelatedParties(false, Instant.now().plusSeconds(600), Set.of()));
    assertEquals(
        Decision.REVIEW_REQUIRED, screening.screen(entity, "entity", actor, "PREVIEW").decision());
    verify(provider, never()).screen(any());
    when(provider.synchronize("tenant-a", BLOCKED_PERSONS))
        .thenThrow(new IllegalStateException("private detail"));
    maintenance().refresh();
    var status = store.source(BLOCKED_PERSONS);
    assertEquals("ADAPTER_ERROR", status.failure());
    assertNotNull(status.lastSuccess());
    assertFalse(status.isFresh(Instant.now()));
    var deposit = transaction(Operation.DEPOSIT, Method.CASH, "20", 1);
    assertEquals(
        Decision.UNAVAILABLE,
        screening.screen(deposit, "failed-list", actor, "PREVIEW").decision());

    jdbc.update(
        """
        UPDATE m_teller_aml_sync SET attempted_at=attempted_at-interval '1 day',
          success_at=success_at-interval '1 day',expires_at=expires_at-interval '1 day'
        WHERE success_at IS NOT NULL
        """);
    assertFalse(store.source(SAT_69_B).isFresh(Instant.now()));
  }

  @Test
  void materialRepresentativeMatchAndComplianceReviewAreDeliveredOnce() {
    var entity = transaction(Operation.DEPOSIT, Method.CASH, "25", 2);
    var initial = screening.screen(entity, "entity-pending", actor, "PREVIEW");
    assertEquals(Decision.ALLOW, initial.decision());
    doAnswer(
            invocation -> {
              ProviderRequest request = invocation.getArgument(0);
              var clear = clear(request);
              return new ProviderResult(
                  clear.reference(),
                  clear.screenedAt(),
                  clear.expiresAt(),
                  clear.evidence().stream()
                      .map(
                          row ->
                              row.subject().role() == Role.LEGAL_REPRESENTATIVE
                                      && BLOCKED_PERSONS.equals(row.source())
                                  ? new Evidence(
                                      row.subject(), row.source(), row.version(), Match.POSSIBLE)
                                  : row)
                      .toList());
            })
        .when(provider)
        .screen(any());
    var first = screening.screen(entity, "entity-pending", actor, "PREVIEW");
    assertEquals(Decision.REVIEW_REQUIRED, first.decision());
    Status current = screening.current(store.find(initial.correlationId(), "tenant-a", true));
    assertEquals(first.correlationId(), current.correlationId());
    assertEquals(Decision.REVIEW_REQUIRED, current.decision());

    var row = store.find(first.correlationId(), "tenant-a", false);
    var reviews =
        transactional(new TellerAmlReviewService(jdbc, store), TellerAmlReviewService.class);
    assertThrows(
        org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
        () -> reviews.review(row, actor, Review.DENY, "case-ref"));
    reviews.review(row, reviewer, Review.DENY, "case-ref");
    reviews.review(row, reviewer, Review.DENY, "case-ref");
    screening.screen(entity, "entity-pending", actor, "PREVIEW");
    assertEquals(
        Set.of(
            "SCREENING_STATUS_CHANGED",
            "COMPLIANCE_REVIEW_REQUIRED",
            "REVIEW_DISPOSITION_RECORDED"),
        Set.copyOf(jdbc.queryForList("SELECT event_type FROM m_teller_aml_outbox", String.class)));
    assertEquals(3, count("m_teller_aml_outbox"));
    assertEquals(
        1,
        store.events(first.correlationId()).stream()
            .filter(event -> "REVIEW_DENY".equals(event.event()))
            .count());
  }

  @Test
  void timeoutIsAuditedWithoutRawProviderDataOrExecution() {
    doAnswer(
            invocation -> {
              Thread.sleep(10_000);
              return clear(invocation.getArgument(0));
            })
        .when(provider)
        .screen(any());
    var result =
        screening.screen(
            transaction(Operation.DEPOSIT, Method.CASH, "12", 1), "timeout", actor, "PREVIEW");
    assertEquals(Decision.UNAVAILABLE, result.decision());
    assertEquals("TIMEOUT", result.reason());
    assertEquals(1, count("m_teller_aml_outbox"));
    assertEquals(0, count("synthetic_native_ledger"));
  }

  @Test
  void concurrentScreensDeduplicateEscalationsAndOutboxRetriesKeepTheSameEvent() throws Exception {
    var transaction = transaction(Operation.DEPOSIT, Method.CASH, "300000", 1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> screenInTenant(transaction));
      var second = executor.submit(() -> screenInTenant(transaction));
      assertEquals(Decision.ALLOW, first.get().decision());
      assertEquals(Decision.ALLOW, second.get().decision());
    }
    assertEquals(2, count("m_teller_aml_decision"));
    assertEquals(1, count("m_teller_aml_escalation"));
    assertEquals(1, count("m_teller_aml_outbox"));
    var deliveries = new java.util.concurrent.CopyOnWriteArrayList<String>();
    AtomicInteger attempts = new AtomicInteger();
    doAnswer(
            invocation -> {
              Notification notification = invocation.getArgument(0);
              assertNull(notification.nativeTransactionId());
              deliveries.add(notification.id());
              if (attempts.getAndIncrement() == 0)
                throw new IllegalStateException("synthetic failure");
              return null;
            })
        .when(sink)
        .deliver(any());
    maintenance().deliver();
    assertEquals("ADAPTER_ERROR", maintenance().deliveries(true).getFirst().failure());
    jdbc.update("UPDATE m_teller_aml_outbox SET next_attempt_at=CURRENT_TIMESTAMP");
    maintenance().deliver();
    maintenance().deliver();
    assertEquals(2, attempts.get());
    assertEquals(deliveries.get(0), deliveries.get(1));
    assertTrue(maintenance().deliveries(true).isEmpty());
    assertNotNull(maintenance().deliveries(false).getFirst().deliveredAt());
  }

  private void assertPermissionDenial(
      String permission, String code, org.junit.jupiter.api.function.Executable action) {
    doThrow(new NoAuthorizationException("denied")).when(actor).validateHasPermissionTo(permission);
    var error = assertThrows(GeneralPlatformDomainRuleException.class, action);
    assertEquals("error.msg.base.teller.aml." + code, error.getGlobalisationMessageCode());
    doNothing().when(actor).validateHasPermissionTo(permission);
  }

  @Test
  void permissionAndTenantChecksAndVerifiedSignatureAreIndependentOfScreening() {
    var transaction = transaction(Operation.DEPOSIT, Method.CASH, "300000", 1);
    assertPermissionDenial(
        "CREATE_BASE_TELLER_AML",
        "permission.screening",
        () -> access.user("CREATE_BASE_TELLER_AML"));
    assertPermissionDenial(
        "CREATE_BASE_TELLER_DEPOSIT",
        "permission.operation.plugin",
        () -> screening.screen(transaction, "forbidden", actor, "PREVIEW"));
    assertPermissionDenial(
        "DEPOSIT_SAVINGSACCOUNT",
        "permission.operation.native",
        () -> screening.screen(transaction, "forbidden", actor, "PREVIEW"));
    assertEquals(0, count("m_teller_aml_decision"));
    var wrongOwner =
        new Transaction(
            Operation.DEPOSIT,
            2L,
            9L,
            Method.CASH,
            1L,
            transaction.amount(),
            "MXN",
            transaction.transactionDate());
    assertThrows(
        TellerAmlAccess.NotFound.class,
        () -> screening.screen(wrongOwner, "forbidden", actor, "PREVIEW"));
    Status status = screenInTenant(transaction);
    setupTenant("tenant-a");
    var record = store.find(status.correlationId(), "tenant-a", false);
    var forms =
        transactional(
            new TellerAmlEscalationService(jdbc, store, integrations),
            TellerAmlEscalationService.class);
    assertThrows(
        org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
        () -> forms.issue(record, actor));
    var issued = forms.issue(record, reviewer);
    assertArrayEquals(forms.pdf(record), forms.pdf(record));
    assertFalse(issued.verified());
    when(verifier.verify(any()))
        .thenAnswer(
            invocation -> {
              SignatureRequest request = invocation.getArgument(0);
              return new VerifiedSignature(
                  request.evidenceReference(), request.documentSha256(), 4, Instant.now());
            });
    assertTrue(forms.verify(record, reviewer, "signed-evidence-test").verified());
    setupTenant("tenant-b");
    assertThrows(
        TellerAmlAccess.NotFound.class,
        () -> store.find(status.correlationId(), "tenant-b", false));
    assertEquals(0, count("m_teller_aml_decision"));
  }

  private Status screenInTenant(Transaction transaction) {
    setupTenant("tenant-a");
    try {
      return screening.screen(transaction, "same-intent", actor, "PREVIEW");
    } finally {
      ThreadLocalContextUtil.clearTenant();
    }
  }

  private TellerAmlMaintenance maintenance() {
    return new TellerAmlMaintenance(jdbc, store, integrations, mock(TenantDetailsService.class));
  }

  private static Transaction transaction(
      Operation operation, Method method, String amount, long client) {
    return new Transaction(
        operation,
        client,
        client == 1 ? 9L : 10L,
        method,
        method == Method.CASH ? 1L : 2L,
        new java.math.BigDecimal(amount),
        "MXN",
        LocalDate.of(2026, 11, 1));
  }

  private static ProviderResult clear(ProviderRequest request) {
    return new ProviderResult(
        "provider-test-ref",
        Instant.now(),
        Instant.now().plusSeconds(90),
        request.subjects().stream()
            .flatMap(
                subject ->
                    request.sourceVersions().values().stream()
                        .map(
                            source ->
                                new Evidence(
                                    subject, source.source(), source.version(), Match.CLEAR)))
            .toList());
  }

  private int count(String table) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  private static String schema(DataSource admin) {
    String schema = "aml_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    return schema;
  }

  private static void setupTenant(String id) {
    ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, id, id, "UTC", null));
    ThreadLocalContextUtil.setBusinessDates(
        new java.util.HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 11, 1))));
  }

  private void initialize(DataSource source) throws Exception {
    jdbc.execute("CREATE TABLE m_appuser(id bigint PRIMARY KEY,username varchar(64) NOT NULL)");
    jdbc.execute("CREATE TABLE m_payment_type(id bigint PRIMARY KEY,is_cash_payment boolean)");
    jdbc.execute(
        "CREATE TABLE m_permission(id bigserial PRIMARY KEY,grouping varchar(100),code varchar(100) UNIQUE,entity_name varchar(100),action_name varchar(100),can_maker_checker boolean)");
    jdbc.execute("CREATE TABLE m_office(id bigint PRIMARY KEY,hierarchy varchar(64))");
    jdbc.execute(
        "CREATE TABLE m_client(id bigint PRIMARY KEY,office_id bigint,legal_form_enum integer,status_enum integer)");
    jdbc.execute(
        "CREATE TABLE m_savings_account(id bigint PRIMARY KEY,client_id bigint,currency_code varchar(3),status_enum integer,deposit_type_enum integer)");
    jdbc.execute(
        "CREATE TABLE m_loan(id bigint PRIMARY KEY,client_id bigint,currency_code varchar(3),loan_status_id integer)");
    jdbc.execute("CREATE TABLE synthetic_native_ledger(id bigint PRIMARY KEY)");
    jdbc.update("INSERT INTO m_appuser VALUES (3,'teller-test'),(4,'reviewer-test')");
    jdbc.update("INSERT INTO m_office VALUES (1,'.1.')");
    jdbc.update(
        "INSERT INTO m_client VALUES (1,1,1,?),(2,1,2,?)",
        ClientStatus.ACTIVE.getValue(),
        ClientStatus.ACTIVE.getValue());
    int savingsStatus = SavingsAccountStatusType.ACTIVE.getValue();
    int savingsType = DepositAccountType.SAVINGS_DEPOSIT.getValue();
    jdbc.update(
        "INSERT INTO m_savings_account VALUES (9,1,'MXN',?,?),(10,2,'MXN',?,?)",
        savingsStatus,
        savingsType,
        savingsStatus,
        savingsType);
    jdbc.update("INSERT INTO m_loan VALUES (9,1,'MXN',?)", LoanStatus.ACTIVE.getValue());
    jdbc.update("INSERT INTO m_payment_type VALUES (1,true),(2,false)");
    try (var connection = source.getConnection();
        var migrator =
            new Liquibase(
                "db/changelog/tenant/module/savings/parts/106-teller-aml.xml",
                new ClassLoaderResourceAccessor(),
                DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection)))) {
      migrator.update(new Contexts(), new LabelExpression());
      migrator.update(new Contexts(), new LabelExpression());
    }
    jdbc.update(
        """
        INSERT INTO m_teller_aml_policy(version,effective_from,approved_by,approved_at,max_age_seconds,
          allow_alerts,institution,form_version,form_wording)
        VALUES ('test-v1','2026-01-01',4,CURRENT_TIMESTAMP,60,true,'Synthetic Bank','v1','Synthetic instruction.')
        """);
    jdbc.update(
        "INSERT INTO m_teller_aml_policy_source VALUES ('test-v1',?,?),('test-v1',?,?)",
        BLOCKED_PERSONS,
        Decision.BLOCK.name(),
        SAT_69_B,
        Decision.REVIEW_REQUIRED.name());
    jdbc.update("INSERT INTO m_teller_aml_policy_check VALUES ('test-v1',2)");
  }

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> bean(Class<T> type, T instance) {
    var provider = (ObjectProvider<T>) mock(ObjectProvider.class);
    when(provider.getIfUnique()).thenReturn(type.cast(instance));
    return provider;
  }

  private <T> T transactional(T bean, Class<T> type) {
    ProxyFactory factory = new ProxyFactory(bean);
    factory.setProxyTargetClass(true);
    factory.addAdvice(
        new TransactionInterceptor(
            new DataSourceTransactionManager(routing), new AnnotationTransactionAttributeSource()));
    return type.cast(factory.getProxy());
  }
}
