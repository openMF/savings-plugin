/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Upgrades a tenant that already prepared investment applications, rolls it back and repeats it.
 */
class InvestmentOpeningMigrationIntegrationTest {
  private static final String PARTS = "db/changelog/tenant/module/savings/parts/";
  private static final String OPENING = PARTS + "131-investment-opening.xml";
  private static final int CHANGE_SETS = 5;
  private static final PostgreSQLContainer<?> DATABASE =
      new PostgreSQLContainer<>("postgres:16-alpine");
  private static DriverManagerDataSource source;
  private static JdbcTemplate sql;

  @BeforeAll
  static void applicationsPreparedBeforeTheUpgrade() throws Exception {
    DATABASE.start();
    source =
        new DriverManagerDataSource(
            DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
    sql = new JdbcTemplate(source);
    for (String table : List.of("m_client", "m_savings_product", "m_savings_account")) {
      sql.execute("CREATE TABLE " + table + "(id bigint PRIMARY KEY)");
      sql.update("INSERT INTO " + table + " VALUES (1)");
    }
    sql.execute(
        "CREATE TABLE m_permission(id serial PRIMARY KEY,grouping varchar(100),code varchar(100) UNIQUE,entity_name varchar(100),action_name varchar(100),can_maker_checker boolean)");
    sql.execute("CREATE TABLE m_role_permission(role_id bigint,permission_id bigint)");
    run(PARTS + "099-investment-application.xml", false);
    run(PARTS + "100-investment-contracting.xml", false);
    sql.update(
        "INSERT INTO m_investment_application(id,tenant_identifier,client_id,product_id,funding_account_id,request_fingerprint,request_json,native_product_json,investment_type,currency_code,revision,policy_revision,created_by,created_at_utc,updated_at_utc)"
            + " VALUES ('a','default',1,1,1,'f','{}','{}','CEDE','MXN',3,1,2,'2026-01-01','2026-01-02')");
    sql.update(
        "INSERT INTO m_investment_application_audit(application_id,actor_id,tenant_identifier,event,recorded_at_utc,application_revision,policy_revision,blockers_json,request_snapshot,native_product_snapshot)"
            + " VALUES ('a',2,'default','APPLICATION_CREATED','2026-01-01',1,1,'[]','{}','{}')");
  }

  @AfterAll
  static void stop() {
    DATABASE.stop();
  }

  private static void run(String changelog, boolean rollback) throws Exception {
    try (var connection = source.getConnection()) {
      var database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var liquibase = new Liquibase(changelog, new ClassLoaderResourceAccessor(), database)) {
        if (rollback) liquibase.rollback(CHANGE_SETS, new Contexts(), new LabelExpression());
        else liquibase.update(new Contexts(), new LabelExpression());
      }
    }
  }

  private static List<Map<String, Object>> before() {
    var rows =
        sql.queryForList(
            "SELECT id,client_id,revision,request_json,updated_at_utc FROM m_investment_application");
    rows.addAll(
        sql.queryForList(
            "SELECT id,event,application_revision,request_snapshot FROM m_investment_application_audit"));
    rows.addAll(sql.queryForList("SELECT code FROM m_permission ORDER BY id"));
    return rows;
  }

  private static int count(String query) {
    return sql.queryForObject("SELECT count(*) FROM " + query, Integer.class);
  }

  private static void upgraded() {
    assertEquals(
        1,
        count(
            "m_investment_application WHERE status='DRAFT' AND submitted_by IS NULL AND decided_by IS NULL"),
        "an application prepared earlier stays a draft that nobody submitted");
    assertEquals(
        1,
        count("m_investment_application_audit WHERE status='DRAFT' AND previous_status IS NULL"));
    assertEquals(0, count("m_investment_contract_version WHERE document_id IS NOT NULL"));
    assertEquals(
        2,
        count(
            "m_permission WHERE code IN ('SUBMIT_INVESTMENT_APPLICATION','APPROVE_INVESTMENT_APPLICATION')"));
    assertEquals(0, count("m_role_permission"), "no role may submit or authorize by upgrading");
  }

  @Test
  void upgradesRollsBackAndUpgradesAgainWithoutTouchingEarlierApplications() throws Exception {
    var earlier = before();
    run(OPENING, false);
    run(OPENING, false);
    upgraded();
    sql.update(
        "INSERT INTO m_role_permission SELECT 1,id FROM m_permission WHERE code IN"
            + " ('READ_INVESTMENT_APPLICATION','APPROVE_INVESTMENT_APPLICATION')");

    run(OPENING, true);
    assertEquals(earlier, before());
    assertEquals(1, count("m_role_permission"), "only the grants of the new permissions go");
    assertThrows(
        BadSqlGrammarException.class, () -> count("m_investment_application WHERE status='DRAFT'"));

    sql.update("DELETE FROM m_role_permission");
    run(OPENING, false);
    upgraded();
  }
}
