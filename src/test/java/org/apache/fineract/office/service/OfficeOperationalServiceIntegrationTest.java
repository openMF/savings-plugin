/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import jakarta.ws.rs.WebApplicationException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.service.CashierCashLedger;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.api.OfficeDisabledException;
import org.apache.fineract.office.service.OfficeOperationalService.Status;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class OfficeOperationalServiceIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final LocalDate TODAY = LocalDate.of(2026, 12, 12);
  private static final String BODY = "{\"reason\":\"Seasonal closure\"}";

  private OfficeOperationalService service;
  private JdbcTemplate jdbc;
  private TransactionTemplate transaction;
  private AppUser actor;

  @BeforeEach
  void setUp() throws Exception {
    var source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(source);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    jdbc.execute("DROP SCHEMA public CASCADE");
    jdbc.execute("CREATE SCHEMA public");
    jdbc.execute(
        "CREATE TABLE m_office (id bigint PRIMARY KEY, parent_id bigint, name text, hierarchy"
            + " text)");
    jdbc.execute(
        "CREATE TABLE m_permission (grouping text, code text PRIMARY KEY, entity_name text,"
            + " action_name text, can_maker_checker boolean)");
    jdbc.execute(
        "CREATE TABLE m_cash_allocation (office_id bigint, destination_cashier_id bigint,"
            + " destination_cashier_transaction_id bigint, business_date date, currency_code text,"
            + " status text, operation_type text, source_cashier_transaction_id bigint)");
    jdbc.execute(
        "CREATE TABLE m_cashier_transactions (id bigint, cashier_id bigint, txn_type int, txn_date"
            + " date, currency_code text, txn_amount numeric DEFAULT 0, entity_type text, entity_id"
            + " bigint, created_date timestamp)");
    jdbc.execute("CREATE TABLE m_cashiers (id bigint, teller_id bigint)");
    jdbc.execute("CREATE TABLE m_tellers (id bigint, office_id bigint)");
    jdbc.execute(
        "CREATE TABLE m_cash_teller_transfer_currency (destination_cashier_transaction_id bigint,"
            + " source_cashier_transaction_id bigint)");
    jdbc.execute(
        "CREATE TABLE m_cash_drawer_pickup_currency (destination_cashier_transaction_id bigint,"
            + " source_cashier_transaction_id bigint)");
    jdbc.execute(
        "CREATE TABLE m_cashier_reconciliation (cashier_id bigint, office_id bigint, business_date"
            + " date, currency_code text, end_of_day_closing_id bigint, status text,"
            + " cashier_transaction_id bigint, opening_balance numeric DEFAULT 0,"
            + " cash_inflows numeric DEFAULT 0, cash_outflows numeric DEFAULT 0,"
            + " previous_settlements numeric DEFAULT 0, settled_cash_total numeric,"
            + " cash_total numeric DEFAULT 0, completed_on_utc timestamp)");
    jdbc.execute("CREATE TABLE m_cash_operation_transaction (cashier_transaction_id bigint)");
    jdbc.execute(
        "CREATE TABLE m_base_teller_deposit_session (office_id bigint, cashier_id bigint, status"
            + " text)");
    jdbc.execute(
        "CREATE TABLE m_base_teller_withdrawal (id bigint, cashier_id bigint, currency_code text,"
            + " amount numeric, method text, status text, business_date date, completed_at"
            + " timestamptz)");
    jdbc.execute(
        "CREATE TABLE m_savings_account_transaction (id bigint, transaction_date date,"
            + " is_reversed boolean NOT NULL DEFAULT false)");
    jdbc.execute(
        "CREATE TABLE m_base_teller_deposit (cashier_id bigint, id bigint, currency_code text,"
            + " amount numeric, savings_transaction_id bigint, status text, funding_type text,"
            + " created_on_utc timestamp, completed_on_utc timestamp)");
    jdbc.execute(
        "CREATE TABLE m_base_teller_savings_opening (cashier_id bigint, id bigint, currency_code"
            + " text, amount numeric, initial_deposit_transaction_id bigint, status text,"
            + " funding_type text, created_on_utc timestamp, completed_on_utc timestamp)");
    jdbc.execute(
        "CREATE TABLE m_transaction_reversal (cashier_id bigint, currency_code text, business_date"
            + " date, cash_effect numeric, reversed_at timestamp, source_type text, source_id"
            + " bigint)");
    jdbc.update(
        "INSERT INTO m_office VALUES (1, NULL, 'Head Office', '.'), (2, 1, 'Branch', '.2.')");

    try (var connection = source.getConnection()) {
      var database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      var liquibase =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/mx-743-m_office_operational_profile.xml",
              new ClassLoaderResourceAccessor(),
              database);
      liquibase.update(new Contexts(), new LabelExpression());
      liquibase.update(new Contexts(), new LabelExpression());
    }

    var security = mock(PlatformSecurityContext.class);
    actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".");
    when(actor.getOffice()).thenReturn(office);
    when(actor.getUsername()).thenReturn("manager");
    when(security.authenticatedUser()).thenReturn(actor);

    var json = mock(FromJsonHelper.class);
    var body = JsonParser.parseString(BODY);
    when(json.parse(BODY)).thenReturn(body);
    when(json.extractStringNamed("reason", body)).thenReturn("Seasonal closure");
    when(json.extractLocalDateNamed("effectiveFrom", body)).thenReturn(TODAY);
    when(json.extractLocalDateNamed("plannedReenableOn", body)).thenReturn(TODAY.plusDays(1));
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, TODAY)));
    service =
        new OfficeOperationalService(jdbc, new NamedParameterJdbcTemplate(source), security, json);
  }

  @AfterEach
  void clearBusinessDate() {
    ThreadLocalContextUtil.setBusinessDates(new HashMap<>());
  }

  @Test
  void statusAndAuditChangeOnceAndScheduledReopeningIsIdempotent() {
    assertEquals(Status.ACTIVE, service.profile(2).status());
    assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM m_permission", Long.class));
    transaction.executeWithoutResult(ignored -> service.changeStatus(2, "disable", BODY));
    verify(actor).validateHasPermissionTo("DISABLE_OFFICE");
    assertEquals(Status.DISABLED, service.profile(2).status());
    assertEquals(Status.DISABLED, service.summaries(java.util.List.of(2L)).get(2L).status());
    assertEquals("manager", service.history(2, 0, 20).pageItems().getFirst().changedBy());

    assertEquals(400, rejectedDisable(2).getResponse().getStatus());
    assertEquals(1, service.history(2, 0, 20).totalFilteredRecords());
    transaction.executeWithoutResult(ignored -> service.reopenIfDue(2, TODAY.plusDays(1)));
    transaction.executeWithoutResult(ignored -> service.reopenIfDue(2, TODAY.plusDays(1)));
    assertEquals(Status.ACTIVE, service.profile(2).status());
    assertEquals(2, service.history(2, 0, 20).totalFilteredRecords());
    assertEquals("system", service.history(2, 0, 20).pageItems().getFirst().changedBy());
  }

  @Test
  void rejectsRootActiveChildrenAndUnfinishedClosing() {
    assertEquals(403, rejectedDisable(1).getResponse().getStatus());
    jdbc.update("INSERT INTO m_office VALUES (3, 2, 'Child branch', '.2.3.')");
    assertEquals(403, rejectedDisable(2).getResponse().getStatus());
    jdbc.update("DELETE FROM m_office WHERE id=3");
    jdbc.update("INSERT INTO m_cashier_transactions VALUES (8, 7, 101, ?, 'USD')", TODAY);
    jdbc.update(
        "INSERT INTO m_cash_allocation VALUES (2, 7, 8, ?, 'USD', 'COMPLETED',"
            + " 'HEAD_CASHIER_ALLOCATION')",
        TODAY);
    var response = rejectedDisable(2).getResponse();
    assertEquals(403, response.getStatus());
    assertEquals(
        "error.msg.office.open.teller.sessions",
        ((Map<?, ?>) response.getEntity()).get("userMessageGlobalisationCode"));
    assertEquals(0, service.history(2, 0, 20).totalFilteredRecords());
    jdbc.update(
        "INSERT INTO m_cashier_reconciliation VALUES (7, 2, ?, 'USD', NULL, 'OPEN')", TODAY);
    jdbc.update(
        "INSERT INTO m_cashier_reconciliation VALUES (8, 2, ?, 'USD', NULL, 'OPEN')",
        TODAY.minusDays(1));
    var pending = rejectedDisable(2).getResponse();
    assertEquals(403, pending.getStatus());
    assertTrue(
        ((Map<?, ?>) pending.getEntity()).get("defaultUserMessage").toString().contains("[7, 8]"));
    jdbc.update("UPDATE m_cashier_reconciliation SET status='COMPLETED' WHERE office_id=2");
    transaction.executeWithoutResult(ignored -> service.changeStatus(2, "disable", BODY));
    assertEquals(Status.DISABLED, service.profile(2).status());
  }

  @Test
  void previousBusinessDayOpeningBlocksDisableUntilReconciled() {
    LocalDate previousDay = TODAY.minusDays(1);
    jdbc.update("INSERT INTO m_cashier_transactions VALUES (8, 7, 101, ?, 'USD')", previousDay);
    jdbc.update(
        "INSERT INTO m_cash_allocation VALUES (2, 7, 8, ?, 'USD', 'COMPLETED',"
            + " 'HEAD_CASHIER_ALLOCATION')",
        previousDay);
    var pending = rejectedDisable(2).getResponse();
    assertEquals(403, pending.getStatus());
    assertEquals(
        "error.msg.office.open.teller.sessions",
        ((Map<?, ?>) pending.getEntity()).get("userMessageGlobalisationCode"));
    assertEquals(Status.ACTIVE, service.profile(2).status());
    assertEquals(0, service.history(2, 0, 20).totalFilteredRecords());
    jdbc.update(
        "INSERT INTO m_cashier_reconciliation VALUES (7, 2, ?, 'USD', NULL, 'COMPLETED')",
        previousDay);
    transaction.executeWithoutResult(ignored -> service.changeStatus(2, "disable", BODY));
    assertEquals(Status.DISABLED, service.profile(2).status());
  }

  @Test
  void postingWaitsForConcurrentDisableAndWritesNothing() {
    var started = new CountDownLatch(1);
    var posting = new AtomicReference<Future<?>>();
    try (var executor = Executors.newSingleThreadExecutor()) {
      transaction.executeWithoutResult(
          ignored -> {
            service.changeStatus(2, "disable", BODY);
            posting.set(
                executor.submit(
                    () ->
                        transaction.executeWithoutResult(
                            attempt -> {
                              started.countDown();
                              OfficeOperationalGuard.requireActive(jdbc, 2);
                              jdbc.update(
                                  "INSERT INTO m_cashier_transactions VALUES (99, 7, 101, ?,"
                                      + " 'USD')",
                                  TODAY);
                            })));
            try {
              assertTrue(started.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new AssertionError(e);
            }
            assertThrows(
                TimeoutException.class, () -> posting.get().get(200, TimeUnit.MILLISECONDS));
          });
      var failed =
          assertThrows(ExecutionException.class, () -> posting.get().get(10, TimeUnit.SECONDS));
      assertInstanceOf(OfficeDisabledException.class, failed.getCause());
    }
    assertEquals(
        0L, jdbc.queryForObject("SELECT COUNT(*) FROM m_cashier_transactions", Long.class));
  }

  @Test
  void fixedSnapshotCannotPostAfterFirstDisable() {
    try (var executor = Executors.newSingleThreadExecutor()) {
      var rejected =
          assertThrows(
              ConcurrencyFailureException.class,
              () ->
                  transaction.executeWithoutResult(
                      ignored -> {
                        jdbc.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                        assertEquals(Status.ACTIVE, service.profile(2).status());
                        OfficeOperationalGuard.requireActive(jdbc, 1);
                        try {
                          executor
                              .submit(
                                  () -> {
                                    ThreadLocalContextUtil.setBusinessDates(
                                        new HashMap<>(
                                            Map.of(BusinessDateType.BUSINESS_DATE, TODAY)));
                                    try {
                                      transaction.executeWithoutResult(
                                          status -> service.changeStatus(2, "disable", BODY));
                                    } finally {
                                      ThreadLocalContextUtil.setBusinessDates(new HashMap<>());
                                    }
                                  })
                              .get(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new AssertionError(e);
                        } catch (ExecutionException | TimeoutException e) {
                          throw new AssertionError(e);
                        }
                        OfficeOperationalGuard.requireActive(jdbc, 2);
                      }));
      assertEquals("40001", ((SQLException) rejected.getMostSpecificCause()).getSQLState());
    }
    assertEquals(Status.DISABLED, service.profile(2).status());
  }

  @Test
  void refundOrderedBeforeItsFundingDoesNotLeaveDrawerCashOutstanding() {
    jdbc.update("INSERT INTO m_tellers VALUES (3, 2)");
    jdbc.update("INSERT INTO m_cashiers VALUES (7, 3)");
    jdbc.update(
        """
        INSERT INTO m_cashier_transactions
          (id, cashier_id, txn_type, txn_date, currency_code, txn_amount, created_date)
        VALUES (10, 7, 101, ?, 'USD', 100, TIMESTAMP '2026-12-12 13:01:00'),
               (11, 7, 102, ?, 'USD', 100, TIMESTAMP '2026-12-12 13:00:00')
        """,
        TODAY,
        TODAY);
    transaction.executeWithoutResult(ignored -> service.changeStatus(2, "disable", BODY));
    assertEquals(Status.DISABLED, service.profile(2).status());
  }

  @Test
  void legacyReversalWaitsForItsOwnPaymentBeforeDebitingCash() {
    var priorDay = TODAY.minusDays(1);
    jdbc.update(
        """
        INSERT INTO m_cashier_transactions
          (id, cashier_id, txn_type, txn_date, currency_code, txn_amount, created_date, entity_type, entity_id)
        VALUES (10, 7, 103, ?, 'USD', 100, TIMESTAMP '2026-12-12 08:00:00', 'BASE_TELLER_SERVICE_PAYMENT', 1),
               (11, 7, 103, ?, 'USD', 100, TIMESTAMP '2026-12-12 10:00:00', 'BASE_TELLER_SERVICE_PAYMENT', 2)
        """,
        priorDay,
        TODAY);
    jdbc.update(
        """
        INSERT INTO m_transaction_reversal
          (cashier_id, currency_code, business_date, cash_effect, reversed_at, source_type, source_id)
        VALUES (7, 'USD', ?, -100, TIMESTAMP '2026-12-12 09:00:00', 'SERVICE_PAYMENT', 2)
        """,
        TODAY);

    assertCashBalance(priorDay, 100);
    assertCashBalance(TODAY, 0);
  }

  @Test
  @ResourceLock(Resources.TIME_ZONE)
  void nativeAndPluginCashMovementsUseTheSameClock() {
    TimeZone originalZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
    try {
      var priorDay = TODAY.minusDays(1);
      jdbc.update(
          """
          INSERT INTO m_cashier_transactions
            (id, cashier_id, txn_type, txn_date, currency_code, txn_amount, created_date, entity_type)
          VALUES (10, 7, 103, ?, 'USD', 100, TIMESTAMP '2026-12-12 11:00:00', 'BASE_TELLER_SERVICE_PAYMENT'),
                 (11, 7, 103, ?, 'USD', 100, TIMESTAMP '2026-12-12 09:00:00', 'BASE_TELLER_SERVICE_PAYMENT'),
                 (12, 7, 102, ?, 'USD', 100, TIMESTAMP '2026-12-12 19:00:00', NULL)
          """,
          priorDay,
          TODAY,
          TODAY);

      // The native return at 19:00 JST occurred before the backdated credit at 11:00 UTC.
      assertCashBalance(priorDay, 100);
      assertCashBalance(TODAY, 0);
    } finally {
      TimeZone.setDefault(originalZone);
    }
  }

  private void assertCashBalance(LocalDate date, int expected) {
    var ledger = new NamedParameterJdbcTemplate(jdbc);
    assertEquals(
        0,
        CashierCashLedger.balanceOn(ledger, 7, "USD", date, TODAY)
            .compareTo(BigDecimal.valueOf(expected)));
  }

  private WebApplicationException rejectedDisable(long officeId) {
    return assertThrows(
        WebApplicationException.class,
        () ->
            transaction.executeWithoutResult(
                ignored -> service.changeStatus(officeId, "disable", BODY)));
  }
}
