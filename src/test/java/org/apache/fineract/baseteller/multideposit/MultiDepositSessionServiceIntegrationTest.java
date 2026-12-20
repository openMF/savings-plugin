/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.BaseTellerCheckClearingStatus;
import org.apache.fineract.baseteller.data.BaseTellerDepositReceiptData;
import org.apache.fineract.baseteller.data.BaseTellerDepositRequest;
import org.apache.fineract.baseteller.data.BaseTellerDepositStatus;
import org.apache.fineract.baseteller.data.BaseTellerFundingType;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.AllocationStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.DepositResult;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.NextAction;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Outcome;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Session;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.apache.fineract.baseteller.service.BaseTellerReadPlatformService;
import org.apache.fineract.baseteller.service.BaseTellerWritePlatformService;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.baseteller.validation.BaseTellerDepositValidator;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.domain.FineractRequestContextHolder;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.api.OfficeDisabledException;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Session service against PostgreSQL with the real WEB-1566 migration. The native savings deposit
 * is replaced by a fake that writes the same evidence rows (command source, savings transaction,
 * journal entries) inside the caller's transaction, as Fineract's enclosing mode does. Real native
 * posting and drawer custody are covered by {@code MultiDepositSessionsApiHttpIntegrationTest}.
 */
@Testcontainers
class MultiDepositSessionServiceIntegrationTest {

  @Container
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  private static final Gson GSON = new Gson();
  private static final LocalDate DATE = LocalDate.of(2026, 12, 14);
  private static final long OFFICE = 2, OTHER_OFFICE = 3;
  private static final long CLIENT = 40, OTHER_CLIENT = 41, FOREIGN_CLIENT = 42;
  private static final long SAVINGS = 60, TERM = 61, OTHERS = 62, DOLLARS = 63, BLOCKED = 64;
  private static final long CASH = 70, CHECK = 71;

  private JdbcTemplate jdbc;
  private FlakyTransactionManager transactions;
  private final AtomicReference<AppUser> current = new AtomicReference<>();
  private final AtomicInteger nativeCalls = new AtomicInteger();
  private final AtomicReference<String> armCommit = new AtomicReference<>();
  private final AtomicReference<RuntimeException> nativeFailure = new AtomicReference<>();
  private final AtomicReference<LocalDate> businessDate = new AtomicReference<>(DATE);
  private CashExchangeInventory inventory;
  private TellerAmlTransactionGuard aml;
  private ConfigurationDomainService configuration;
  private BaseTellerWritePlatformService checkDeposits;
  private MultiDepositSessionService service;
  private MultiDepositReadService reads;
  private AppUser tellerA, tellerB, supervisor, foreigner;

  @BeforeEach
  void setUp() throws Exception {
    final var ds =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(ds);
    transactions = new FlakyTransactionManager(ds);
    jdbc.execute("DROP SCHEMA public CASCADE");
    jdbc.execute("CREATE SCHEMA public");
    schema();
    migrate();
    seed();
    context();

    final var security = mock(PlatformSecurityContext.class);
    when(security.authenticatedUser()).thenAnswer(invocation -> current.get());
    final var commands = mock(PortfolioCommandSourceWritePlatformService.class);
    when(commands.logCommandSource(any()))
        .thenAnswer(invocation -> post(invocation.getArgument(0)));
    final var ledger =
        new MultiDepositNativeLedger(
            jdbc, commands, new FineractRequestContextHolder(), mock(EntityManager.class));
    inventory = mock(CashExchangeInventory.class);
    aml = mock(TellerAmlTransactionGuard.class);
    configuration = mock(ConfigurationDomainService.class);
    checkDeposits = mock(BaseTellerWritePlatformService.class);
    when(checkDeposits.deposit(any()))
        .thenAnswer(invocation -> checkDeposit(invocation.getArgument(0)));
    final var receipts = mock(BaseTellerReadPlatformService.class);
    when(receipts.retrieveDepositReceipt(anyString()))
        .thenAnswer(invocation -> receipt(invocation.getArgument(0)));
    final var store = new MultiDepositStore(jdbc);
    reads = new MultiDepositReadService(security, jdbc, store, ledger, inventory, receipts);
    service =
        new MultiDepositSessionService(
            security,
            jdbc,
            transactions,
            store,
            new MultiDepositCashCounter(jdbc),
            ledger,
            reads,
            inventory,
            aml,
            configuration,
            checkDeposits,
            new BaseTellerDepositValidator());
    tellerA = user(100, 10L, ".2.", OFFICE);
    tellerB = user(101, 11L, ".2.", OFFICE);
    supervisor = user(102, null, ".", 1);
    foreigner = user(103, 12L, ".3.", OTHER_OFFICE);
    current.set(tellerA);
  }

  @AfterEach
  void clearContext() {
    ThreadLocalContextUtil.reset();
  }

  // ------------------------------------------------------------------------------- scenarios

  @Test
  void depositsDrawDownTheRemainingBalanceAndExactChangeCompletesTheSession() {
    final Session opened = open("open-1", "5000", cash("MXN-500", 10));
    assertEquals(SessionStatus.OPEN, opened.status());
    assertEquals(new BigDecimal("5000.00"), opened.balance().remaining());
    assertEquals(1L, opened.version());
    assertEquals(1, opened.tenders().getFirst().denominations().size());

    final DepositResult first = deposit(opened.id(), "dep-1", SAVINGS, "3000", 1);
    assertEquals(Outcome.POSTED, first.outcome());
    assertNotNull(first.deposit().savingsTransactionId());
    assertEquals("BTD-" + opened.reference() + "-D1", first.deposit().receiptNumber());
    final DepositResult second = deposit(opened.id(), "dep-2", SAVINGS, "250", 3);
    assertEquals(Outcome.POSTED, second.outcome());
    final Session afterDeposits = second.session();
    // RN-01/RN-03: 5,000 - 3,000 - 250.
    assertEquals(new BigDecimal("1750.00"), afterDeposits.balance().remaining());
    assertEquals(new BigDecimal("3250.00"), afterDeposits.balance().allocated());
    assertTrue(afterDeposits.availableActions().contains(NextAction.FINISH_AND_DELIVER_CHANGE));
    assertEquals(2, nativeCalls.get());
    assertEquals(
        new BigDecimal("3250.000000"),
        jdbc.queryForObject(
            "SELECT SUM(amount) FROM m_savings_account_transaction WHERE savings_account_id=?",
            BigDecimal.class,
            SAVINGS));
    assertEquals(
        "COMPLETED",
        jdbc.queryForObject(
            "SELECT status FROM m_base_teller_deposit WHERE id=?",
            String.class,
            first.deposit().depositId()));

    assertCode(
        "change.amount.mismatch",
        () -> change(opened.id(), "chg-1", "1000", afterDeposits.version(), cash("MXN-500", 2)));
    final Session done =
        change(
            opened.id(),
            "chg-1",
            "1750",
            afterDeposits.version(),
            cash("MXN-500", 3, "MXN-200", 1, "MXN-50", 1));
    assertEquals(SessionStatus.COMPLETED, done.status());
    assertEquals(0, done.balance().remaining().signum());
    assertEquals(new BigDecimal("1750.00"), done.balance().changeDelivered());
    assertEquals(3, done.change().denominations().size());
    assertEquals(List.of(), done.availableActions());
    verify(inventory).quantities(30L, "MXN", DATE);

    // The confirmation is idempotent and the completed session is immutable.
    assertEquals(
        done.version(),
        change(
                opened.id(),
                "chg-1",
                "1750",
                afterDeposits.version(),
                cash("MXN-500", 3, "MXN-200", 1, "MXN-50", 1))
            .version());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_base_teller_deposit_session_change", Integer.class));
    assertCode("closed", () -> deposit(opened.id(), "dep-3", SAVINGS, "10", done.version()));
    assertCode(
        "closed", () -> tender(opened.id(), "add-9", "100", done.version(), cash("MXN-100", 1)));
    assertCode(
        "closed", () -> service.cancel(opened.id(), closing("cancel-9", done.version(), true)));
    assertEquals(2, nativeCalls.get());
  }

  @Test
  void openingIsIdempotentAndOneDrawerHasOneActiveSessionPerCurrency() {
    assertCode("denomination.total", () -> open("open-3", "600", cash("MXN-500", 1)));
    assertCode("amount.precision", () -> open("open-4", "0.001", cash("MXN-10", 1)));
    assertCode("payment.type.invalid", () -> openWith("open-5", CHECK));
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    assertEquals(opened.id(), open("open-1", "1000", cash("MXN-500", 2)).id());
    assertCode("idempotency.conflict", () -> open("open-1", "1500", cash("MXN-500", 3)));
    assertCode("active.exists", () -> open("open-2", "500", cash("MXN-500", 1)));
    assertEquals(
        List.of(opened.id()),
        reads.active().stream().map(MultiDepositData.ActiveSession::id).toList());
    current.set(tellerB);
    assertTrue(reads.active().isEmpty());
  }

  @Test
  void disabledOfficePreventsCashAndCheckPostingEvenWithAnExistingSession() {
    final Session opened = open("open", "500", cash("MXN-500", 1));
    jdbc.update("INSERT INTO m_office_operational_profile VALUES (?,'DISABLED')", OFFICE);

    assertThrows(
        OfficeDisabledException.class,
        () -> deposit(opened.id(), "cash", SAVINGS, "500", opened.version()));
    assertThrows(
        OfficeDisabledException.class,
        () -> checkDeposit(opened.id(), "check", opened.version(), check("1", "200", null)));
    assertThrows(
        OfficeDisabledException.class,
        () -> tender(opened.id(), "cash-added", "500", opened.version(), cash("MXN-500", 1)));
    assertEquals(opened.version(), reads.session(opened.id(), tellerA).version());
    assertEquals(0, nativeCalls.get());
    verify(checkDeposits, never()).deposit(any());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_base_teller_deposit_session_allocation", Integer.class));
  }

  @Test
  void shortfallNeverPostsAndAdditionalCashUnlocksTheSameRequest() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult shortfall = deposit(opened.id(), "dep-1", SAVINGS, "1500", 1);
    assertEquals(Outcome.SHORTFALL, shortfall.outcome());
    assertEquals(new BigDecimal("500.00"), shortfall.shortfall().requiredAdditionalCash());
    assertEquals(new BigDecimal("1000.00"), shortfall.shortfall().availableAmount());
    assertEquals(SessionStatus.AWAITING_ADDITIONAL_CASH, shortfall.session().status());
    assertEquals(0, nativeCalls.get());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_base_teller_deposit_session_allocation", Integer.class));

    final long v = shortfall.session().version();
    final Session partial = tender(opened.id(), "add-1", "300", v, cash("MXN-100", 3));
    assertEquals(SessionStatus.AWAITING_ADDITIONAL_CASH, partial.status());
    assertEquals(new BigDecimal("200.00"), partial.pendingShortfall().requiredAdditionalCash());
    // A retried tender is idempotent.
    assertEquals(
        partial.version(), tender(opened.id(), "add-1", "300", v, cash("MXN-100", 3)).version());
    assertCode(
        "idempotency.conflict", () -> tender(opened.id(), "add-1", "400", v, cash("MXN-100", 4)));
    final Session covered =
        tender(opened.id(), "add-2", "200", partial.version(), cash("MXN-200", 1));
    assertEquals(SessionStatus.OPEN, covered.status());
    assertNull(covered.pendingShortfall());
    assertEquals(new BigDecimal("1500.00"), covered.balance().cashReceived());
    assertEquals(3, covered.tenders().size());
    assertEquals("ADDITIONAL", covered.tenders().getLast().type());

    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "1500", covered.version());
    assertEquals(Outcome.POSTED, posted.outcome());
    assertEquals(0, posted.session().balance().remaining().signum());
    assertTrue(posted.session().availableActions().contains(NextAction.COMPLETE));
    assertCode(
        "change.none",
        () -> change(opened.id(), "chg-1", "1", posted.session().version(), cash("MXN-10", 1)));
    final Session completed =
        service.complete(opened.id(), closing("done-1", posted.session().version(), null));
    assertEquals(SessionStatus.COMPLETED, completed.status());
    assertNull(completed.change());
    assertEquals(
        completed.version(),
        service
            .complete(opened.id(), closing("done-1", posted.session().version(), null))
            .version());
  }

  @Test
  void completionNeedsAZeroBalance() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    assertCode(
        "remaining.not.zero",
        () -> service.complete(opened.id(), closing("done-1", posted.session().version(), null)));
  }

  @Test
  void duplicateKeysReplayAndDifferentPayloadsConflict() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult first = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    // A lost response is retried with the same key and the old version: same result, one posting.
    final DepositResult retry = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    assertEquals(first.deposit().id(), retry.deposit().id());
    assertEquals(Outcome.POSTED, retry.outcome());
    assertEquals(1, nativeCalls.get());
    assertCode("idempotency.conflict", () -> deposit(opened.id(), "dep-1", SAVINGS, "401", 1));
    current.set(tellerB);
    assertCode("idempotency.conflict", () -> deposit(opened.id(), "dep-1", SAVINGS, "400", 1));
    current.set(tellerA);
    assertCode("idempotency.conflict", () -> deposit(opened.id(), "open-1", SAVINGS, "1", 2));
    assertCode("version.conflict", () -> deposit(opened.id(), "dep-2", SAVINGS, "1", 1));
    assertCode(
        "version.required",
        () ->
            service.deposit(
                opened.id(),
                "{\"idempotencyKey\":\"dep-3\",\"savingsAccountId\":60,\"fundingType\":\"CASH\","
                    + "\"amount\":1}"));
  }

  @Test
  void concurrentDepositsCannotSpendTheSameCash() throws Exception {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final List<Object> outcomes =
        concurrently(
            () -> deposit(opened.id(), "dep-a", SAVINGS, "700", 1),
            () -> deposit(opened.id(), "dep-b", SAVINGS, "700", 1));
    assertEquals(
        1, outcomes.stream().filter(DepositResult.class::isInstance).count(), outcomes::toString);
    assertEquals(1, nativeCalls.get());
    final Session after = retrieve(opened.id());
    assertEquals(new BigDecimal("700.00"), after.balance().allocated());
    assertEquals(new BigDecimal("300.00"), after.balance().remaining());
  }

  @Test
  void concurrentRetriesWithOneKeyPostOnce() throws Exception {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final List<Object> outcomes =
        concurrently(
            () -> deposit(opened.id(), "dep-a", SAVINGS, "700", 1),
            () -> deposit(opened.id(), "dep-a", SAVINGS, "700", 1));
    assertTrue(outcomes.stream().allMatch(DepositResult.class::isInstance), outcomes::toString);
    assertEquals(1, nativeCalls.get());
    assertEquals(
        ((DepositResult) outcomes.get(0)).deposit().id(),
        ((DepositResult) outcomes.get(1)).deposit().id());
  }

  @Test
  void definiteNativeFailureReleasesTheReservation() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    nativeFailure.set(
        new GeneralPlatformDomainRuleException("error.msg.native.rejected", "Native refused"));
    final DepositResult failed = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    assertEquals(Outcome.FAILED, failed.outcome());
    assertTrue(failed.failureMessage().contains("error.msg.native.rejected"));
    assertEquals(SessionStatus.OPEN, failed.session().status());
    assertEquals(new BigDecimal("1000.00"), failed.session().balance().available());
    assertEquals(0, failed.session().balance().reserved().signum());
    assertEquals(
        0,
        jdbc.queryForObject("SELECT COUNT(*) FROM m_savings_account_transaction", Integer.class));
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT status FROM m_base_teller_deposit WHERE id=?",
            String.class,
            failed.deposit().depositId()));
    nativeFailure.set(null);
    assertEquals(
        Outcome.POSTED,
        deposit(opened.id(), "dep-2", SAVINGS, "1000", failed.session().version()).outcome());
  }

  @Test
  void lostCommitKeepsTheCashBlockedUntilEvidenceResolvesIt() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    armCommit.set("LOST");
    final DepositResult uncertain = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    assertEquals(Outcome.UNCERTAIN, uncertain.outcome());
    final Session blocked = uncertain.session();
    assertEquals(SessionStatus.RECONCILIATION_REQUIRED, blocked.status());
    assertEquals(new BigDecimal("400.00"), blocked.balance().reserved());
    assertEquals(new BigDecimal("600.00"), blocked.balance().available());
    assertEquals(List.of(NextAction.RECONCILE), blocked.availableActions());
    assertTrue(blocked.blockers().stream().anyMatch(b -> b.code().equals("ALLOCATION_UNCERTAIN")));
    // The same key never resubmits blindly; other operations wait for reconciliation.
    assertEquals(Outcome.UNCERTAIN, deposit(opened.id(), "dep-1", SAVINGS, "400", 1).outcome());
    assertCode(
        "reconciliation.required",
        () -> deposit(opened.id(), "dep-2", SAVINGS, "100", blocked.version()));
    assertCode(
        "reconciliation.required",
        () -> change(opened.id(), "chg-1", "1000", blocked.version(), cash("MXN-500", 2)));
    assertEquals(1, nativeCalls.get());

    // Nothing committed natively: reconciliation fails the operation and releases the cash.
    final var reconciled =
        service.reconcile(opened.id(), closing("rec-1", blocked.version(), null));
    assertEquals(SessionStatus.OPEN, reconciled.status());
    assertEquals("RECONCILED", reconciled.reconciliationStatus());
    final Session released = retrieve(opened.id());
    assertEquals(0, released.balance().reserved().signum());
    assertEquals(AllocationStatus.FAILED, released.deposits().getFirst().status());
    assertEquals(1, nativeCalls.get());
  }

  @Test
  void nativeSuccessBehindALostCommitResponseReconcilesToPosted() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    armCommit.set("LOST");
    final DepositResult uncertain = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    // Fineract did commit on the server although the client saw a failure.
    final String nativeKey =
        jdbc.queryForObject(
            "SELECT native_idempotency_key FROM m_base_teller_deposit_session_allocation",
            String.class);
    nativeEvidence(nativeKey, SAVINGS, new BigDecimal("400"), CASH, 100L);
    final var reconciled =
        service.reconcile(opened.id(), closing("rec-1", uncertain.session().version(), null));
    assertEquals("RECONCILED", reconciled.reconciliationStatus(), reconciled.blockers()::toString);
    final Session posted = retrieve(opened.id());
    assertEquals(AllocationStatus.POSTED, posted.deposits().getFirst().status());
    assertEquals(new BigDecimal("400.00"), posted.balance().allocated());
    assertEquals(0, posted.balance().reserved().signum());
    assertEquals(1, nativeCalls.get());
  }

  @Test
  void committedPostingWithLostResponseIsReportedPostedOnce() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    armCommit.set("RESPONSE_LOST");
    final DepositResult result = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    assertEquals(Outcome.POSTED, result.outcome());
    assertEquals(Outcome.POSTED, deposit(opened.id(), "dep-1", SAVINGS, "400", 1).outcome());
    assertEquals(1, nativeCalls.get());
  }

  @Test
  void reloadDuringAStaleReservationResumesFromEvidenceFirst() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    // A crash between reservation and posting leaves a RESERVED operation behind.
    final String reference = staleReservation(opened, "dep-1", "300");
    final Session reloaded = retrieve(opened.id());
    assertTrue(reloaded.blockers().stream().anyMatch(b -> b.code().equals("ALLOCATION_STALE")));
    assertEquals(new BigDecimal("700.00"), reloaded.balance().available());
    // Native evidence already exists for the operation: the retry links it and posts nothing.
    nativeEvidence(
        MultiDepositNativeLedger.nativeKey(reference), SAVINGS, new BigDecimal("300"), CASH, 100L);
    final DepositResult resumed = deposit(opened.id(), "dep-1", SAVINGS, "300", 99);
    assertEquals(Outcome.POSTED, resumed.outcome());
    assertEquals(0, nativeCalls.get());

    final String second = staleReservation(resumed.session(), "dep-2", "200");
    final var reconciled =
        service.reconcile(opened.id(), closing("rec-1", retrieve(opened.id()).version(), null));
    assertEquals("RECONCILED", reconciled.reconciliationStatus());
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT status FROM m_base_teller_deposit_session_allocation WHERE reference=?",
            String.class,
            second));
    assertEquals(new BigDecimal("700.00"), retrieve(opened.id()).balance().available());
  }

  @Test
  void nativelyReversedDepositIsDetectedAndItsCashReturnsToTheSession() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    jdbc.update(
        "UPDATE m_savings_account_transaction SET is_reversed=true WHERE id=?",
        posted.deposit().savingsTransactionId());
    assertCode(
        "evidence.inconsistent",
        () ->
            change(
                opened.id(),
                "chg-1",
                "600",
                posted.session().version(),
                cash("MXN-500", 1, "MXN-100", 1)));
    service.reconcile(opened.id(), closing("rec-1", posted.session().version(), null));
    final Session after = retrieve(opened.id());
    assertEquals(AllocationStatus.REVERSED, after.deposits().getFirst().status());
    assertEquals(new BigDecimal("1000.00"), after.balance().remaining());
    assertEquals(1, nativeCalls.get());
  }

  @Test
  void ownershipOfficeScopeAndPermissionsAreEnforced() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    current.set(tellerB);
    assertCode("owner.required", () -> deposit(opened.id(), "dep-b", SAVINGS, "100", 1));
    assertCode("owner.required", () -> tender(opened.id(), "add-b", "100", 1, cash("MXN-100", 1)));
    assertCode("owner.required", () -> change(opened.id(), "chg-b", "1000", 1, cash("MXN-500", 2)));
    current.set(foreigner);
    assertCode("not.found", () -> retrieve(opened.id()));
    assertCode("not.found", () -> service.reconcile(opened.id(), closing("rec-f", 1L, null)));
    current.set(supervisor);
    assertEquals(opened.id(), retrieve(opened.id()).id());
    assertEquals(
        "RECONCILED",
        service.reconcile(opened.id(), closing("rec-s", 1L, null)).reconciliationStatus());
    final AppUser readOnly = user(104, 10L, ".2.", OFFICE);
    doThrow(new GeneralPlatformDomainRuleException("error.msg.denied", "denied"))
        .when(readOnly)
        .validateHasPermissionTo(anyString());
    current.set(readOnly);
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> tender(opened.id(), "add-r", "100", 2, cash("MXN-100", 1)));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> deposit(opened.id(), "dep-r", SAVINGS, "100", 2));
    assertEquals(0, nativeCalls.get());
  }

  @Test
  void ineligibleCustomersAccountsAndDrawersAreRejected() {
    assertCode(
        "customer.not.found", () -> open("open-x", "500", cash("MXN-500", 1), FOREIGN_CLIENT));
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    assertCode("account.type.unsupported", () -> deposit(opened.id(), "d-1", TERM, "100", 1));
    assertCode("account.owner", () -> deposit(opened.id(), "d-2", OTHERS, "100", 1));
    assertCode("currency.mismatch", () -> deposit(opened.id(), "d-3", DOLLARS, "100", 1));
    assertCode("account.blocked", () -> deposit(opened.id(), "d-4", BLOCKED, "100", 1));
    assertCode("account.not.found", () -> deposit(opened.id(), "d-5", 999, "100", 1));
    jdbc.update("UPDATE m_savings_account SET status_enum=600 WHERE id=?", SAVINGS);
    assertCode("account.inactive", () -> deposit(opened.id(), "d-6", SAVINGS, "100", 1));
    assertEquals(0, nativeCalls.get());
    // The drawer must be open: a reconciled drawer cannot take new cash.
    jdbc.update(
        "INSERT INTO m_cashier_reconciliation(cashier_id,business_date,currency_code) VALUES"
            + " (30,?,'MXN')",
        DATE);
    assertCode(
        "cashier.assignment", () -> tender(opened.id(), "add-1", "100", 1, cash("MXN-100", 1)));
  }

  @Test
  void checksNeverFundCashAndKeepTheirClearingRules() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult pending =
        checkDeposit(opened.id(), "chk-1", 1, check("A-1", "300", null), check("A-2", "200", null));
    assertEquals(Outcome.PENDING_COLLECTION, pending.outcome());
    assertEquals(AllocationStatus.PENDING_COLLECTION, pending.deposit().status());
    // Session cash is untouched by checks.
    assertEquals(new BigDecimal("1000.00"), pending.session().balance().available());
    assertEquals(0, pending.session().balance().allocated().signum());
    verify(checkDeposits).deposit(any());

    final long v = pending.session().version();
    assertCode(
        "check.clearing.mixed",
        () ->
            checkDeposit(
                opened.id(),
                "chk-2",
                v,
                check("B-1", "100", "CLEARED"),
                check("B-2", "100", null)));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            checkDeposit(
                opened.id(), "chk-3", v, check("C-1", "100", null), check("C-1", "100", null)));
    doThrow(new GeneralPlatformDomainRuleException("error.msg.denied", "denied"))
        .when(tellerA)
        .validateHasPermissionTo(MultiDepositSessionService.CHECK_CLEARING_PERMISSION);
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> checkDeposit(opened.id(), "chk-4", v, check("D-1", "200", "CLEARED")));
    verify(checkDeposits, times(1)).deposit(any());

    current.set(user(100, 10L, ".2.", OFFICE));
    final DepositResult cleared =
        checkDeposit(opened.id(), "chk-5", v, check("E-1", "200", "CLEARED"));
    assertEquals(Outcome.POSTED, cleared.outcome());
    assertEquals(new BigDecimal("1000.00"), cleared.session().balance().available());
    final var summary = reads.reconciliation(opened.id()).summary();
    assertEquals(new BigDecimal("500.00"), summary.pendingCheckDeposits());
    assertEquals(new BigDecimal("200.00"), summary.postedCheckDeposits());
    assertEquals(0, summary.cashDeposits().signum());
    assertCode(
        "check.payment.type.invalid",
        () ->
            service.deposit(
                opened.id(),
                depositJson(
                    "chk-6",
                    SAVINGS,
                    "CHECK",
                    "100",
                    cleared.session().version(),
                    CASH,
                    List.of(check("F-1", "100", null)))));
  }

  @Test
  void amlHoldAndMakerCheckerStopTheDepositBeforeAnyReservation() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    when(aml.isHolding()).thenReturn(true);
    doThrow(new GeneralPlatformDomainRuleException("error.msg.aml.review.required", "AML review"))
        .when(aml)
        .beforePosting(any(), anyString(), any(), anyString());
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> deposit(opened.id(), "dep-1", SAVINGS, "400", 1));
    when(aml.isHolding()).thenReturn(false);
    when(configuration.isMakerCheckerEnabledForTask("DEPOSIT_SAVINGSACCOUNT")).thenReturn(true);
    assertCode("maker.checker.unsupported", () -> deposit(opened.id(), "dep-1", SAVINGS, "400", 1));
    final Session unchanged = retrieve(opened.id());
    assertEquals(1L, unchanged.version());
    assertTrue(unchanged.deposits().isEmpty());
    assertEquals(0, nativeCalls.get());
  }

  @Test
  void cancellationReturnsAllCashOnlyWhileNothingWasDeposited() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    assertCode(
        "confirmation.required", () -> service.cancel(opened.id(), closing("c-1", 1L, null)));
    final Session cancelled = service.cancel(opened.id(), closing("c-1", 1L, true));
    assertEquals(SessionStatus.CANCELLED, cancelled.status());
    assertEquals(
        new BigDecimal("1000.00"), reads.reconciliation(opened.id()).summary().physicalOutflows());
    verify(inventory, never()).quantities(anyLong(), anyString(), any());

    final Session other = open("open-2", "1000", cash("MXN-500", 2));
    final DepositResult posted = deposit(other.id(), "dep-1", SAVINGS, "400", 1);
    assertCode(
        "cancel.deposits.exist",
        () -> service.cancel(other.id(), closing("c-2", posted.session().version(), true)));
    assertEquals(1, nativeCalls.get());
  }

  @Test
  void drawerCustodyFailureRollsBackTheClosure() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    doThrow(new GeneralPlatformDomainRuleException("error.msg.inventory.unknown", "unknown"))
        .when(inventory)
        .quantities(anyLong(), anyString(), any());
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            change(
                opened.id(),
                "chg-1",
                "600",
                posted.session().version(),
                cash("MXN-500", 1, "MXN-100", 1)));
    final Session after = retrieve(opened.id());
    assertEquals(SessionStatus.OPEN, after.status());
    assertNull(after.change());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_base_teller_deposit_session_change", Integer.class));
  }

  @Test
  void aChangedBusinessDateBlocksNewCashButAllowsClosure() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "400", 1);
    businessDate.set(DATE.plusDays(1));
    context();
    final long v = posted.session().version();
    assertCode("business.date.changed", () -> deposit(opened.id(), "dep-2", SAVINGS, "100", v));
    assertTrue(
        retrieve(opened.id()).blockers().stream()
            .anyMatch(b -> b.code().equals("BUSINESS_DATE_CHANGED")));
    assertEquals(
        SessionStatus.COMPLETED,
        change(opened.id(), "chg-1", "600", v, cash("MXN-500", 1, "MXN-100", 1)).status());
  }

  @Test
  void consolidatedReceiptAndSummaryReconcileAndReprintingNeverPosts() {
    final Session opened = open("open-1", "5000", cash("MXN-500", 10));
    final DepositResult a = deposit(opened.id(), "dep-1", SAVINGS, "3000", 1);
    final DepositResult b = deposit(opened.id(), "dep-2", SAVINGS, "250", a.session().version());
    final var partialReceipt = reads.receipt(opened.id());
    assertTrue(partialReceipt.partial());
    assertEquals("IN_PROGRESS", partialReceipt.receiptStatus());
    change(
        opened.id(),
        "chg-1",
        "1750",
        b.session().version(),
        cash("MXN-500", 3, "MXN-200", 1, "MXN-50", 1));

    final var receipt = reads.receipt(opened.id());
    final var again = reads.receipt(opened.id());
    assertEquals("COMPLETED", receipt.receiptStatus());
    assertEquals(receipt.deposits().size(), again.deposits().size());
    assertEquals(2, receipt.deposits().size());
    assertEquals(opened.reference(), receipt.receiptNumber());
    assertEquals(3, receipt.change().denominations().size());
    final var summary = receipt.summary();
    assertEquals(new BigDecimal("5000.00"), summary.totalCashReceived());
    assertEquals(new BigDecimal("3250.00"), summary.cashDeposits());
    assertEquals(new BigDecimal("1750.00"), summary.changeReturned());
    assertEquals(new BigDecimal("3250.00"), summary.netPhysicalCash());
    assertEquals(new BigDecimal("3250.00"), summary.bankCashPosition());
    assertEquals(new BigDecimal("3250.00"), summary.nativeCashierInflows());
    assertEquals(0, summary.nativeDifference().signum());
    assertEquals(2, summary.nativeTransactionIds().size());
    assertEquals("RECONCILED", receipt.reconciliationStatus(), receipt.blockers()::toString);
    final var evidence = reads.reconciliation(opened.id()).evidence();
    assertTrue(evidence.stream().allMatch(e -> e.consistent() && e.journalEntryCount() == 2));
    assertEquals(2, nativeCalls.get());
  }

  @Test
  void auditTrailRecordsEveryAcceptedCommand() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    final DepositResult shortfall = deposit(opened.id(), "dep-1", SAVINGS, "1500", 1);
    final Session added =
        tender(opened.id(), "add-1", "500", shortfall.session().version(), cash("MXN-500", 1));
    final DepositResult posted = deposit(opened.id(), "dep-1", SAVINGS, "1500", added.version());
    service.complete(opened.id(), closing("done-1", posted.session().version(), null));
    assertEquals(
        List.of(
            "OPENED", "SHORTFALL", "CASH_ADDED", "DEPOSIT_RESERVED", "DEPOSIT_POSTED", "COMPLETED"),
        jdbc.queryForList(
            "SELECT event_type FROM m_base_teller_deposit_session_event ORDER BY id",
            String.class));
    assertEquals(
        jdbc.queryForObject(
            "SELECT version FROM m_base_teller_deposit_session WHERE id=?",
            Long.class,
            opened.id()),
        jdbc.queryForObject(
            "SELECT MAX(version_after) FROM m_base_teller_deposit_session_event", Long.class));
  }

  @Test
  void databaseConstraintsRejectInconsistentTotals() {
    final Session opened = open("open-1", "1000", cash("MXN-500", 2));
    assertThrows(
        RuntimeException.class,
        () ->
            jdbc.update(
                "UPDATE m_base_teller_deposit_session SET allocated_total=1200 WHERE id=?",
                opened.id()));
    assertThrows(
        RuntimeException.class,
        () ->
            jdbc.update(
                "UPDATE m_base_teller_deposit_session SET status='COMPLETED',"
                    + "completed_on_utc=CURRENT_TIMESTAMP WHERE id=?",
                opened.id()));
    assertEquals(
        7,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_role_permission rp JOIN m_permission p ON p.id=rp.permission_id"
                + " WHERE p.entity_name='BASE_TELLER_DEPOSIT_SESSION'",
            Integer.class));
  }

  // ------------------------------------------------------------------------------- requests

  private Session open(
      final String key, final String amount, final List<Map<String, Object>> cash) {
    return open(key, amount, cash, CLIENT);
  }

  private Session openWith(final String key, final long paymentType) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key);
    body.put("clientId", CLIENT);
    body.put("currencyCode", "MXN");
    body.put("paymentTypeId", paymentType);
    body.put("amount", new BigDecimal("500"));
    body.put("denominations", cash("MXN-500", 1));
    return service.open(GSON.toJson(body));
  }

  private Session open(
      final String key,
      final String amount,
      final List<Map<String, Object>> cash,
      final long client) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key);
    body.put("clientId", client);
    body.put("currencyCode", "MXN");
    body.put("paymentTypeId", CASH);
    body.put("amount", new BigDecimal(amount));
    body.put("denominations", cash);
    return service.open(GSON.toJson(body));
  }

  private Session tender(
      final Long session,
      final String key,
      final String amount,
      final long version,
      final List<Map<String, Object>> cash) {
    return service.addCash(
        session,
        GSON.toJson(
            Map.of(
                "idempotencyKey", key,
                "expectedVersion", version,
                "amount", new BigDecimal(amount),
                "denominations", cash)));
  }

  private DepositResult deposit(
      final Long session,
      final String key,
      final long account,
      final String amount,
      final long version) {
    return service.deposit(session, depositJson(key, account, "CASH", amount, version, null, null));
  }

  private DepositResult checkDeposit(
      final Long session,
      final String key,
      final long version,
      final Map<String, Object>... checks) {
    BigDecimal total = BigDecimal.ZERO;
    for (Map<String, Object> check : checks) {
      total = total.add((BigDecimal) check.get("amount"));
    }
    return service.deposit(
        session,
        depositJson(key, SAVINGS, "CHECK", total.toPlainString(), version, CHECK, List.of(checks)));
  }

  private static String depositJson(
      final String key,
      final long account,
      final String funding,
      final String amount,
      final long version,
      final Long paymentType,
      final List<Map<String, Object>> checks) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key);
    body.put("expectedVersion", version);
    body.put("savingsAccountId", account);
    body.put("fundingType", funding);
    body.put("amount", new BigDecimal(amount));
    if (paymentType != null) body.put("paymentTypeId", paymentType);
    if (checks != null) body.put("checks", checks);
    return GSON.toJson(body);
  }

  private static Map<String, Object> check(
      final String number, final String amount, final String status) {
    final var check = new LinkedHashMap<String, Object>();
    check.put("checkType", "OWN");
    check.put("bank", "Synthetic Bank");
    check.put("checkNumber", number);
    check.put("amount", new BigDecimal(amount));
    if (status != null) check.put("clearingStatus", status);
    return check;
  }

  private Session change(
      final Long session,
      final String key,
      final String amount,
      final long version,
      final List<Map<String, Object>> cash) {
    return service.deliverChange(
        session,
        GSON.toJson(
            Map.of(
                "idempotencyKey", key,
                "expectedVersion", version,
                "amount", new BigDecimal(amount),
                "denominations", cash,
                "confirmed", true)));
  }

  private static String closing(final String key, final Long version, final Boolean confirmed) {
    final var body = new LinkedHashMap<String, Object>();
    body.put("idempotencyKey", key);
    body.put("expectedVersion", version);
    if (confirmed != null) body.put("confirmed", confirmed);
    return GSON.toJson(body);
  }

  private Session retrieve(final Long id) {
    return reads.retrieve(id);
  }

  private static List<Map<String, Object>> cash(final Object... pairs) {
    final List<Map<String, Object>> lines = new ArrayList<>();
    for (int i = 0; i < pairs.length; i += 2) {
      lines.add(Map.of("denominationId", pairs[i], "quantity", pairs[i + 1]));
    }
    return lines;
  }

  private static void assertCode(final String code, final Runnable action) {
    final var error = assertThrows(AbstractPlatformDomainRuleException.class, action::run);
    assertEquals(
        "error.msg.base.teller.deposit.session." + code,
        error.getGlobalisationMessageCode(),
        error.getDefaultUserMessage());
  }

  private List<Object> concurrently(final Callable<Object> a, final Callable<Object> b)
      throws Exception {
    final ExecutorService pool = Executors.newFixedThreadPool(2);
    final CountDownLatch start = new CountDownLatch(1);
    try {
      final List<Future<Object>> futures = new ArrayList<>();
      for (Callable<Object> task : List.of(a, b)) {
        futures.add(
            pool.submit(
                () -> {
                  context();
                  start.await();
                  try {
                    return task.call();
                  } catch (RuntimeException e) {
                    return e;
                  } finally {
                    ThreadLocalContextUtil.reset();
                  }
                }));
      }
      start.countDown();
      final List<Object> results = new ArrayList<>();
      for (Future<Object> future : futures) {
        results.add(future.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  // ------------------------------------------------------------------------------- fakes

  /** The fake native deposit writes what Fineract writes, inside the caller's transaction. */
  private Object post(final CommandWrapper command) {
    final RuntimeException failure = nativeFailure.get();
    final JsonObject json = JsonParser.parseString(command.getJson()).getAsJsonObject();
    final Long transaction =
        nativeEvidence(
            command.getIdempotencyKey(),
            command.getSavingsId() != null ? command.getSavingsId() : command.getEntityId(),
            json.get("transactionAmount").getAsBigDecimal(),
            json.get("paymentTypeId").getAsLong(),
            current.get().getId());
    nativeCalls.incrementAndGet();
    if (failure != null) {
      throw failure;
    }
    final String mode = armCommit.getAndSet(null);
    if (mode != null) {
      transactions.commitFailure.set(mode);
    }
    return new CommandProcessingResultBuilder().withEntityId(transaction).build();
  }

  private Long nativeEvidence(
      final String key,
      final Long account,
      final BigDecimal amount,
      final long paymentType,
      final Long createdBy) {
    final Long detail =
        jdbc.queryForObject(
            "INSERT INTO m_payment_detail(payment_type_id) VALUES (?) RETURNING id",
            Long.class,
            paymentType);
    final Long transaction =
        jdbc.queryForObject(
            "INSERT INTO m_savings_account_transaction(savings_account_id,transaction_type_enum,"
                + "amount,transaction_date,payment_detail_id,created_by) VALUES (?,1,?,?,?,?)"
                + " RETURNING id",
            Long.class,
            account,
            amount,
            businessDate.get(),
            detail,
            createdBy);
    jdbc.update(
        "INSERT INTO acc_gl_journal_entry(savings_transaction_id,type_enum,amount) VALUES"
            + " (?,2,?),(?,1,?)",
        transaction,
        amount,
        transaction,
        amount);
    jdbc.update(
        "INSERT INTO"
            + " m_portfolio_command_source(idempotency_key,status,result_resource_id,result_ids_written,entity_name,action_name)"
            + " VALUES (?,1,?,true,'SAVINGSACCOUNT','DEPOSIT')",
        key,
        transaction);
    return transaction;
  }

  /** Stands in for the existing check deposit workflow, which has its own tests. */
  private Object checkDeposit(final BaseTellerDepositRequest request) {
    final boolean cleared =
        request.funding().checks().stream()
            .allMatch(c -> c.clearingStatus() == BaseTellerCheckClearingStatus.CLEARED);
    Long transaction = null;
    if (cleared) {
      transaction =
          nativeEvidence(
              request.idempotencyKey() + ":deposit",
              request.savingsAccountId(),
              request.funding().amount(),
              request.funding().paymentTypeId(),
              current.get().getId());
    }
    jdbc.update(
        "INSERT INTO"
            + " m_base_teller_deposit(idempotency_key,request_fingerprint,receipt_number,status,"
            + "client_id,savings_account_id,savings_transaction_id,funding_type,amount,currency_code,payment_type_id,operator_id,office_id,teller_id,cashier_id)"
            + " VALUES (?,'x',?,?,?,?,?,'CHECK',?,?,?,?,?,20,30)",
        request.idempotencyKey(),
        "BTD-" + request.idempotencyKey(),
        cleared ? "COMPLETED" : "PENDING_COLLECTION",
        request.clientId(),
        request.savingsAccountId(),
        transaction,
        request.funding().amount(),
        request.funding().currencyCode(),
        request.funding().paymentTypeId(),
        current.get().getId(),
        OFFICE);
    return null;
  }

  private BaseTellerDepositReceiptData receipt(final String number) {
    return jdbc.queryForObject(
        "SELECT"
            + " receipt_number,status,savings_account_id,savings_transaction_id,funding_type,amount,currency_code"
            + " FROM m_base_teller_deposit WHERE receipt_number=?",
        (rs, i) ->
            new BaseTellerDepositReceiptData(
                rs.getString(1),
                BaseTellerDepositStatus.valueOf(rs.getString(2)),
                null,
                CLIENT,
                null,
                rs.getLong(3),
                null,
                null,
                null,
                rs.getObject(4, Long.class),
                BaseTellerFundingType.valueOf(rs.getString(5)),
                rs.getBigDecimal(6),
                rs.getString(7),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(),
                List.of()),
        number);
  }

  private String staleReservation(final Session session, final String key, final String amount) {
    final int sequence =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(sequence_no),0)+1 FROM m_base_teller_deposit_session_allocation",
            Integer.class);
    final String reference = session.reference() + "-D" + sequence;
    final Long deposit =
        jdbc.queryForObject(
            "INSERT INTO"
                + " m_base_teller_deposit(idempotency_key,request_fingerprint,receipt_number,status,"
                + "client_id,savings_account_id,funding_type,amount,currency_code,payment_type_id,operator_id,office_id,teller_id,cashier_id)"
                + " VALUES (?,'x',?,'IN_PROGRESS',?,?,'CASH',?,'MXN',?,100,?,20,30) RETURNING id",
            Long.class,
            reference,
            "BTD-" + reference,
            CLIENT,
            SAVINGS,
            new BigDecimal(amount),
            CASH,
            OFFICE);
    final String fingerprint =
        MultiDepositValidation.fingerprint(
            "DEPOSIT", 100L, session.id(), SAVINGS, "CASH", new BigDecimal(amount), null, null, "");
    jdbc.update(
        "INSERT INTO m_base_teller_deposit_session_allocation(session_id,sequence_no,reference,"
            + "idempotency_key,request_fingerprint,native_idempotency_key,funding_type,"
            + "savings_account_id,amount,status,deposit_id,created_by,created_on_utc) VALUES"
            + " (?,?,?,?,?,?,'CASH',?,?,'RESERVED',?,100,CURRENT_TIMESTAMP - INTERVAL '5 minutes')",
        session.id(),
        sequence,
        reference,
        key,
        fingerprint,
        MultiDepositNativeLedger.nativeKey(reference),
        SAVINGS,
        new BigDecimal(amount),
        deposit);
    jdbc.update(
        "UPDATE m_base_teller_deposit_session SET reserved_total=reserved_total+?,version=version+1"
            + " WHERE id=?",
        new BigDecimal(amount),
        session.id());
    return reference;
  }

  // ------------------------------------------------------------------------------- fixtures

  private void context() {
    ThreadLocalContextUtil.setTenant(
        new FineractPlatformTenant(1L, "default", "Default", "UTC", null));
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, businessDate.get())));
  }

  private static AppUser user(
      final long id, final Long staff, final String hierarchy, final long officeId) {
    final AppUser user = mock(AppUser.class);
    final Office office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(hierarchy);
    when(office.getId()).thenReturn(officeId);
    when(user.getOffice()).thenReturn(office);
    when(user.getId()).thenReturn(id);
    when(user.getStaffId()).thenReturn(staff);
    return user;
  }

  private void schema() {
    for (String ddl :
        List.of(
            "CREATE TABLE m_office(id BIGINT PRIMARY KEY,name VARCHAR(100),hierarchy VARCHAR(100))",
            "CREATE TABLE m_office_operational_profile(office_id BIGINT PRIMARY KEY,status TEXT NOT"
                + " NULL)",
            "CREATE TABLE m_staff(id BIGINT PRIMARY KEY,display_name VARCHAR(100),is_active"
                + " BOOLEAN)",
            "CREATE TABLE m_appuser(id BIGINT PRIMARY KEY,username VARCHAR(100),staff_id BIGINT)",
            "CREATE TABLE m_tellers(id BIGINT PRIMARY KEY,office_id BIGINT,name VARCHAR(100),state"
                + " INT,valid_from DATE,valid_to DATE)",
            "CREATE TABLE m_cashiers(id BIGINT PRIMARY KEY,teller_id BIGINT,staff_id"
                + " BIGINT,start_date DATE,end_date DATE,full_day BOOLEAN,start_time"
                + " VARCHAR(10),end_time VARCHAR(10))",
            "CREATE TABLE m_cashier_reconciliation(id BIGSERIAL PRIMARY KEY,cashier_id BIGINT,"
                + "business_date DATE,currency_code VARCHAR(3))",
            "CREATE TABLE m_client(id BIGINT PRIMARY KEY,account_no VARCHAR(20),display_name"
                + " VARCHAR(100),office_id BIGINT,status_enum INT,legal_form_enum INT)",
            "CREATE TABLE m_savings_product(id BIGINT PRIMARY KEY,name VARCHAR(100),accounting_type"
                + " INT)",
            "CREATE TABLE m_savings_account(id BIGINT PRIMARY KEY,account_no VARCHAR(20),client_id"
                + " BIGINT,product_id BIGINT,status_enum INT,sub_status_enum INT,deposit_type_enum"
                + " INT,currency_code VARCHAR(3),currency_multiplesof INT,group_id BIGINT)",
            "CREATE TABLE m_payment_type(id BIGINT PRIMARY KEY,value VARCHAR(100),is_cash_payment"
                + " BOOLEAN)",
            // Native types: payment_type_id is INT, which the evidence reader must tolerate.
            "CREATE TABLE m_payment_detail(id BIGSERIAL PRIMARY KEY,payment_type_id INT)",
            "CREATE TABLE m_savings_account_transaction(id BIGSERIAL PRIMARY KEY,savings_account_id"
                + " BIGINT,transaction_type_enum INT,amount NUMERIC(19,6),transaction_date"
                + " DATE,is_reversed BOOLEAN NOT NULL DEFAULT false,payment_detail_id"
                + " BIGINT,created_by BIGINT)",
            "CREATE TABLE m_account_transfer_transaction(id BIGSERIAL PRIMARY KEY,"
                + "from_savings_transaction_id BIGINT,to_savings_transaction_id BIGINT)",
            "CREATE TABLE acc_gl_journal_entry(id BIGSERIAL PRIMARY KEY,savings_transaction_id"
                + " BIGINT,type_enum INT,amount NUMERIC(19,6),reversed BOOLEAN NOT NULL DEFAULT"
                + " false)",
            "CREATE TABLE m_portfolio_command_source(id BIGSERIAL PRIMARY KEY,idempotency_key"
                + " VARCHAR(100) UNIQUE,status INT,result_resource_id BIGINT,result_ids_written"
                + " BOOLEAN,entity_name VARCHAR(100),action_name VARCHAR(100))",
            "CREATE TABLE m_organisation_currency(code VARCHAR(3) PRIMARY KEY,decimal_places INT)",
            "CREATE TABLE m_service_payment_denomination(id BIGSERIAL PRIMARY KEY,identifier"
                + " VARCHAR(100),currency_code VARCHAR(3),value NUMERIC(19,6),denomination_type"
                + " VARCHAR(10),active BOOLEAN)",
            "CREATE TABLE m_cash_exchange_mutex(id BIGINT PRIMARY KEY)",
            "CREATE TABLE m_base_teller_deposit(id BIGSERIAL PRIMARY KEY,idempotency_key"
                + " VARCHAR(100) UNIQUE,request_fingerprint VARCHAR(64),receipt_number VARCHAR(100)"
                + " UNIQUE,status VARCHAR(30),failure_message VARCHAR(1000),client_id"
                + " BIGINT,savings_account_id BIGINT,savings_transaction_id BIGINT,funding_type"
                + " VARCHAR(20),amount NUMERIC(19,6),currency_code VARCHAR(3),payment_type_id"
                + " BIGINT,operator_id BIGINT,office_id BIGINT,teller_id BIGINT,cashier_id"
                + " BIGINT,created_on_utc TIMESTAMP DEFAULT CURRENT_TIMESTAMP,completed_on_utc"
                + " TIMESTAMP)",
            "CREATE TABLE m_permission(id BIGSERIAL PRIMARY KEY,grouping VARCHAR(45),code"
                + " VARCHAR(100) UNIQUE,entity_name VARCHAR(100),action_name"
                + " VARCHAR(100),can_maker_checker BOOLEAN)",
            "CREATE TABLE m_role(id BIGSERIAL PRIMARY KEY,name VARCHAR(100))",
            "CREATE TABLE m_role_permission(role_id BIGINT,permission_id BIGINT)",
            // Fineract creates the built-in role before any module changelog runs.
            "INSERT INTO m_role(name) VALUES ('Super user')")) {
      jdbc.execute(ddl);
    }
  }

  private void migrate() throws Exception {
    try (var connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final var db =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var liquibase =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/115-base-teller-multi-deposit-session.xml",
              new ClassLoaderResourceAccessor(),
              db)) {
        liquibase.update(new Contexts(), new LabelExpression());
      }
    }
  }

  private void seed() {
    for (String dml :
        List.of(
            "INSERT INTO m_office VALUES (1,'Head','.'),(2,'Branch','.2.'),(3,'Other','.3.')",
            "INSERT INTO m_staff VALUES (10,'Teller A',true),(11,'Teller"
                + " B',true),(12,'Foreign',true)",
            "INSERT INTO m_appuser VALUES"
                + " (100,'teller-a',10),(101,'teller-b',11),(102,'supervisor',NULL),"
                + "(103,'foreign',12),(104,'read-only',10)",
            "INSERT INTO m_tellers VALUES"
                + " (20,2,'Counter',300,NULL,NULL),(21,3,'Remote',300,NULL,NULL)",
            "INSERT INTO m_cashiers VALUES (30,20,10,NULL,NULL,true,NULL,NULL),"
                + "(31,20,11,NULL,NULL,true,NULL,NULL),(32,21,12,NULL,NULL,true,NULL,NULL)",
            "INSERT INTO m_client VALUES"
                + " (40,'000040','Owner',2,300,1),(41,'000041','Other',2,300,1),"
                + "(42,'000042','Elsewhere',3,300,2)",
            "INSERT INTO m_savings_product VALUES (50,'Savings',2),(51,'Term',2)",
            "INSERT INTO m_savings_account VALUES (60,'SA60',40,50,300,NULL,100,'MXN',NULL,NULL),"
                + "(61,'FD61',40,51,300,NULL,200,'MXN',NULL,NULL),"
                + "(62,'SA62',41,50,300,NULL,100,'MXN',NULL,NULL),"
                + "(63,'SA63',40,50,300,NULL,100,'USD',NULL,NULL),"
                + "(64,'SA64',40,50,300,500,100,'MXN',NULL,NULL)",
            "INSERT INTO m_payment_type VALUES (70,'Cash',true),(71,'Check',false)",
            "INSERT INTO m_organisation_currency VALUES ('MXN',2),('USD',2)",
            "INSERT INTO"
                + " m_service_payment_denomination(identifier,currency_code,value,denomination_type,active)"
                + " VALUES"
                + " ('MXN-500','MXN',500,'BANKNOTE',true),('MXN-200','MXN',200,'BANKNOTE',true),"
                + "('MXN-100','MXN',100,'BANKNOTE',true),('MXN-50','MXN',50,'BANKNOTE',true),"
                + "('MXN-10','MXN',10,'COIN',true)",
            "INSERT INTO m_cash_exchange_mutex VALUES (1)")) {
      jdbc.execute(dml);
    }
  }

  /**
   * Lets a test lose a commit before ("LOST") or after ("RESPONSE_LOST") the database applies it.
   */
  static final class FlakyTransactionManager extends DataSourceTransactionManager {
    final AtomicReference<String> commitFailure = new AtomicReference<>();

    FlakyTransactionManager(final javax.sql.DataSource dataSource) {
      super(dataSource);
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) {
      final String mode = commitFailure.getAndSet(null);
      if ("LOST".equals(mode)) {
        super.doRollback(status);
        throw new TransactionSystemException("Connection reset during commit");
      }
      super.doCommit(status);
      if ("RESPONSE_LOST".equals(mode)) {
        throw new TransactionSystemException("Connection reset after commit");
      }
    }
  }
}
