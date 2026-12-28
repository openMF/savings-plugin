/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

class TreasuryMigrationIntegrationTest extends TreasuryDatabaseSupport {
  private static final List<String> TABLES =
      List.of(
          "m_treasury_audit_event",
          "m_treasury_authorization",
          "m_treasury_batch",
          "m_treasury_batch_item",
          "m_treasury_configuration_version",
          "m_treasury_credit_accessory",
          "m_treasury_daily_batch",
          "m_treasury_day_summary",
          "m_treasury_file",
          "m_treasury_job_execution",
          "m_treasury_job_outcome",
          "m_treasury_limit_evaluation",
          "m_treasury_match_rejection",
          "m_treasury_processing_issue",
          "m_treasury_reference",
          "m_treasury_response_application",
          "m_treasury_settlement",
          "m_treasury_statement_record",
          "m_treasury_stp_event",
          "m_treasury_stp_order",
          "m_treasury_stp_payment",
          "m_treasury_transaction");

  private static List<String> treasuryTables(JdbcTemplate sql) {
    return sql.queryForList(
        "SELECT table_name::text FROM information_schema.tables WHERE table_name LIKE"
            + " 'm_treasury%' ORDER BY table_name",
        String.class);
  }

  private static String nativeRecords(JdbcTemplate sql) {
    var result = new StringBuilder();
    for (String table :
        List.of(
            "m_appuser",
            "m_office",
            "m_client",
            "m_savings_account",
            "m_loan",
            "m_currency",
            "m_organisation_currency",
            "m_role_permission",
            "acc_gl_journal_entry"))
      result.append(sql.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
    result.append(
        sql.queryForList("SELECT * FROM m_permission WHERE code NOT LIKE '%TREASURY%' ORDER BY 1"));
    result.append(
        sql.queryForList(
            "SELECT table_name::text, column_name::text, data_type::text FROM"
                + " information_schema.columns WHERE table_schema = 'public' AND table_name NOT"
                + " LIKE 'm_treasury%' AND table_name NOT LIKE 'm_banorte%' AND table_name NOT LIKE"
                + " 'databasechangelog%' ORDER BY 1, 2"));
    return result.toString();
  }

  private static DataSource populated() {
    DataSource source = database(databaseName("existing"), "template1");
    nativeSchema(new JdbcTemplate(source));
    return source;
  }

  @Test
  void appliesOnceToAnExistingDatabaseAndLeavesItsRecordsUntouched() throws Exception {
    var source = populated();
    var sql = new JdbcTemplate(source);
    String before = nativeRecords(sql);
    assertEquals(List.of(), treasuryTables(sql));
    migrate(source);
    migrate(source);
    assertEquals(TABLES, treasuryTables(sql));
    assertEquals(before, nativeRecords(sql));
    assertEquals(
        13,
        sql.queryForObject(
            "SELECT count(*) FROM m_permission WHERE code LIKE '%TREASURY%'", Integer.class));
    assertEquals(
        List.of("TR_AGENT/false", "TR_EOD/false"),
        sql.queryForList("SELECT short_name || '/' || is_active FROM job ORDER BY 1", String.class),
        "no tenant gets an active job by upgrading");
    assertEquals(
        0,
        sql.queryForObject(
            "SELECT count(*) FROM m_role_permission r JOIN m_permission p ON p.id ="
                + " r.permission_id WHERE p.code LIKE '%TREASURY%'",
            Integer.class),
        "no role gains treasury access by upgrading");
  }

  @Test
  void rollsBackCompletelyAndCanBeAppliedAgain() throws Exception {
    var source = populated();
    var sql = new JdbcTemplate(source);
    String before = nativeRecords(sql);
    migrate(source);
    sql.update(
        "INSERT INTO m_role_permission SELECT 1, id FROM m_permission WHERE code IN"
            + " ('READ_TREASURY', 'RECOVER_TREASURY_PROCESSING', 'RECEIVE_TREASURY_STP')");
    withLiquibase(
        source,
        RECONCILIATION,
        liquibase -> liquibase.rollback(21, new Contexts(), new LabelExpression()));
    withLiquibase(
        source, ENTRIES, liquibase -> liquibase.rollback(1, new Contexts(), new LabelExpression()));
    withLiquibase(
        source, STP, liquibase -> liquibase.rollback(25, new Contexts(), new LabelExpression()));
    withLiquibase(
        source,
        PROCESSING,
        liquibase -> liquibase.rollback(24, new Contexts(), new LabelExpression()));
    assertEquals(0, sql.queryForObject("SELECT count(*) FROM job", Integer.class));
    withLiquibase(
        source, LIMITS, liquibase -> liquibase.rollback(4, new Contexts(), new LabelExpression()));
    withLiquibase(
        source, DOMAIN, liquibase -> liquibase.rollback(4, new Contexts(), new LabelExpression()));
    assertEquals(List.of(), treasuryTables(sql));
    assertEquals(before, nativeRecords(sql));
    assertEquals(
        0,
        sql.queryForObject(
            "SELECT count(*) FROM pg_proc WHERE proname LIKE 'treasury%'", Integer.class));
    migrate(source);
    assertEquals(TABLES, treasuryTables(sql));
  }

  @Test
  void amountsUseExactDecimals() {
    assertEquals(
        List.of("numeric(19,6)"),
        jdbc.queryForList(
            "SELECT DISTINCT data_type::text || '(' || numeric_precision || ',' || numeric_scale ||"
                + " ')' FROM information_schema.columns WHERE table_name LIKE 'm_treasury%' AND"
                + " column_name IN ('amount', 'total_amount')",
            String.class));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.columns WHERE table_name LIKE 'm_treasury%'"
                + " AND data_type IN ('real', 'double precision', 'bytea')",
            Integer.class),
        "no floating point amounts and no column for file content or keys");
  }

  @Test
  void noConfigurationIsSeeded() {
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT count(*) FROM m_treasury_configuration_version", Integer.class));
    assertTrue(configurations.active().isEmpty());
  }

  @Test
  void theDatabaseItselfRefusesMixedAndDuplicatedBatches() {
    configure(Map.of());
    var batch = draft("10.00", "20.00");
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "30.00"));
    var dollars = transactions.record(customer(key(), "40.00", "USD", "BANORTE-CUSTOMERS-USD"));
    var other = transactions.record(withdrawal(key(), "50.00"));
    String insert =
        "INSERT INTO m_treasury_batch_item(batch_id, transaction_id, line_number, classification,"
            + " channel, currency_code, amount, active_transaction_id, processing_status,"
            + " updated_at) VALUES (?, ?, 9, ?, 'BANORTE', ?, ?, ?, 'DRAFT', now())";
    // Stated as what the transaction is, the line does not fit the batch; stated as what the batch
    // is, it does not fit the transaction.
    for (String classification : List.of("ENTITY", "CUSTOMER"))
      violates(
          insert,
          batch.id(),
          supplier.id(),
          classification,
          "MXN",
          supplier.amount(),
          supplier.id());
    for (String currency : List.of("USD", "MXN"))
      violates(
          insert, batch.id(), dollars.id(), "CUSTOMER", currency, dollars.amount(), dollars.id());
    violates(insert, batch.id(), other.id(), "CUSTOMER", "MXN", money("50.01"), other.id());
    long batched = transactionOf(batch, 0).id();
    var second =
        batches.create(
            new TreasuryBatchStore.NewBatch("CUSTOMER_PAYMENTS", key(), List.of(other.id())));
    violates(insert, second.id(), batched, "CUSTOMER", "MXN", money("10.00"), batched);
    violates("UPDATE m_treasury_transaction SET amount = 11 WHERE id = ?", batched);
  }

  @Test
  void theDatabaseItselfRefusesInconsistentStates() {
    configure(Map.of());
    var batch = draft("10.00");
    long transaction = transactionOf(batch, 0).id();
    violates(
        "UPDATE m_treasury_batch SET processing_status = 'TRANSMITTING' WHERE id = ?", batch.id());
    violates("UPDATE m_treasury_batch SET processing_status = 'SENT' WHERE id = ?", batch.id());
    violates(
        "UPDATE m_treasury_transaction SET processing_status = 'SETTLED' WHERE id = ?",
        transaction);
    violates(
        "UPDATE m_treasury_transaction SET reconciliation_status = 'RECONCILED' WHERE id = ?",
        transaction);
    violates(
        "UPDATE m_treasury_batch_item SET active_transaction_id = NULL WHERE batch_id = ?",
        batch.id());
    var administrative = transactions.record(entity("HR", "PAYROLL", "30.00"));
    violates(
        "UPDATE m_treasury_transaction SET processing_status = 'READY_FOR_TRANSMISSION',"
            + " authorization_status = 'AUTHORIZED' WHERE id = ?",
        administrative.id());
    violates(
        "UPDATE m_treasury_transaction SET classification = 'ENTITY' WHERE id = ?",
        administrative.id());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE m_treasury_audit_event SET actor_id = 2",
        "DELETE FROM m_treasury_audit_event",
        "TRUNCATE m_treasury_audit_event",
        "UPDATE m_treasury_configuration_version SET configuration_json = '{}'",
        "UPDATE m_treasury_configuration_version SET status = 'REJECTED'",
        "DELETE FROM m_treasury_configuration_version",
        "UPDATE m_treasury_authorization SET checker_id = 4",
        "UPDATE m_treasury_authorization SET checker_reason = 'Changed later'",
        "UPDATE m_treasury_authorization SET content_hash = 'x', status = 'VOIDED'",
        "UPDATE m_treasury_authorization SET status = 'PENDING_CHECKER'",
        "DELETE FROM m_treasury_authorization",
        "UPDATE m_treasury_limit_evaluation SET amount = 1",
        "DELETE FROM m_treasury_limit_evaluation",
        "TRUNCATE m_treasury_limit_evaluation",
        "UPDATE m_treasury_job_outcome SET result = 'SUCCEEDED'",
        "DELETE FROM m_treasury_job_outcome",
        "UPDATE m_treasury_response_application SET result = 'APPLIED'",
        "DELETE FROM m_treasury_response_application",
        "UPDATE m_treasury_day_summary SET status = 'COMPLETED'",
        "DELETE FROM m_treasury_day_summary",
        "UPDATE m_treasury_stp_payment SET beneficiary_account = '999180000000000219'",
        "DELETE FROM m_treasury_stp_payment",
        "DELETE FROM m_treasury_stp_event",
        // Statement records refer to it, and without them PostgreSQL refuses before any trigger.
        "TRUNCATE m_treasury_stp_event CASCADE",
        "DELETE FROM m_treasury_statement_record",
        "UPDATE m_treasury_match_rejection SET rejected_by = 2",
        "DELETE FROM m_treasury_match_rejection",
        "UPDATE m_treasury_settlement SET rule_version = 'OTHER'",
        "DELETE FROM m_treasury_settlement"
      })
  void evidenceCannotBeRewritten(String statement) {
    configure(Map.of());
    authorized("10.00");
    var failure = assertThrows(DataAccessException.class, () -> jdbc.update(statement));
    assertTrue(
        failure.getMessage().contains("append-only") || failure.getMessage().contains("immutable"),
        failure.getMessage());
  }

  private void violates(String statement, Object... arguments) {
    assertThrows(
        DataIntegrityViolationException.class,
        () -> jdbc.update(statement, arguments),
        statement + List.of(arguments));
  }
}
