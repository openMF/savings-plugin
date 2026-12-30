/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.TimeZone;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.AcquisitionBoardData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.Channel;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DepositType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.SourceStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.StageStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TransactionData;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.AcquisitionStageData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class AcquisitionBoardReadPlatformServiceIntegrationTest {

  private static final Long TEST_APP_USER_ID = 7L;

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static JdbcTemplate jdbc;
  private AcquisitionBoardReadPlatformService service;
  private List<Snapshot> opportunities;

  @BeforeAll
  static void createSchema() {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute(
        "CREATE TABLE m_office (id BIGINT PRIMARY KEY, hierarchy VARCHAR(100) NOT NULL,"
            + " name VARCHAR(100))");
    jdbc.execute("CREATE TABLE m_appuser (id BIGINT PRIMARY KEY, username VARCHAR(100))");
    jdbc.execute(
        "CREATE TABLE m_client (id BIGINT PRIMARY KEY, office_id BIGINT NOT NULL,"
            + " transfer_to_office_id BIGINT, legal_form_enum INTEGER)");
    jdbc.execute(
        "CREATE TABLE m_savings_account (id BIGINT PRIMARY KEY, client_id BIGINT,"
            + " status_enum INTEGER NOT NULL, currency_code VARCHAR(3), approvedon_date DATE,"
            + " approvedon_userid BIGINT, activatedon_date DATE, activatedon_userid BIGINT,"
            + " account_no VARCHAR(20), deposit_type_enum INTEGER NOT NULL DEFAULT 100,"
            + " product_id BIGINT, field_officer_id BIGINT,"
            + " account_balance_derived DECIMAL(19,6) NOT NULL DEFAULT 0,"
            + " on_hold_funds_derived DECIMAL(19,6), total_savings_amount_on_hold DECIMAL(19,6))");
    for (String table : new String[] {"m_savings_product", "m_tellers"}) {
      jdbc.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, name VARCHAR(100))");
    }
    jdbc.execute("CREATE TABLE m_staff (id BIGINT PRIMARY KEY, display_name VARCHAR(100))");
    jdbc.execute("CREATE TABLE m_cashiers (id BIGINT PRIMARY KEY, staff_id BIGINT)");
    jdbc.execute("CREATE TABLE m_payment_type (id BIGINT PRIMARY KEY, value VARCHAR(100))");
    jdbc.execute("CREATE TABLE m_payment_detail (id BIGINT PRIMARY KEY, payment_type_id BIGINT)");
    jdbc.execute(
        "CREATE TABLE m_account_transfer_transaction (id BIGINT PRIMARY KEY,"
            + " from_savings_transaction_id BIGINT, to_savings_transaction_id BIGINT)");
    final String operation =
        " (id BIGINT PRIMARY KEY, %s BIGINT, %s BIGINT, teller_id BIGINT, cashier_id BIGINT,"
            + " office_id BIGINT)";
    jdbc.execute(
        "CREATE TABLE m_base_teller_deposit"
            + operation.formatted("savings_transaction_id", "savings_account_id"));
    jdbc.execute(
        "CREATE TABLE m_base_teller_savings_opening"
            + operation.formatted("initial_deposit_transaction_id", "savings_account_id"));
    jdbc.execute(
        "CREATE TABLE m_base_teller_withdrawal"
            + operation.formatted("savings_transaction_id", "account_id"));
    jdbc.execute(
        "CREATE TABLE m_prospect_registration (id BIGINT PRIMARY KEY, client_id BIGINT,"
            + " registration_status VARCHAR(50) NOT NULL, created_on_utc TIMESTAMP NOT NULL,"
            + " last_modified_on_utc TIMESTAMP NOT NULL, last_modified_by BIGINT)");
    jdbc.execute(
        "CREATE TABLE m_prospect_stage_event (id BIGINT PRIMARY KEY, case_id BIGINT NOT NULL,"
            + " sequence_no BIGINT NOT NULL, stage_code VARCHAR(100) NOT NULL,"
            + " new_status VARCHAR(50) NOT NULL, occurred_on_utc TIMESTAMP NOT NULL,"
            + " recorded_on_utc TIMESTAMP NOT NULL, actor_id BIGINT, source VARCHAR(100) NOT NULL,"
            + " source_reference VARCHAR(255), reason VARCHAR(500))");
    jdbc.execute(
        "CREATE TABLE m_savings_account_transaction (id BIGINT PRIMARY KEY,"
            + " savings_account_id BIGINT NOT NULL, office_id BIGINT NOT NULL,"
            + " transaction_type_enum INTEGER NOT NULL,"
            + " transaction_date DATE NOT NULL, amount DECIMAL(19,6) NOT NULL,"
            + " is_reversed BOOLEAN NOT NULL, is_reversal BOOLEAN NOT NULL DEFAULT false,"
            + " payment_detail_id BIGINT, running_balance_derived DECIMAL(19,6),"
            + " created_date TIMESTAMP NOT NULL,"
            + " submitted_on_date DATE NOT NULL, created_by BIGINT NOT NULL,"
            + " last_modified_by BIGINT NOT NULL, created_on_utc TIMESTAMP WITH TIME ZONE NOT NULL,"
            + " last_modified_on_utc TIMESTAMP WITH TIME ZONE NOT NULL,"
            + " FOREIGN KEY (savings_account_id) REFERENCES m_savings_account(id),"
            + " FOREIGN KEY (office_id) REFERENCES m_office(id),"
            + " FOREIGN KEY (created_by) REFERENCES m_appuser(id),"
            + " FOREIGN KEY (last_modified_by) REFERENCES m_appuser(id))");
  }

  @BeforeEach
  void setUp() {
    jdbc.execute(
        "TRUNCATE m_savings_account_transaction, m_prospect_stage_event,"
            + " m_prospect_registration, m_savings_account, m_client, m_appuser, m_office,"
            + " m_savings_product, m_tellers, m_staff, m_cashiers, m_payment_type,"
            + " m_payment_detail, m_account_transfer_transaction, m_base_teller_deposit,"
            + " m_base_teller_savings_opening, m_base_teller_withdrawal");
    jdbc.update("INSERT INTO m_office (id, hierarchy) VALUES (?, ?)", 1L, ".");
    jdbc.update("INSERT INTO m_office (id, hierarchy) VALUES (?, ?)", 2L, ".1.");
    jdbc.update("INSERT INTO m_office (id, hierarchy) VALUES (?, ?)", 3L, ".1.2.");
    jdbc.update("INSERT INTO m_office (id, hierarchy) VALUES (?, ?)", 9L, ".9.");
    jdbc.update("INSERT INTO m_appuser VALUES (?, ?)", TEST_APP_USER_ID, "commercial.user");
    jdbc.update("INSERT INTO m_appuser VALUES (?, ?)", 8L, "compliance.user");
    jdbc.update("INSERT INTO m_client VALUES (?, ?, ?, 1)", 10L, 2L, null);
    jdbc.update("INSERT INTO m_client VALUES (?, ?, ?, 1)", 11L, 3L, null);
    jdbc.update("INSERT INTO m_client VALUES (?, ?, ?, 1)", 99L, 9L, null);
    insertAccount(20L, 10L, 100, null, null);
    insertAccount(21L, 11L, 100, null, null);
    insertAccount(99L, 99L, 100, null, null);

    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final Office office = mock(Office.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".1.");
    final NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
    @SuppressWarnings("unchecked")
    final ObjectProvider<AcquisitionProjectionReader> readers = mock(ObjectProvider.class);
    when(readers.getIfAvailable()).thenReturn(scope -> opportunities);
    opportunities = List.of();
    service =
        new AcquisitionBoardReadPlatformServiceImpl(
            named,
            context,
            new AcquisitionTransactionReader(named),
            new AcquisitionProjectionService(readers),
            mock(EnrollmentFileAccessLog.class));
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder()
            .tenantIdentifier("tenant-a")
            .timezoneId("America/Mexico_City")
            .build());
  }

  @AfterEach
  void clearTenant() {
    ThreadLocalContextUtil.reset();
  }

  @Test
  void noAcquisitionHistoryReturnsCurrentOnboardingAndFivePendingStages() {
    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertEquals("ONBOARDING", board.currentStage());
    assertNull(board.prospectId());
    assertEquals(6, board.stages().size());
    assertEquals(6, board.stages().stream().map(AcquisitionStageData::code).distinct().count());
    assertEquals("CURRENT", stage(board, "ONBOARDING").status());
    assertEquals(
        5, board.stages().stream().filter(stage -> "PENDING".equals(stage.status())).count());
    assertEquals("NOT_RECORDED", stage(board, "COMPLIANCE").details().sourceStatus());
    assertNull(stage(board, "COMPLIANCE").completedOn());
    assertEquals("NOT_POSTED", stage(board, "WITHDRAWAL").details().sourceStatus());
    assertNull(stage(board, "WITHDRAWAL").details().transactionId());
  }

  @Test
  void partialHistoryUsesExplicitEventsAndSavingsLifecycleDatesAndActors() {
    insertProspect(30L, 10L, "COMPLETED", "2026-09-01 08:00:00", 7L);
    insertEvent(40L, 30L, 1L, "COMPLIANCE", "COMPLETED", "2026-09-02 09:30:00", 8L);
    updateAccountLifecycle(20L, 200, "2026-09-03", 7L, null, null);

    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertEquals(30L, board.prospectId());
    assertEquals("ACTIVATION", board.currentStage());
    assertNull(stage(board, "ONBOARDING").completedOn());
    assertEquals("2026-09-02T09:30Z", stage(board, "COMPLIANCE").completedOn());
    assertEquals("compliance.user", stage(board, "COMPLIANCE").details().actorName());
    assertEquals("2026-09-03", stage(board, "APPROVAL").completedOn());
    assertEquals("commercial.user", stage(board, "APPROVAL").details().actorName());
    assertEquals("CURRENT", stage(board, "ACTIVATION").status());
  }

  @Test
  @ResourceLock(Resources.TIME_ZONE)
  void prospectCompletionTimestampIsIndependentOfJvmTimeZone() {
    insertProspect(30L, 10L, "COMPLETED", "2026-09-01 08:00:00", 7L);
    insertEvent(40L, 30L, 1L, "COMPLIANCE", "COMPLETED", "2026-09-02 09:30:00", 8L);

    final TimeZone originalTimeZone = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
      final AcquisitionBoardData board = service.retrieve(10L, 20L);
      assertEquals("2026-09-02T09:30Z", stage(board, "COMPLIANCE").completedOn());
    } finally {
      TimeZone.setDefault(originalTimeZone);
    }
  }

  @Test
  void fullyCompletedBoardUsesOnlyPostedNonReversedTransactions() {
    insertProspect(30L, 10L, "COMPLETED", "2026-09-01 08:00:00", 7L);
    insertEvent(40L, 30L, 1L, "COMPLIANCE", "COMPLETED", "2026-09-02 09:30:00", 8L);
    updateAccountLifecycle(20L, 300, "2026-09-03", 7L, "2026-09-04", 7L);
    insertTransaction(
        50L,
        20L,
        SavingsAccountTransactionType.DEPOSIT,
        "2026-09-05",
        "9007199254740.123456",
        false);
    insertTransaction(
        51L, 20L, SavingsAccountTransactionType.WITHDRAWAL, "2026-09-06", "25.00", false);
    insertTransaction(
        52L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-01", "999.00", true);
    insertTransaction(
        53L, 20L, SavingsAccountTransactionType.WITHDRAWAL, "2026-09-01", "999.00", true);
    insertTransaction(
        54L, 21L, SavingsAccountTransactionType.WITHDRAWAL, "2026-09-02", "100.00", false);
    insertTransaction(
        55L, 20L, SavingsAccountTransactionType.WITHDRAWAL, "2026-09-03", "999.00", false);
    jdbc.update("UPDATE m_savings_account_transaction SET is_reversal = true WHERE id = ?", 55L);

    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertNull(board.currentStage());
    assertEquals(
        6, board.stages().stream().filter(stage -> "COMPLETED".equals(stage.status())).count());
    assertEquals("2026-09-05", stage(board, "DEPOSIT").completedOn());
    assertEquals(50L, stage(board, "DEPOSIT").details().transactionId());
    assertEquals(
        new BigDecimal("9007199254740.123456"), stage(board, "DEPOSIT").details().amount());
    assertEquals("9007199254740.123456", stage(board, "DEPOSIT").details().amountExact());
    assertEquals("2026-09-06", stage(board, "WITHDRAWAL").completedOn());
    assertEquals(51L, stage(board, "WITHDRAWAL").details().transactionId());
    assertEquals("USD", stage(board, "WITHDRAWAL").details().currencyCode());
  }

  @Test
  void explicitRejectedStateIsPreservedAndLaterStagesRemainPending() {
    insertProspect(30L, 10L, "COMPLETED", "2026-09-01 08:00:00", 7L);
    insertEvent(40L, 30L, 1L, "COMPLIANCE", "REJECTED", "2026-09-02 09:30:00", 8L);

    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertEquals("COMPLIANCE", board.currentStage());
    assertEquals("REJECTED", stage(board, "COMPLIANCE").status());
    assertEquals("PENDING", stage(board, "APPROVAL").status());
  }

  @ParameterizedTest
  @CsvSource({"400,WITHDRAWN", "500,REJECTED"})
  void anApplicationThatEndedBeforeItsApprovalWasNeitherApprovedNorActivated(
      final int status, final String expected) {
    updateAccountLifecycle(20L, status, null, null, null, null);

    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertEquals(expected, stage(board, "APPROVAL").status());
    assertEquals("PENDING", stage(board, "ACTIVATION").status());
    assertEquals(
        StageStatus.BLOCKED,
        board.dashboard().stages().get(AcquisitionStageCode.ACTIVATION.ordinal()).status());
  }

  @Test
  void invalidMissingMismatchedAndOutOfHierarchyIdentifiersFail() {
    assertThrows(GeneralPlatformDomainRuleException.class, () -> service.retrieve(0L, 20L));
    assertThrows(ClientNotFoundException.class, () -> service.retrieve(777L, 20L));
    assertThrows(SavingsAccountNotFoundException.class, () -> service.retrieve(10L, 777L));
    assertThrows(GeneralPlatformDomainRuleException.class, () -> service.retrieve(10L, 21L));
    assertThrows(ClientNotFoundException.class, () -> service.retrieve(99L, 99L));
  }

  @Test
  void multipleClientProspectsAreRejectedAsAmbiguousRatherThanGuessed() {
    insertProspect(30L, 10L, "COMPLETED", "2026-09-01 08:00:00", 7L);
    insertProspect(31L, 10L, "IN_PROGRESS", "2026-09-02 08:00:00", 7L);

    final AcquisitionBoardData board = service.retrieve(10L, 20L);

    assertNull(board.prospectId());
    assertEquals("AMBIGUOUS", stage(board, "ONBOARDING").status());
    assertEquals("AMBIGUOUS", stage(board, "COMPLIANCE").status());
    assertNull(stage(board, "ONBOARDING").completedOn());
    // The transactions of the account do not depend on the prospect.
    assertEquals("PENDING", stage(board, "DEPOSIT").status());
  }

  @Test
  void tellerIsShownOnlyForTransactionsWithABaseTellerRecord() {
    updateAccountLifecycle(20L, 300, "2026-09-03", 7L, "2026-09-04", 7L);
    jdbc.update("INSERT INTO m_tellers VALUES (1, 'Caja Sur')");
    jdbc.update("INSERT INTO m_staff VALUES (1, 'M. Ortiz')");
    jdbc.update("INSERT INTO m_cashiers VALUES (1, 1)");
    jdbc.update("UPDATE m_office SET name = 'South' WHERE id = 3");
    jdbc.update("INSERT INTO m_payment_type VALUES (1, 'Cash')");
    jdbc.update("INSERT INTO m_payment_detail VALUES (1, 1)");
    insertTransaction(
        50L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-05", "100.10", false);
    insertTransaction(
        51L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-06", "200.20", false);
    insertTransaction(
        52L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-07", "300.30", false);
    insertTransaction(
        53L, 20L, SavingsAccountTransactionType.WITHDRAWAL, "2026-09-08", "50.05", false);
    // Cash paid in according to its payment type, but not at a teller of Mifos.
    jdbc.update(
        "UPDATE m_savings_account_transaction SET payment_detail_id = 1,"
            + " running_balance_derived = 100.10 WHERE id = 50");
    jdbc.update("INSERT INTO m_account_transfer_transaction VALUES (1, 999, 51)");
    jdbc.update("INSERT INTO m_base_teller_deposit VALUES (1, 52, 20, 1, 1, 3)");
    jdbc.update("INSERT INTO m_base_teller_withdrawal VALUES (1, 53, 20, 1, 1, 3)");
    // A record of another account with the same transaction proves nothing about this one.
    jdbc.update("INSERT INTO m_base_teller_deposit VALUES (2, 51, 21, 1, 1, 3)");

    final var operations = service.retrieve(10L, 20L).dashboard().operations();

    assertEquals(3, operations.depositCount());
    assertEquals("600.600000", operations.totalDeposits());
    assertEquals("50.050000", operations.totalWithdrawals());
    assertEquals(
        List.of(53L, 52L, 51L, 50L),
        operations.recent().stream().map(TransactionData::transactionId).toList());
    final var counter = operations.firstDeposit();
    assertNull(counter.channel());
    assertNull(counter.teller());
    assertEquals("Cash", counter.paymentType());
    assertEquals("100.100000", counter.runningBalance());
    assertEquals(Channel.ACCOUNT_TRANSFER, operations.recent().get(2).channel());
    assertNull(operations.recent().get(2).cashier());
    final var teller = operations.recent().get(1);
    assertEquals(Channel.TELLER, teller.channel());
    assertEquals("Caja Sur", teller.teller());
    assertEquals("M. Ortiz", teller.cashier());
    assertEquals("South", teller.branch());
    assertNull(teller.runningBalance());
    assertEquals(Channel.TELLER, operations.firstWithdrawal().channel());
  }

  @Test
  void milestonesMoveToTheNextValidTransactionWhenTheFirstOneIsReversed() {
    updateAccountLifecycle(20L, 300, "2026-09-03", 7L, "2026-09-04", 7L);
    insertTransaction(
        50L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-05", "10.00", false);
    insertTransaction(
        51L, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-06", "20.00", false);
    insertTransaction(
        52L, 20L, SavingsAccountTransactionType.INTEREST_POSTING, "2026-09-01", "1.00", false);
    insertTransaction(
        53L, 20L, SavingsAccountTransactionType.PAY_CHARGE, "2026-09-01", "1.00", false);
    assertEquals(
        50L, service.retrieve(10L, 20L).dashboard().operations().firstDeposit().transactionId());

    jdbc.update("UPDATE m_savings_account_transaction SET is_reversed = true WHERE id = 50");
    final AcquisitionBoardData reversedOnce = service.retrieve(10L, 20L);
    assertEquals(51L, reversedOnce.dashboard().operations().firstDeposit().transactionId());
    assertEquals(51L, stage(reversedOnce, "DEPOSIT").details().transactionId());
    assertEquals("20.000000", reversedOnce.dashboard().operations().totalDeposits());

    jdbc.update("UPDATE m_savings_account_transaction SET is_reversed = true WHERE id = 51");
    final AcquisitionBoardData none = service.retrieve(10L, 20L);
    assertNull(none.dashboard().operations().firstDeposit());
    assertEquals("0", none.dashboard().operations().totalDeposits());
    assertEquals("NOT_POSTED", stage(none, "DEPOSIT").details().sourceStatus());
  }

  @Test
  void onlyTheLatestTransactionsAreListedButAllAreCounted() {
    updateAccountLifecycle(20L, 300, "2026-09-03", 7L, "2026-09-04", 7L);
    for (long id = 100; id < 115; id++) {
      insertTransaction(
          id, 20L, SavingsAccountTransactionType.DEPOSIT, "2026-09-05", "1.00", false);
    }

    final var operations = service.retrieve(10L, 20L).dashboard().operations();

    assertEquals(AcquisitionTransactionReader.MAX_RECENT, operations.recent().size());
    assertEquals(114L, operations.recent().getFirst().transactionId());
    assertEquals(100L, operations.firstDeposit().transactionId());
    assertEquals(15, operations.depositCount());
  }

  @Test
  void accountSummaryHasExactBalancesAndTheLegalFormOfTheClient() {
    updateAccountLifecycle(20L, 300, "2026-09-03", 7L, "2026-09-04", 7L);
    jdbc.update("INSERT INTO m_savings_product VALUES (1, 'UltraTasas')");
    jdbc.update("INSERT INTO m_staff VALUES (2, 'Luis Torres')");
    jdbc.update("UPDATE m_office SET name = 'South' WHERE id = 2");
    jdbc.update("UPDATE m_client SET legal_form_enum = 2 WHERE id = 10");
    jdbc.update(
        "UPDATE m_savings_account SET account_no = '000000047', deposit_type_enum = 200,"
            + " product_id = 1, field_officer_id = 2, account_balance_derived = 9007199254740.123456,"
            + " on_hold_funds_derived = 0.000006, total_savings_amount_on_hold = 40.123450"
            + " WHERE id = 20");

    final var account = service.retrieve(10L, 20L).dashboard().account();

    assertEquals("000000047", account.accountNumber());
    assertEquals("UltraTasas", account.productName());
    assertEquals(DepositType.FIXED_DEPOSIT, account.depositType());
    assertEquals("ACTIVE", account.status());
    assertEquals("2026-09-04", account.activatedOn());
    assertEquals("South", account.branch());
    assertEquals("Luis Torres", account.assignedExecutive());
    assertEquals(LegalForm.ENTITY, account.legalForm());
    assertEquals("9007199254740.123456", account.balance());
    assertEquals("9007199254700.000000", account.availableBalance());
  }

  @Test
  void anOpportunityOfTheClientIsShownOnlyOnTheAccountItIsLinkedTo() {
    insertAccount(22L, 10L, 100, null, null);
    opportunities =
        List.of(AcquisitionFixtures.snapshot(PipelineState.WON).observedAt(Instant.now()).build());

    final var linked = service.retrieve(10L, 20L).dashboard();
    assertEquals(SourceStatus.AVAILABLE, linked.sourceStatus());
    assertEquals("SOL-26-05031", linked.applicationId());

    final var other = service.retrieve(10L, 22L).dashboard();
    assertEquals(SourceStatus.NOT_LINKED, other.sourceStatus());
    assertNull(other.applicationId());
    assertEquals(FileIndexStatus.UNKNOWN, service.retrieveFileIndex(10L, 22L).status());
    assertThrows(
        GeneralPlatformDomainRuleException.class, () -> service.retrieveFileIndex(10L, 21L));
    assertThrows(ClientNotFoundException.class, () -> service.retrieveFileIndex(99L, 99L));
  }

  private void insertAccount(
      final Long accountId,
      final Long clientId,
      final int status,
      final String approvedOn,
      final String activatedOn) {
    jdbc.update(
        "INSERT INTO m_savings_account"
            + " (id, client_id, status_enum, currency_code, approvedon_date, activatedon_date)"
            + " VALUES (?, ?, ?, 'USD', CAST(? AS DATE), CAST(? AS DATE))",
        accountId,
        clientId,
        status,
        approvedOn,
        activatedOn);
  }

  private void updateAccountLifecycle(
      final Long accountId,
      final int status,
      final String approvedOn,
      final Long approvedBy,
      final String activatedOn,
      final Long activatedBy) {
    jdbc.update(
        "UPDATE m_savings_account SET status_enum = ?, approvedon_date = CAST(? AS DATE),"
            + " approvedon_userid = ?, activatedon_date = CAST(? AS DATE),"
            + " activatedon_userid = ? WHERE id = ?",
        status,
        approvedOn,
        approvedBy,
        activatedOn,
        activatedBy,
        accountId);
  }

  private void insertProspect(
      final Long id,
      final Long clientId,
      final String status,
      final String modifiedOn,
      final Long actorId) {
    jdbc.update(
        "INSERT INTO m_prospect_registration"
            + " (id, client_id, registration_status, created_on_utc, last_modified_on_utc,"
            + " last_modified_by) VALUES (?, ?, ?, CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP), ?)",
        id,
        clientId,
        status,
        modifiedOn,
        modifiedOn,
        actorId);
  }

  private void insertEvent(
      final Long id,
      final Long caseId,
      final Long sequence,
      final String stage,
      final String status,
      final String occurredOn,
      final Long actorId) {
    jdbc.update(
        "INSERT INTO m_prospect_stage_event"
            + " (id, case_id, sequence_no, stage_code, new_status, occurred_on_utc,"
            + " recorded_on_utc, actor_id, source, source_reference, reason)"
            + " VALUES (?, ?, ?, ?, ?, CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP), ?,"
            + " 'OPERATIONS', ?, null)",
        id,
        caseId,
        sequence,
        stage,
        status,
        occurredOn,
        occurredOn,
        actorId,
        "event-" + id);
  }

  private void insertTransaction(
      final Long id,
      final Long accountId,
      final SavingsAccountTransactionType type,
      final String date,
      final String amount,
      final boolean reversed) {
    jdbc.update(
        "INSERT INTO m_savings_account_transaction"
            + " (id, savings_account_id, office_id, transaction_type_enum, is_reversed,"
            + " transaction_date, amount, created_date, submitted_on_date, created_by,"
            + " last_modified_by, created_on_utc, last_modified_on_utc)"
            + " SELECT ?, sa.id, c.office_id, ?, ?, CAST(? AS DATE),"
            + " CAST(? AS DECIMAL(19,6)), CAST(? AS TIMESTAMP), CAST(? AS DATE), ?, ?,"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP"
            + " FROM m_savings_account sa"
            + " JOIN m_client c ON c.id = sa.client_id"
            + " WHERE sa.id = ?",
        id,
        type.getValue(),
        reversed,
        date,
        amount,
        date + " 00:00:00",
        date,
        TEST_APP_USER_ID,
        TEST_APP_USER_ID,
        accountId);
  }

  private AcquisitionStageData stage(final AcquisitionBoardData board, final String code) {
    return board.stages().stream()
        .filter(stage -> code.equals(stage.code()))
        .findFirst()
        .orElseThrow();
  }
}
