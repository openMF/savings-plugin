package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.data.CashAllocationDayStatus;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationTellerData;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** WEB-1747: the day state the cash allocation context reports, against the real schema. */
@Testcontainers
class CashAllocationDayStateReaderIntegrationTest {

  private static final String CHANGELOG =
      "db/changelog/tenant/module/savings/parts/061-create-cash-allocation-schema.xml";
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 18);
  private static final List<String> CATALOG = List.of("bill-100", "bill-50", "coin-1");

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private CashExchangeInventory inventory;
  private CashAllocationDayStateReader reader;

  @BeforeEach
  void setUp() throws Exception {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbcTemplate = new JdbcTemplate(dataSource);
    for (String table :
        List.of(
            "m_cash_allocation_denomination",
            "m_cash_allocation",
            "m_cashier_reconciliation",
            "m_role_permission",
            "m_permission",
            "m_role",
            "m_cashiers",
            "m_tellers",
            "m_appuser",
            "m_office",
            "m_currency",
            "databasechangelog",
            "databasechangeloglock"))
      jdbcTemplate.execute("DROP TABLE IF EXISTS " + table);
    jdbcTemplate.execute("CREATE TABLE m_office (id BIGINT PRIMARY KEY)");
    jdbcTemplate.execute("CREATE TABLE m_appuser (id BIGINT PRIMARY KEY)");
    jdbcTemplate.execute("CREATE TABLE m_currency (code VARCHAR(3) PRIMARY KEY)");
    jdbcTemplate.execute(
        "CREATE TABLE m_tellers (id BIGINT PRIMARY KEY, office_id BIGINT, name VARCHAR(100),"
            + " state SMALLINT, valid_from DATE, valid_to DATE)");
    jdbcTemplate.execute(
        "CREATE TABLE m_cashiers (id BIGINT PRIMARY KEY, teller_id BIGINT, start_date DATE,"
            + " end_date DATE)");
    jdbcTemplate.execute(
        "CREATE TABLE m_cashier_reconciliation (id BIGSERIAL PRIMARY KEY, cashier_id BIGINT,"
            + " business_date DATE, currency_code VARCHAR(3))");
    jdbcTemplate.execute(
        "CREATE TABLE m_permission (id BIGSERIAL PRIMARY KEY, grouping VARCHAR(100),"
            + " code VARCHAR(100) UNIQUE, entity_name VARCHAR(100), action_name VARCHAR(100),"
            + " can_maker_checker BOOLEAN)");
    jdbcTemplate.execute("CREATE TABLE m_role (id BIGSERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role_permission (role_id BIGINT, permission_id BIGINT,"
            + " UNIQUE(role_id, permission_id))");
    jdbcTemplate.update("INSERT INTO m_office VALUES (1),(2)");
    jdbcTemplate.update("INSERT INTO m_appuser VALUES (1)");
    jdbcTemplate.update("INSERT INTO m_currency VALUES ('MXN'),('USD')");
    jdbcTemplate.update("INSERT INTO m_role (name) VALUES ('Super user')");
    // Caja 01 and 02 are staffed; Caja 03 is active but its only cashier ended yesterday; Caja 04
    // is inactive; Caja 05 belongs to another office.
    jdbcTemplate.update(
        "INSERT INTO m_tellers VALUES (1,1,'Caja 01',300,NULL,NULL),(2,1,'Caja 02',300,NULL,NULL),"
            + "(3,1,'Caja 03',300,NULL,NULL),(4,1,'Caja 04',400,NULL,NULL),"
            + "(5,2,'Caja 05',300,NULL,NULL)");
    jdbcTemplate.update(
        "INSERT INTO m_cashiers VALUES (10,1,NULL,NULL),(11,2,?,NULL),(12,3,NULL,?)",
        TODAY.minusDays(30),
        TODAY.minusDays(1));

    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final Database database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)
          .update(new Contexts(), new LabelExpression());
    }

    inventory = mock(CashExchangeInventory.class);
    reader = new CashAllocationDayStateReader(jdbcTemplate, inventory);
  }

  @Test
  void vaultIsOpenedOnlyByACompletedOpeningForTheSameCurrency() {
    assertFalse(reader.vaultOpened(1L, TODAY, "MXN"));

    openVault("MXN");

    assertTrue(reader.vaultOpened(1L, TODAY, "MXN"));
    assertTrue(reader.vaultOpened(1L, TODAY, "mxn"));
    assertFalse(reader.vaultOpened(1L, TODAY, "USD"));
    assertFalse(reader.vaultOpened(1L, TODAY.plusDays(1), "MXN"));
    assertFalse(reader.vaultOpened(2L, TODAY, "MXN"));
  }

  @Test
  void vaultHoldingsSubtractHeadCashierAllocationsAndListTheWholeCatalog() {
    openVault("MXN");
    final long head = allocation("head", "HEAD_CASHIER_ALLOCATION", "CASHIER:10", 10L, 150);
    line(head, "bill-100", 100, 1);
    line(head, "bill-50", 50, 1);

    assertEquals(
        List.of(
            new CashAllocationHoldingData("bill-100", 1),
            new CashAllocationHoldingData("bill-50", 3),
            new CashAllocationHoldingData("coin-1", 0)),
        reader.vaultHoldings(1L, TODAY, "MXN", new BigDecimal("250"), CATALOG));
  }

  @Test
  void vaultHoldingsAreEmptyCountsBeforeTheVaultOpens() {
    assertEquals(
        List.of(
            new CashAllocationHoldingData("bill-100", 0),
            new CashAllocationHoldingData("bill-50", 0),
            new CashAllocationHoldingData("coin-1", 0)),
        reader.vaultHoldings(1L, TODAY, "MXN", BigDecimal.ZERO, CATALOG));
  }

  @Test
  void vaultHoldingsAreUnknownWhenTheCompositionDoesNotMatchTheBalance() {
    openVault("MXN");

    assertNull(reader.vaultHoldings(1L, TODAY, "MXN", new BigDecimal("999"), CATALOG));
    assertNull(reader.vaultHoldings(1L, TODAY, "MXN", null, CATALOG));
  }

  @Test
  void vaultHoldingsKeepRecordedDenominationsMissingFromTheCatalog() {
    final long opening = allocation("safe", "SAFE_VAULT_OPENING", "VAULT", null, 120);
    line(opening, "bill-100", 100, 1);
    line(opening, "bill-20-retired", 20, 1);

    assertEquals(
        List.of(
            new CashAllocationHoldingData("bill-100", 1),
            new CashAllocationHoldingData("bill-50", 0),
            new CashAllocationHoldingData("coin-1", 0),
            new CashAllocationHoldingData("bill-20-retired", 1)),
        reader.vaultHoldings(1L, TODAY, "MXN", new BigDecimal("120"), CATALOG));
  }

  @Test
  void drawersReportSuppliedAmountsAndClosures() {
    openVault("MXN");
    allocation("head", "HEAD_CASHIER_ALLOCATION", "CASHIER:10", 10L, 150);
    allocation("teller", "OPERATIONAL_TELLER_ALLOCATION", "CASHIER:11", 11L, 50);
    allocation("usd", "HEAD_CASHIER_ALLOCATION", "CASHIER:12", 12L, 40, "USD");
    jdbcTemplate.update(
        "INSERT INTO m_cashier_reconciliation (cashier_id,business_date,currency_code)"
            + " VALUES (11,?,'MXN')",
        TODAY);

    final Map<Long, BigDecimal> supplied = reader.suppliedAmounts(1L, TODAY, "MXN");
    final Set<Long> closed = reader.closedCashiers(1L, TODAY, "MXN");

    assertEquals(Set.of(10L, 11L), supplied.keySet());
    assertEquals(0, new BigDecimal("150").compareTo(supplied.get(10L)));
    assertEquals(Set.of(11L), closed);
    assertEquals(
        CashAllocationDayStatus.SUPPLIED,
        CashAllocationDayStateReader.dayStatus(10L, supplied, closed));
    assertEquals(
        CashAllocationDayStatus.CLOSED,
        CashAllocationDayStateReader.dayStatus(11L, supplied, closed));
    assertEquals(
        CashAllocationDayStatus.NOT_SUPPLIED,
        CashAllocationDayStateReader.dayStatus(12L, supplied, closed));
  }

  @Test
  void unassignedTellersAreActiveRegistersOfTheOfficeWithoutACashierToday() {
    assertEquals(
        List.of(new CashAllocationTellerData(3L, "Caja 03")),
        reader.unassignedTellers(1L, TODAY));
  }

  @Test
  void cashierHoldingsComeFromTheRecordedInventoryAndAreUnknownWhenItFailsClosed() {
    when(inventory.quantities(10L, "MXN", TODAY)).thenReturn(Map.of("bill-50", 2L));
    when(inventory.quantities(11L, "MXN", TODAY))
        .thenThrow(
            new GeneralPlatformDomainRuleException(
                "error.msg.base.teller.cash.exchange.inventory.unknown", "unknown"));

    assertEquals(
        List.of(
            new CashAllocationHoldingData("bill-100", 0),
            new CashAllocationHoldingData("bill-50", 2),
            new CashAllocationHoldingData("coin-1", 0)),
        reader.cashierHoldings(10L, "MXN", TODAY, CATALOG));
    assertNull(reader.cashierHoldings(11L, "MXN", TODAY, CATALOG));
  }

  @Test
  void negativeQuantitiesMakeHoldingsUnknown() {
    assertNull(CashAllocationDayStateReader.holdings(Map.of("bill-50", -1L), CATALOG));
  }

  private void openVault(final String currency) {
    final long opening = allocation("safe-" + currency, "SAFE_VAULT_OPENING", "VAULT", null, 400);
    line(opening, "bill-100", 100, 2);
    line(opening, "bill-50", 50, 4);
  }

  private long allocation(
      final String key,
      final String type,
      final String destinationKey,
      final Long destinationCashierId,
      final long amount) {
    return allocation(key, type, destinationKey, destinationCashierId, amount, "MXN");
  }

  private long allocation(
      final String key,
      final String type,
      final String destinationKey,
      final Long destinationCashierId,
      final long amount,
      final String currency) {
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation"
            + " (idempotency_key,request_fingerprint,receipt_number,operation_type,status,business_date,"
            + "office_id,office_name,initiated_by,initiated_by_username,source_name,destination_cashier_id,"
            + "destination_name,destination_key,currency_code,amount,destination_balance_before,"
            + "destination_balance_after,completed_on_utc)"
            + " VALUES (?,?,?,?,'COMPLETED',?,1,'Office',1,'user','source',?,"
            + "'destination',?,?,?,0,?,CURRENT_TIMESTAMP)",
        key,
        "0".repeat(64),
        "CA-" + key,
        type,
        TODAY,
        destinationCashierId,
        destinationKey,
        currency,
        amount,
        amount);
    return jdbcTemplate.queryForObject(
        "SELECT id FROM m_cash_allocation WHERE idempotency_key=?", Long.class, key);
  }

  private void line(
      final long allocationId, final String identifier, final long value, final long quantity) {
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_denomination"
            + " (allocation_id,denomination_identifier,denomination_type,denomination_value,quantity,"
            + "line_total) VALUES (?,?,'BANKNOTE',?,?,?)",
        allocationId,
        identifier,
        value,
        quantity,
        value * quantity);
  }
}
