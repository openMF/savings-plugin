/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.foreigncurrency.FxData.BranchStatus;
import org.apache.fineract.baseteller.foreigncurrency.FxData.SessionStatus;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * WEB-1863 publication and teller session activation on real PostgreSQL with the real migrations.
 * Each test owns a schema, which is how this class also shows that tenants stay apart.
 */
class FxPublicationIntegrationTest {
  private static final String PARTS = "db/changelog/tenant/module/savings/parts/";
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 21);
  private static final long ADMIN = 1, CHECKER = 2, TELLER = 3, SECOND_TELLER = 4, LEON_TELLER = 5;
  private static final long HEAD = 1, MATRIZ = 2, LEON = 3, OTHER_REGION = 4;
  private static PostgreSQLContainer<?> container;

  private final List<String> schemas = new ArrayList<>();
  private Tenant tenant;

  @BeforeAll
  static void database() {
    container = new PostgreSQLContainer<>("postgres:15-alpine");
    container.start();
  }

  @AfterAll
  static void shutdown() {
    if (container != null) container.stop();
  }

  @BeforeEach
  void setup() throws Exception {
    businessDate(TODAY);
    tenant = new Tenant();
  }

  @AfterEach
  void cleanup() {
    ThreadLocalContextUtil.reset();
    for (String schema : schemas) admin().execute("DROP SCHEMA " + schema + " CASCADE");
  }

  private static JdbcTemplate admin() {
    return new JdbcTemplate(
        new DriverManagerDataSource(
            container.getJdbcUrl(), container.getUsername(), container.getPassword()));
  }

  private static void businessDate(LocalDate date) {
    ThreadLocalContextUtil.setTenant(
        new FineractPlatformTenant(1L, "web1863", "FX test", "UTC", null));
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, date)));
  }

  private static BigDecimal n(String value) {
    return new BigDecimal(value);
  }

  private static void assertRate(String expected, BigDecimal actual) {
    assertNotNull(actual);
    assertEquals(0, n(expected).compareTo(actual), () -> expected + " but was " + actual);
  }

  private static void refused(String code, Executable action) {
    var e = assertThrows(GeneralPlatformDomainRuleException.class, action);
    assertEquals("error.msg.base.teller.fx." + code, e.getGlobalisationMessageCode());
  }

  private static FxData.BranchInput branch(long office, long version, String buy, String sell) {
    return new FxData.BranchInput(office, version, n(buy), n(sell));
  }

  private static FxData.RateRequest request(String daily, FxData.BranchInput... branches) {
    return new FxData.RateRequest(
        ThreadLocalContextUtil.getBusinessDate().toString(),
        "USD",
        "MXN",
        n(daily),
        List.of(branches),
        null);
  }

  /** The specification fixture for one branch. */
  private static FxData.RateRequest fixture(long office, long version) {
    return request("18.2500", branch(office, version, "-0.4500", "0.3500"));
  }

  private static FxData.RateRequest with(FxData.RateRequest r, String token) {
    return new FxData.RateRequest(
        r.effectiveDate(),
        r.baseCurrency(),
        r.quoteCurrency(),
        r.dailyBaseRate(),
        r.branches(),
        token);
  }

  /** One migrated schema with the services wired as in production; only the login is stubbed. */
  private final class Tenant {
    final JdbcTemplate jdbc;
    final TransactionTemplate tx;
    final FxRateRevisions revisions;
    final FxRateService rates;
    final FxActivatedRateReader reader;
    final FxTellerSessionService sessions;
    final FxRatePublicationService.Handler handler;
    final PlatformSecurityContext security = mock(PlatformSecurityContext.class);
    final ThreadLocal<AppUser> operator = new InheritableThreadLocal<>();

    Tenant() throws Exception {
      String schema = "web1863_" + UUID.randomUUID().toString().replace("-", "");
      admin().execute("CREATE SCHEMA " + schema);
      schemas.add(schema);
      String url = container.getJdbcUrl();
      var ds =
          new DriverManagerDataSource(
              url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
              container.getUsername(),
              container.getPassword());
      jdbc = new JdbcTemplate(ds);
      tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
      nativeTables();
      migrate(ds, "078-create-foreign-currency-drafts.xml");
      // WEB-1264 drafts that exist before the upgrade, one of them for today's USD/MXN rate.
      for (String quote : List.of("EUR", "MXN")) {
        jdbc.update(
            "INSERT INTO m_fx_rate_draft(office_id,effective_date,base_currency,quote_currency,"
                + "daily_base_rate,buy_points,sell_points,version,status,created_by,created_at)"
                + " VALUES(1,?,'USD',?,2.34,1,3,1,'DRAFT',1,CURRENT_TIMESTAMP)",
            TODAY,
            quote);
        jdbc.update(
            "INSERT INTO m_fx_rate_audit(draft_id,operator_id,action,recorded_at)"
                + " SELECT MAX(id),1,'DRAFT_CONFIRMED',CURRENT_TIMESTAMP FROM m_fx_rate_draft");
      }
      migrate(ds, "140-foreign-currency-rate-publication.xml");
      migrate(ds, "140-foreign-currency-rate-publication.xml");
      when(security.authenticatedUser()).thenAnswer(call -> operator.get());
      revisions = new FxRateRevisions(jdbc);
      rates = new FxRateService(security, revisions, new FxBranchActivations(jdbc, revisions));
      reader = new FxActivatedRateReader(jdbc, revisions);
      sessions = new FxTellerSessionService(jdbc);
      handler = new FxRatePublicationService.Handler(security, revisions, jdbc);
      as(ADMIN, true);
    }

    private void nativeTables() {
      for (String sql :
          List.of(
              "CREATE TABLE m_office(id bigint PRIMARY KEY,name varchar(100),hierarchy"
                  + " varchar(100))",
              "INSERT INTO m_office VALUES(1,'Head','.'),(2,'Matriz','.2.'),(3,'Leon','.3.'),"
                  + "(4,'Other region','.4.')",
              "CREATE TABLE m_staff(id bigint PRIMARY KEY,is_active boolean)",
              "INSERT INTO m_staff VALUES(13,true),(14,true),(15,true)",
              "CREATE TABLE m_appuser(id bigint PRIMARY KEY,office_id bigint,staff_id"
                  + " bigint,enabled boolean,is_deleted boolean)",
              "INSERT INTO m_appuser VALUES(1,1,NULL,true,false),(2,1,NULL,true,false),"
                  + "(3,2,13,true,false),(4,2,14,true,false),(5,3,15,true,false)",
              "CREATE TABLE m_tellers(id bigint PRIMARY KEY,office_id bigint,state int,valid_from"
                  + " date,valid_to date)",
              "INSERT INTO m_tellers VALUES(1,2,300,NULL,NULL),(2,3,300,NULL,NULL)",
              "CREATE TABLE m_cashiers(id bigint PRIMARY KEY,staff_id bigint,teller_id"
                  + " bigint,start_date date,end_date date)",
              "INSERT INTO m_cashiers VALUES(1,13,1,'2026-01-01','2027-12-31'),"
                  + "(2,14,1,'2026-01-01',NULL),(3,15,2,'2026-01-01',NULL)",
              "CREATE TABLE m_cashier_reconciliation(cashier_id bigint,business_date date)",
              "CREATE TABLE m_organisation_currency(code varchar(3) PRIMARY KEY,name"
                  + " varchar(100),decimal_places int)",
              "INSERT INTO m_organisation_currency"
                  + " VALUES('USD','Dollar',2),('MXN','Peso',2),('EUR','Euro',2)",
              "CREATE TABLE m_permission(id bigserial PRIMARY KEY,grouping varchar(100),code"
                  + " varchar(100) UNIQUE,entity_name varchar(100),action_name"
                  + " varchar(100),can_maker_checker boolean)",
              "CREATE TABLE m_role(id bigint PRIMARY KEY,name varchar(100))",
              "INSERT INTO m_role VALUES(1,'Super user')",
              "CREATE TABLE m_role_permission(role_id bigint,permission_id bigint)",
              "CREATE TABLE m_portfolio_command_source(id bigint PRIMARY KEY,maker_id bigint)",
              "INSERT INTO m_portfolio_command_source VALUES(77,1)")) jdbc.execute(sql);
    }

    private void migrate(DriverManagerDataSource ds, String file) throws Exception {
      try (var c = ds.getConnection()) {
        var db =
            DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
        new Liquibase(PARTS + file, new ClassLoaderResourceAccessor(), db)
            .update(new Contexts(), new LabelExpression());
      }
    }

    AppUser as(long id, boolean canCreate) {
      var user = user(id, canCreate);
      operator.set(user);
      return user;
    }

    AppUser user(long id, boolean canCreate) {
      var user = mock(AppUser.class);
      var office = mock(Office.class);
      when(office.getHierarchy())
          .thenReturn(
              jdbc.queryForObject(
                  "SELECT o.hierarchy FROM m_appuser u JOIN m_office o ON o.id=u.office_id WHERE"
                      + " u.id=?",
                  String.class,
                  id));
      when(user.getOffice()).thenReturn(office);
      when(user.getId()).thenReturn(id);
      when(user.hasAnyPermission("CREATE_BASE_TELLER_FX_RATE")).thenReturn(canCreate);
      when(user.hasAnyPermission("PUBLISH_BASE_TELLER_FX_RATE")).thenReturn(true);
      return user;
    }

    FxData.RateRequest reviewed(FxData.RateRequest r) {
      return with(r, rates.preview(r).previewToken());
    }

    List<FxData.RateDraft> draft(FxData.RateRequest r) {
      var confirmed = reviewed(r);
      return tx.execute(s -> rates.save(confirmed));
    }

    List<FxData.RateDraft> publish(FxData.RateRequest r) {
      return submit(reviewed(r), null);
    }

    /** Runs the command as Fineract does: in one transaction, with an id only on approval. */
    List<FxData.RateDraft> submit(FxData.RateRequest r, Long approvedCommand) {
      return submit(r, approvedCommand, tx);
    }

    List<FxData.RateDraft> submit(
        FxData.RateRequest r, Long approvedCommand, TransactionTemplate transaction) {
      String json = new Gson().toJson(r);
      var command =
          JsonCommand.fromExistingCommand(
              approvedCommand,
              json,
              JsonParser.parseString(json),
              new FromJsonHelper(),
              "BASE_TELLER_FX_RATE",
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null);
      var result = transaction.execute(s -> handler.processCommand(command));
      return ((List<?>) result.getChanges().get("revisionIds"))
          .stream().map(id -> revisions.find((Long) id, "%")).toList();
    }

    void signIn(long user) {
      tx.executeWithoutResult(s -> sessions.start(user));
    }

    FxData.SessionActivation activation(long user, long office) {
      return reader.activation(user(user, false), office, ThreadLocalContextUtil.getBusinessDate());
    }

    FxData.ActivatedRate rate(long user, long office) {
      return reader.require(user(user, false), office, ThreadLocalContextUtil.getBusinessDate());
    }

    FxData.BranchActivation status(long office) {
      return rates.context().branchActivations().stream()
          .filter(b -> b.officeId() == office)
          .findFirst()
          .orElseThrow();
    }

    long count(String table) {
      return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }
  }

  @Test
  void theUpgradeKeepsExistingDraftsUnpublishedAndUninterpreted() {
    var drafts = tenant.rates.history(HEAD, null, null, null, null);
    assertEquals(2, drafts.size());
    for (var draft : drafts) {
      assertEquals("DRAFT", draft.status());
      assertRate("2.34", draft.dailyBaseRate());
      assertNull(draft.purchaseRate());
      assertNull(draft.saleRate());
      assertNull(draft.publishedBy());
      assertNull(draft.publishedAt());
    }
    assertNull(tenant.revisions.latestPublished(HEAD, TODAY));
    assertEquals(BranchStatus.NO_PUBLISHED_RATE, tenant.status(HEAD).status());
    assertEquals(1, tenant.rates.audit(drafts.getFirst().id()).size());
    // Signing in never turns such a draft into an active rate.
    tenant.jdbc.update("UPDATE m_tellers SET office_id=1 WHERE id=1");
    tenant.signIn(TELLER);
    assertEquals(SessionStatus.NO_PUBLISHED_RATE, tenant.activation(TELLER, HEAD).status());
    refused("rate.not.published", () -> tenant.rate(TELLER, HEAD));
    assertEquals(0, tenant.count("m_fx_session_rate"));
  }

  @Test
  void theSpecificationFixtureIsPublishedExactlyAndAudited() {
    var draft = tenant.draft(fixture(MATRIZ, 0)).getFirst();
    assertEquals("DRAFT", draft.status());
    assertRate("17.8000", draft.purchaseRate());
    assertNull(tenant.revisions.latestPublished(MATRIZ, TODAY));

    var change = tenant.rates.preview(fixture(MATRIZ, 1)).changes().getFirst();
    assertEquals(draft, change.previous());
    assertRate("17.8000", change.purchaseRate());
    assertRate("18.6000", change.saleRate());

    var published = tenant.publish(fixture(MATRIZ, 1)).getFirst();
    assertEquals("PUBLISHED", published.status());
    assertEquals(2, published.version());
    assertRate("18.2500", published.dailyBaseRate());
    assertRate("17.8000", published.purchaseRate());
    assertRate("18.6000", published.saleRate());
    assertEquals(ADMIN, published.publishedBy());
    assertNotNull(published.publishedAt());
    assertEquals(draft.id(), published.previousRevisionId());
    assertEquals(published, tenant.revisions.latestPublished(MATRIZ, TODAY));
    // The reviewed draft stays what it was.
    assertEquals(draft, tenant.rates.retrieve(draft.id()));
    assertEquals(
        List.of("DRAFT_CONFIRMED", "PUBLISHED"),
        tenant.rates.audit(published.id()).stream().map(FxData.RateAudit::action).toList());
    assertEquals(List.of(published), tenant.rates.history(null, null, "PUBLISHED", null, null));
    refused("status.invalid", () -> tenant.rates.history(null, null, "ACTIVE", null, null));

    // A later draft replaces nothing until it is published itself.
    tenant.draft(request("19", branch(MATRIZ, 2, "-1", "1")));
    assertEquals(published, tenant.revisions.latestPublished(MATRIZ, TODAY));
  }

  @Test
  void branchesPublishTogetherWithTheirOwnPointsOrNotAtAll() {
    var bulk =
        request(
            "18.2500",
            branch(LEON, 0, "-0.5000", "0.4000"),
            branch(MATRIZ, 0, "-0.4500", "0.3500"));
    var published = tenant.publish(bulk);
    assertEquals(
        List.of(MATRIZ, LEON), published.stream().map(FxData.RateDraft::officeId).toList());
    assertRate("17.8000", published.getFirst().purchaseRate());
    assertRate("18.6000", published.getFirst().saleRate());
    assertRate("17.7500", published.getLast().purchaseRate());
    assertRate("18.6500", published.getLast().saleRate());

    long before = tenant.count("m_fx_rate_draft");
    // One stale branch, one branch without a valid rate, and a failure on the last audit row.
    refused(
        "version.conflict",
        () ->
            tenant.publish(
                request("18", branch(MATRIZ, 1, "-0.1", "0.1"), branch(LEON, 0, "-0.1", "0.1"))));
    refused(
        "rate.effective.invalid",
        () ->
            tenant.publish(
                request("18", branch(MATRIZ, 1, "-0.1", "0.1"), branch(LEON, 1, "-18", "0.1"))));
    var ready =
        tenant.reviewed(
            request("18", branch(MATRIZ, 1, "-0.1", "0.1"), branch(LEON, 1, "-0.1", "0.1")));
    tenant.jdbc.execute(
        "ALTER TABLE m_fx_rate_audit ADD CONSTRAINT injected CHECK(draft_id<="
            + (before + 1)
            + ")");
    assertThrows(DataIntegrityViolationException.class, () -> tenant.submit(ready, null));
    assertEquals(before, tenant.count("m_fx_rate_draft"));
    assertEquals(before, tenant.count("m_fx_rate_audit"));
  }

  @Test
  void onlyTheExactReviewedValuesCanBePublishedByTheirReviewer() {
    var reviewed = tenant.reviewed(fixture(MATRIZ, 0));
    var token = reviewed.previewToken();
    refused("preview.stale", () -> tenant.submit(fixture(MATRIZ, 0), null));
    refused(
        "preview.stale",
        () ->
            tenant.submit(
                with(request("18.2501", branch(MATRIZ, 0, "-0.45", "0.35")), token), null));
    refused(
        "preview.stale",
        () ->
            tenant.submit(with(request("18.25", branch(MATRIZ, 0, "-0.46", "0.35")), token), null));
    refused(
        "preview.stale",
        () ->
            tenant.submit(
                with(
                    request(
                        "18.25",
                        branch(MATRIZ, 0, "-0.45", "0.35"),
                        branch(LEON, 0, "-0.45", "0.35")),
                    token),
                null));
    tenant.as(CHECKER, true);
    refused("preview.stale", () -> tenant.submit(reviewed, null));
    tenant.as(ADMIN, true);
    // Somebody else's draft arrives between the review and the confirmation.
    tenant.draft(request("20", branch(MATRIZ, 0, "-1", "1")));
    refused("version.conflict", () -> tenant.submit(reviewed, null));
    assertNull(tenant.revisions.latestPublished(MATRIZ, TODAY));
  }

  @Test
  void concurrentPublicationsOfOneRevisionSucceedOnce() throws Exception {
    var bulk =
        tenant.reviewed(
            request("18.25", branch(MATRIZ, 0, "-0.45", "0.35"), branch(LEON, 0, "-0.5", "0.4")));
    var reversed =
        with(
            new FxData.RateRequest(
                bulk.effectiveDate(),
                "USD",
                "MXN",
                bulk.dailyBaseRate(),
                List.of(bulk.branches().getLast(), bulk.branches().getFirst()),
                null),
            bulk.previewToken());
    // Fineract's pool may run REPEATABLE READ, where the second reader keeps an old snapshot.
    var repeatable = new TransactionTemplate(tenant.tx.getTransactionManager());
    repeatable.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    List<Callable<String>> attempts = new ArrayList<>();
    for (var request : List.of(bulk, reversed, bulk, reversed))
      for (var transaction : List.of(tenant.tx, repeatable))
        attempts.add(
            () -> {
              businessDate(TODAY);
              try {
                tenant.submit(request, null, transaction);
                return "PUBLISHED";
              } catch (GeneralPlatformDomainRuleException e) {
                return e.getGlobalisationMessageCode();
              } finally {
                ThreadLocalContextUtil.reset();
              }
            });
    List<String> outcomes = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(attempts.size())) {
      for (var outcome : pool.invokeAll(attempts)) outcomes.add(outcome.get());
    }
    assertEquals(1, outcomes.stream().filter("PUBLISHED"::equals).count(), outcomes::toString);
    assertEquals(
        Set.of("PUBLISHED", "error.msg.base.teller.fx.version.conflict"), Set.copyOf(outcomes));
    assertEquals(4, tenant.count("m_fx_rate_draft"));
    assertEquals(4, tenant.count("m_fx_rate_audit"));
  }

  @Test
  void publishersWithoutCreateReleaseOnlyTheLatestDraftUnchanged() {
    tenant.as(CHECKER, false);
    refused("publication.draft.required", () -> tenant.publish(fixture(MATRIZ, 0)));
    tenant.as(ADMIN, true);
    tenant.draft(fixture(MATRIZ, 0));
    tenant.as(CHECKER, false);
    refused(
        "publication.draft.required",
        () -> tenant.publish(request("18.25", branch(MATRIZ, 1, "-0.45", "0.36"))));
    var published = tenant.publish(fixture(MATRIZ, 1)).getFirst();
    assertEquals(CHECKER, published.publishedBy());
    // Publishing again would need a new draft.
    refused("publication.draft.required", () -> tenant.publish(fixture(MATRIZ, 2)));
  }

  @Test
  void anApprovalPublishesTheMakersReviewAndRecordsBothUsers() {
    var reviewed = tenant.reviewed(fixture(MATRIZ, 0));
    tenant.as(CHECKER, false);
    var published = tenant.submit(reviewed, 77L).getFirst();
    assertEquals(ADMIN, published.createdBy());
    assertEquals(CHECKER, published.publishedBy());
    assertEquals(CHECKER, tenant.rates.audit(published.id()).getFirst().operatorId());
    // A second approval of the same review is stale.
    refused("version.conflict", () -> tenant.submit(reviewed, 77L));
  }

  @Test
  void onlyTheCurrentBusinessDateAndUsdMxnCanBePublished() {
    var today = tenant.reviewed(fixture(MATRIZ, 0));
    businessDate(TODAY.plusDays(1));
    refused("publication.date.unsupported", () -> tenant.submit(today, null));
    refused("publication.date.unsupported", () -> tenant.submit(today, 77L));
    businessDate(TODAY.minusDays(1));
    refused("publication.date.unsupported", () -> tenant.submit(today, null));
    businessDate(TODAY);
    var euro =
        new FxData.RateRequest(
            TODAY.toString(), "USD", "EUR", n("2"), List.of(branch(MATRIZ, 0, "-3", "3")), null);
    // Points of another pair keep having no approved meaning: no rate, and no publication.
    assertNull(tenant.draft(euro).getFirst().purchaseRate());
    refused(
        "publication.pair.unsupported",
        () ->
            tenant.publish(
                new FxData.RateRequest(
                    euro.effectiveDate(),
                    "USD",
                    "EUR",
                    n("2"),
                    List.of(branch(MATRIZ, 1, "-3", "3")),
                    null)));
    assertEquals(0, tenant.rates.history(null, null, "PUBLISHED", null, null).size());
  }

  @Test
  void aBranchOutsideTheOperatorsOfficesIsNeverTouched() {
    tenant.as(TELLER, true); // belongs to Matriz
    refused("branch.forbidden", () -> tenant.publish(fixture(OTHER_REGION, 0)));
    refused(
        "branch.forbidden",
        () ->
            tenant.submit(
                with(
                    request("18", branch(MATRIZ, 0, "-1", "1"), branch(OTHER_REGION, 0, "-1", "1")),
                    "unused"),
                null));
    assertEquals(
        List.of(MATRIZ),
        tenant.rates.context().branchActivations().stream()
            .map(FxData.BranchActivation::officeId)
            .toList());
    assertEquals(0, tenant.rates.history(null, null, "PUBLISHED", null, null).size());
  }

  @Test
  void historyCannotBeRewrittenAndInconsistentRatesCannotBeStored() {
    tenant.publish(fixture(MATRIZ, 0));
    tenant.signIn(TELLER);
    for (String table :
        List.of("m_fx_rate_draft", "m_fx_rate_audit", "m_fx_teller_session", "m_fx_session_rate")) {
      assertTrue(tenant.count(table) > 0, table);
      assertThrows(
          DataIntegrityViolationException.class,
          () -> tenant.jdbc.update("UPDATE " + table + " SET id=id"),
          table);
      assertThrows(
          DataIntegrityViolationException.class,
          () -> tenant.jdbc.update("DELETE FROM " + table),
          table);
    }
    String insert =
        "INSERT INTO m_fx_rate_draft(office_id,effective_date,base_currency,quote_currency,"
            + "daily_base_rate,buy_points,sell_points,version,created_by,created_at,status,"
            + "purchase_rate,sale_rate,published_by,published_at)"
            + " VALUES(2,'2026-12-21','USD',%s,18,-1,1,9,1,CURRENT_TIMESTAMP,%s)";
    for (var invalid :
        List.of(
            Arrays.asList("'MXN'", "'PUBLISHED',18,19,1,CURRENT_TIMESTAMP"),
            Arrays.asList("'MXN'", "'PUBLISHED',NULL,NULL,1,CURRENT_TIMESTAMP"),
            Arrays.asList("'MXN'", "'PUBLISHED',17,19,NULL,NULL"),
            Arrays.asList("'EUR'", "'PUBLISHED',17,19,1,CURRENT_TIMESTAMP"),
            Arrays.asList("'MXN'", "'DRAFT',17,19,1,CURRENT_TIMESTAMP"),
            Arrays.asList("'MXN'", "'ACTIVE',17,19,1,CURRENT_TIMESTAMP")))
      assertThrows(
          DataIntegrityViolationException.class,
          () -> tenant.jdbc.execute(insert.formatted(invalid.toArray())),
          invalid::toString);
    tenant.jdbc.execute(insert.formatted("'MXN'", "'PUBLISHED',17,19,1,CURRENT_TIMESTAMP"));
  }

  @Test
  void aSessionKeepsItsRateUntilTheTellerSignsInAgain() {
    assertEquals(SessionStatus.NO_PUBLISHED_RATE, tenant.activation(TELLER, MATRIZ).status());
    tenant.signIn(TELLER);
    var first = tenant.publish(fixture(MATRIZ, 0)).getFirst();

    // Signed in before the first publication: reading the context again activates nothing.
    for (int refresh = 0; refresh < 3; refresh++) {
      var waiting = tenant.activation(TELLER, MATRIZ);
      assertEquals(SessionStatus.NOT_ACTIVATED, waiting.status());
      assertTrue(waiting.restartRequired());
      assertNull(waiting.activePurchaseRate());
      assertEquals(first, waiting.publishedRevision());
    }
    refused("rate.not.activated", () -> tenant.rate(TELLER, MATRIZ));

    tenant.signIn(TELLER);
    var current = tenant.activation(TELLER, MATRIZ);
    assertEquals(SessionStatus.CURRENT, current.status());
    assertFalse(current.restartRequired());
    assertEquals(first, current.activatedRevision());
    assertRate("17.8000", current.activePurchaseRate());
    assertRate("18.6000", current.activeSaleRate());
    assertNotNull(current.lastSynchronizedAt());

    var second =
        tenant.publish(request("18.4000", branch(MATRIZ, 1, "-0.4500", "0.3500"))).getFirst();
    var pinned = tenant.activation(TELLER, MATRIZ);
    assertEquals(SessionStatus.RESTART_REQUIRED, pinned.status());
    assertTrue(pinned.restartRequired());
    assertEquals(first, pinned.activatedRevision());
    assertEquals(second, pinned.publishedRevision());
    assertRate("17.8000", pinned.activePurchaseRate());
    var usable = tenant.rate(TELLER, MATRIZ);
    assertEquals(first.id(), usable.rateId());
    assertRate("18.6000", usable.saleRate());

    tenant.signIn(TELLER);
    assertEquals(SessionStatus.CURRENT, tenant.activation(TELLER, MATRIZ).status());
    var renewed = tenant.rate(TELLER, MATRIZ);
    assertEquals(second.id(), renewed.rateId());
    assertRate("17.9500", renewed.purchaseRate());
    assertTrue(renewed.sessionId() > usable.sessionId());
    // The earlier association is still on record.
    assertEquals(2, tenant.count("m_fx_session_rate"));
  }

  @Test
  void aBranchIsSynchronizedOnlyWhenEveryCurrentSessionUsesTheLatestRate() {
    assertEquals(BranchStatus.NO_PUBLISHED_RATE, tenant.status(MATRIZ).status());
    tenant.publish(
        request("18.25", branch(MATRIZ, 0, "-0.45", "0.35"), branch(LEON, 0, "-0.5", "0.4")));
    assertEquals(BranchStatus.NO_ACTIVE_SESSION, tenant.status(MATRIZ).status());
    for (long teller : List.of(TELLER, SECOND_TELLER, LEON_TELLER)) tenant.signIn(teller);
    assertEquals(BranchStatus.SYNCHRONIZED, tenant.status(MATRIZ).status());
    assertEquals(2, tenant.status(MATRIZ).activeSessions());
    assertEquals(1, tenant.status(LEON).activeSessions());

    var latest = tenant.publish(request("19", branch(MATRIZ, 1, "-0.45", "0.35"))).getFirst();
    var pending = tenant.status(MATRIZ);
    assertEquals(BranchStatus.RESTART_PENDING, pending.status());
    assertEquals(latest, pending.publishedRevision());
    assertEquals(2, pending.sessionsPendingRestart());
    assertTrue(pending.restartRequired());
    assertNull(pending.lastSynchronizedAt());
    assertEquals(BranchStatus.SYNCHRONIZED, tenant.status(LEON).status());

    tenant.signIn(TELLER);
    pending = tenant.status(MATRIZ);
    assertEquals(BranchStatus.RESTART_PENDING, pending.status());
    assertEquals(1, pending.sessionsPendingRestart());
    assertNotNull(pending.lastSynchronizedAt());

    // The other drawer closes for the day, so its session no longer counts.
    tenant.jdbc.update("INSERT INTO m_cashier_reconciliation VALUES(2,?)", TODAY);
    assertEquals(BranchStatus.SYNCHRONIZED, tenant.status(MATRIZ).status());
    assertEquals(1, tenant.status(MATRIZ).activeSessions());
    tenant.jdbc.update("UPDATE m_appuser SET enabled=false WHERE id=?", TELLER);
    assertEquals(BranchStatus.NO_ACTIVE_SESSION, tenant.status(MATRIZ).status());
  }

  @Test
  void aNewBusinessDateEndsTheSessionAndItsRate() {
    tenant.publish(fixture(MATRIZ, 0));
    tenant.signIn(TELLER);
    businessDate(TODAY.plusDays(1));
    assertEquals(SessionStatus.NO_PUBLISHED_RATE, tenant.activation(TELLER, MATRIZ).status());
    refused("rate.not.published", () -> tenant.rate(TELLER, MATRIZ));
    tenant.publish(fixture(MATRIZ, 0));
    var expired = tenant.activation(TELLER, MATRIZ);
    assertEquals(SessionStatus.SESSION_EXPIRED, expired.status());
    assertNull(expired.activePurchaseRate());
    refused("session.expired", () -> tenant.rate(TELLER, MATRIZ));
    assertEquals(BranchStatus.NO_ACTIVE_SESSION, tenant.status(MATRIZ).status());
    tenant.signIn(TELLER);
    assertEquals(SessionStatus.CURRENT, tenant.activation(TELLER, MATRIZ).status());
  }

  @Test
  void ratesAreActivatedOnlyForTheTellersOwnDrawersBranch() {
    tenant.publish(
        request("18.25", branch(MATRIZ, 0, "-0.45", "0.35"), branch(LEON, 0, "-0.5", "0.4")));
    refused("session.required", () -> tenant.rate(TELLER, MATRIZ));
    tenant.signIn(TELLER);
    assertRate("17.80", tenant.rate(TELLER, MATRIZ).purchaseRate());
    refused("rate.not.activated", () -> tenant.rate(TELLER, LEON));
    assertEquals(SessionStatus.NO_SESSION, tenant.activation(SECOND_TELLER, MATRIZ).status());
    // No drawer assignment on the business date, no rate.
    tenant.jdbc.update("UPDATE m_cashiers SET end_date='2026-12-20' WHERE id=2");
    tenant.signIn(SECOND_TELLER);
    refused("rate.not.activated", () -> tenant.rate(SECOND_TELLER, MATRIZ));
    // Switching a currency off withdraws the rate, but keeps its history.
    tenant.jdbc.update("DELETE FROM m_organisation_currency WHERE code='MXN'");
    assertEquals(SessionStatus.NOT_CONFIGURED, tenant.activation(TELLER, MATRIZ).status());
    refused("currency.disabled", () -> tenant.rate(TELLER, MATRIZ));
    assertFalse(tenant.rates.context().capabilities().publicationEnabled());
    assertEquals(2, tenant.rates.history(null, null, "PUBLISHED", null, null).size());
  }

  @Test
  void tenantsShareNeitherRatesNorSessions() throws Exception {
    var other = new Tenant();
    tenant.publish(fixture(MATRIZ, 0));
    tenant.signIn(TELLER);
    assertEquals(SessionStatus.CURRENT, tenant.activation(TELLER, MATRIZ).status());
    assertEquals(SessionStatus.NO_PUBLISHED_RATE, other.activation(TELLER, MATRIZ).status());
    other.publish(request("20", branch(MATRIZ, 0, "-1", "1")));
    assertEquals(SessionStatus.NO_SESSION, other.activation(TELLER, MATRIZ).status());
    assertRate("17.80", tenant.rate(TELLER, MATRIZ).purchaseRate());
  }
}
