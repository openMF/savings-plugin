package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** What the schema alone guarantees about trades, in an empty disposable database. */
@Testcontainers
class FxTradeLiquibaseIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:15-alpine");

  private static final String PARTS = "db/changelog/tenant/module/savings/parts/";
  private static final String TRADES = "141-foreign-currency-trades.xml";
  private static final List<String> TABLES =
      List.of(
          "m_fx_execution_policy",
          "m_fx_trade_preview",
          "m_fx_folio",
          "m_fx_transaction",
          "m_fx_transaction_leg",
          "m_fx_transaction_denomination");

  private static final String SALE =
      "INSERT INTO m_fx_transaction(folio,operation,status,idempotency_key,request_fingerprint,"
          + "preview_id,policy_id,client_id,office_id,teller_id,cashier_id,created_by,business_date,"
          + "created_at,base_currency,base_amount,quote_currency,quote_amount,exact_quote_amount,rounding_mode,applied_rate,rate_id,rate_activation_id)"
          + " VALUES('V-000001','SALE',"
          + "'PROCESSING','key-1','hash',1,1,1,1,1,1,1,CURRENT_DATE,now(),'USD',350,'MXN',6510,6510,"
          + "'HALF_EVEN',18.6,1,1)";
  private static final String LEG =
      "INSERT INTO m_fx_transaction_leg(transaction_id,status,business_date,cashier_id,"
          + "currency_code,direction,cash_total,cashier_transaction_id,accounting_transaction_id)"
          + " VALUES((SELECT MAX(id) FROM m_fx_transaction),'COMPLETED',CURRENT_DATE,1,'USD',"
          + "'OUTFLOW',350,1,'journal-1')";
  private static final String LINE =
      "INSERT INTO m_fx_transaction_denomination(leg_id,denomination_identifier,denomination_type,"
          + "denomination_value,quantity,line_total) VALUES((SELECT MAX(id) FROM"
          + " m_fx_transaction_leg),'usd-50','BANKNOTE',50,7,350)";

  private DriverManagerDataSource dataSource;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setup() throws Exception {
    dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("DROP SCHEMA public CASCADE");
    jdbc.execute("CREATE SCHEMA public");
    for (String table :
        List.of(
            "m_office",
            "m_appuser",
            "m_cashiers",
            "m_tellers",
            "m_client",
            "m_cashier_transactions",
            "acc_gl_account")) {
      jdbc.execute("CREATE TABLE " + table + "(id bigint PRIMARY KEY)");
      jdbc.execute("INSERT INTO " + table + " VALUES(1),(2)");
    }
    jdbc.execute(
        "CREATE TABLE m_permission(id bigserial PRIMARY KEY,grouping varchar(100),code varchar(100)"
            + " UNIQUE,entity_name varchar(100),action_name varchar(100),can_maker_checker"
            + " boolean)");
    jdbc.execute("CREATE TABLE m_role(id bigint PRIMARY KEY,name varchar(100))");
    jdbc.execute("INSERT INTO m_role VALUES(1,'Super user'),(2,'Teller')");
    jdbc.execute(
        "CREATE TABLE m_role_permission(role_id bigint,permission_id bigint,PRIMARY"
            + " KEY(role_id,permission_id))");
    for (String part :
        List.of(
            "078-create-foreign-currency-drafts.xml",
            "140-foreign-currency-rate-publication.xml",
            TRADES)) migrate(part);
  }

  private interface Change {
    void apply(Liquibase liquibase) throws Exception;
  }

  private void liquibase(String file, Change change) throws Exception {
    try (var c = dataSource.getConnection()) {
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
      change.apply(new Liquibase(PARTS + file, new ClassLoaderResourceAccessor(), db));
    }
  }

  private void migrate(String file) throws Exception {
    liquibase(file, l -> l.update(new Contexts(), new LabelExpression()));
  }

  private long count(String from) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Long.class);
  }

  /** A policy, a published revision with its activation, and two reviews. */
  private void references() {
    jdbc.update(
        "INSERT INTO m_fx_execution_policy(version,base_currency,quote_currency,"
            + "base_position_account_id,quote_position_account_id,maximum_sale_amount,"
            + "maximum_purchase_amount,preview_validity_seconds,approval_reference,created_by,"
            + "created_at) VALUES(1,'USD','MXN',1,2,1000,1000,300,'Synthetic',1,now())");
    // The parent rows of a rate belong to migration 140 and are tested there.
    jdbc.execute(
        "ALTER TABLE m_fx_transaction DROP CONSTRAINT fk_fxt_rate, DROP CONSTRAINT"
            + " fk_fxt_activation");
    jdbc.execute("ALTER TABLE m_fx_trade_preview DROP CONSTRAINT fk_fxv_rate");
    for (int i = 1; i <= 2; i++)
      jdbc.update(
          "INSERT INTO m_fx_trade_preview(token_hash,request_fingerprint,operation,operator_id,"
              + "cashier_id,business_date,rate_id,policy_id,base_amount,quote_currency,quote_amount,created_at,expires_at)"
              + " VALUES(?,'hash','SALE',1,1,CURRENT_DATE,1,1,350,'MXN',6510,now(),now()+interval"
              + " '5 minutes')",
          "token-" + i);
  }

  private void rejected(String constraint, String sql) {
    var e = assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(sql), sql);
    assertTrue(e.getMessage().contains(constraint), e::getMessage);
  }

  private void immutable(String sql) {
    var e = assertThrows(DataAccessException.class, () -> jdbc.update(sql), sql);
    assertTrue(e.getMessage().contains("immutable"), e::getMessage);
  }

  @Test
  void migrationIsRepeatableAndGrantsNothingToOrdinaryRoles() throws Exception {
    migrate(TRADES);
    assertEquals(2, count("m_fx_folio WHERE last_number=0"));
    String added =
        "m_permission p WHERE p.code IN ('REPRINT_BASE_TELLER_FX','READ_BASE_TELLER_FX_POLICY',"
            + "'UPDATE_BASE_TELLER_FX_POLICY')";
    assertEquals(3, count(added));
    assertEquals(
        3,
        count(
            added
                + " AND EXISTS(SELECT 1 FROM m_role_permission r WHERE r.permission_id=p.id AND"
                + " r.role_id=1)"));
    assertEquals(0, count("m_role_permission WHERE role_id=2"));
  }

  @Test
  void rollbackRemovesEverythingThisMigrationAddedAndItCanBeAppliedAgain() throws Exception {
    long before = count("m_permission");
    int applied = (int) count("databasechangelog WHERE filename LIKE '%" + TRADES + "'");
    assertEquals(9, applied);
    liquibase(TRADES, l -> l.rollback(applied, (String) null));
    for (String table : TABLES)
      assertEquals(0, count("information_schema.tables WHERE table_name='" + table + "'"), table);
    assertEquals(0, count("pg_proc WHERE proname='fx_trade_immutable'"));
    assertEquals(before - 3, count("m_permission"));
    assertEquals(1, count("information_schema.tables WHERE table_name='m_fx_rate_draft'"));
    migrate(TRADES);
    for (String table : TABLES)
      assertEquals(1, count("information_schema.tables WHERE table_name='" + table + "'"), table);
  }

  @Test
  void oneReviewKeyAndFolioBelongToOneTradeWithOneMovementPerCurrency() {
    references();
    jdbc.update(SALE);
    String second = SALE.replace("V-000001", "V-000002").replace("key-1", "key-2");
    rejected("uk_fxt_preview", second);
    rejected("uk_fxt_key", second.replace("'hash',1,1", "'hash',2,1").replace("key-2", "key-1"));
    rejected(
        "uk_fxt_folio", second.replace("'hash',1,1", "'hash',2,1").replace("V-000002", "V-000001"));
    jdbc.update(LEG);
    String other = LEG.replace(",1,'journal-1'", ",2,'journal-2'");
    String mxn = other.replace("'USD',", "'MXN',").replace("'OUTFLOW',350", "'INFLOW',6510");
    rejected("uk_fxl_currency", other);
    rejected("uk_fxl_direction", other.replace("'USD'", "'MXN'"));
    rejected("uk_fxl_movement", mxn.replace(",2,'journal-2'", ",1,'journal-2'"));
    rejected("uk_fxl_journal", mxn.replace("journal-2", "journal-1"));
    jdbc.update(mxn);
  }

  @Test
  void impossibleAmountsAndAnonymousPurchasesAreRejected() {
    references();
    rejected("ck_fxt_trade", SALE.replace("'USD',350", "'USD',0"));
    rejected("ck_fxt_trade", SALE.replace("18.6", "-18.6"));
    rejected("ck_fxt_", SALE.replace("'SALE'", "'SWAP'"));
    rejected("ck_fxt_identification", SALE.replace("'SALE'", "'PURCHASE'"));
    rejected("ck_fxt_status", SALE.replace("'PROCESSING'", "'COMPLETED'"));
    jdbc.update(SALE);
    rejected("ck_fxl_leg", LEG.replace("350", "-350"));
    jdbc.update(LEG);
    rejected("ck_fxd_line", LINE.replace("7,350", "7,351"));
    rejected("ck_fxd_line", LINE.replace("7,350", "0,0"));
    jdbc.update(LINE);
    rejected("uk_fxd_denomination", LINE);
  }

  @Test
  void aTradeChangesOnceToCompletedAndNeverAgain() {
    references();
    jdbc.update(SALE);
    jdbc.update(LEG);
    jdbc.update(LINE);
    String complete =
        "UPDATE m_fx_transaction SET status='COMPLETED',completed_at=now(),receipt='{}'";
    immutable(complete + ",quote_amount=1");
    immutable("UPDATE m_fx_transaction SET reference='changed'");
    assertEquals(1, jdbc.update(complete));
    immutable(complete);
    immutable("DELETE FROM m_fx_transaction");
    immutable("UPDATE m_fx_transaction_leg SET cash_total=1");
    immutable("DELETE FROM m_fx_transaction_leg");
    immutable("UPDATE m_fx_transaction_denomination SET quantity=1,line_total=50");
    immutable("DELETE FROM m_fx_transaction_denomination");
    immutable("UPDATE m_fx_execution_policy SET maximum_sale_amount=1");
    immutable("DELETE FROM m_fx_execution_policy");
  }
}
