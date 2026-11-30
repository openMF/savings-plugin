/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.data.BaseTellerReturnedCheckDetailData;
import org.apache.fineract.baseteller.data.BaseTellerReturnedCheckSearchData;
import org.apache.fineract.infrastructure.core.exception.PlatformDataIntegrityException;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real returned-check search SQL against the real returned-check migrations. Rows are test
 * fixtures: the plugin has no savings-deposit return producer (see WEB-1494).
 */
@Testcontainers
class BaseTellerReturnedCheckSearchIntegrationTest {

  private static final String[] CHANGELOGS = {
    "db/changelog/tenant/module/savings/parts/057-create-base-teller-returned-check-payment-schema.xml",
    "db/changelog/tenant/module/savings/parts/063-create-base-teller-credit-payment-schema.xml"
  };
  private static final String RETURN_DATE = "2026-11-05";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private NamedParameterJdbcTemplate namedJdbcTemplate;

  @BeforeEach
  void setUp() throws Exception {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbcTemplate = new JdbcTemplate(dataSource);
    namedJdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
    jdbcTemplate.execute("DROP SCHEMA public CASCADE");
    jdbcTemplate.execute("CREATE SCHEMA public");
    jdbcTemplate.execute(
        "CREATE TABLE m_office (id BIGINT PRIMARY KEY, name VARCHAR(100), hierarchy VARCHAR(100))");
    jdbcTemplate.execute(
        "CREATE TABLE m_client (id BIGINT PRIMARY KEY, display_name VARCHAR(100))");
    jdbcTemplate.execute(
        "CREATE TABLE m_savings_account (id BIGINT PRIMARY KEY, account_no VARCHAR(20))");
    jdbcTemplate.execute(
        "CREATE TABLE m_base_teller_deposit (id BIGINT PRIMARY KEY, receipt_number VARCHAR(100))");
    for (final String table :
        List.of(
            "m_loan",
            "m_payment_type",
            "m_appuser",
            "m_tellers",
            "m_cashiers",
            "m_loan_transaction",
            "m_cashier_transactions")) {
      jdbcTemplate.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY)");
    }
    jdbcTemplate.execute(
        "CREATE TABLE m_permission (id BIGSERIAL PRIMARY KEY, grouping VARCHAR(100),"
            + " code VARCHAR(100) UNIQUE, entity_name VARCHAR(100), action_name VARCHAR(100),"
            + " can_maker_checker BOOLEAN)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role (id BIGSERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role_permission (role_id BIGINT, permission_id BIGINT,"
            + " UNIQUE(role_id,permission_id))");
    jdbcTemplate.update("INSERT INTO m_role (name) VALUES ('Super user')");
    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final Database database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      for (final String changelog : CHANGELOGS) {
        new Liquibase(changelog, new ClassLoaderResourceAccessor(), database)
            .update(new Contexts(), new LabelExpression());
      }
    }

    jdbcTemplate.update(
        "INSERT INTO m_office VALUES (1,'Head Office','.'),(2,'Branch A','.2.'),"
            + "(3,'Branch B','.3.')");
    jdbcTemplate.update("INSERT INTO m_client VALUES (10,'Juan Perez'),(11,'Maria Lopez')");
    jdbcTemplate.update("INSERT INTO m_savings_account VALUES (20,'000000020')");
    jdbcTemplate.update("INSERT INTO m_base_teller_deposit VALUES (30,'DEP-30')");
    // id, detail, client, office, teller, currency, date, status, origin, check number
    returned(1, 101L, 10, 2, 7, "MXN", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-1");
    returned(2, null, 10, 2, 7, "MXN", RETURN_DATE, "RETURNED", "LOAN", "CHK-2");
    returned(3, 103L, 10, 2, 7, "MXN", RETURN_DATE, "SETTLED", "SAVINGS", "CHK-3");
    returned(4, 104L, 10, 3, 7, "MXN", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-4");
    returned(5, 105L, 10, 2, 8, "MXN", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-5");
    returned(6, 106L, 10, 2, 7, "USD", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-6");
    returned(7, 107L, 10, 2, 7, "MXN", "2026-11-04", "RETURNED", "SAVINGS", "CHK-7");
    returned(8, 108L, 11, 2, 7, "MXN", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-8");
  }

  @Test
  void findsOutstandingSavingsAndLoanReturnsWithTrimmedCaseInsensitiveFilters() {
    final Page<BaseTellerReturnedCheckSearchData> page =
        service(".2.")
            .searchReturnedChecks(
                RETURN_DATE, "  jUAN ", 7L, "mxn", null, null, null, null, 0, 100);

    assertEquals(2, page.getTotalFilteredRecords());
    assertEquals(List.of(1L, 2L), ids(page));
    final BaseTellerReturnedCheckSearchData savings = page.getPageItems().get(0);
    assertEquals("SAVINGS", savings.originType());
    assertEquals(101L, savings.depositCheckDetailId());
    assertEquals("Juan Perez", savings.customerName());
    assertEquals("000000020", savings.savingsAccountNo());
    assertEquals(LocalDate.parse(RETURN_DATE), savings.returnedOnDate());
    assertEquals("Branch A", savings.officeName());
    assertEquals("LOAN", page.getPageItems().get(1).originType());
  }

  @Test
  void eachFilterNarrowsResultsAndCountMatchesItems() {
    final BaseTellerReadPlatformServiceImpl service = service(".2.");
    assertEquals(
        List.of(7L),
        ids(
            service.searchReturnedChecks(
                "2026-11-04", "juan", 7L, "MXN", null, null, null, null, 0, 100)));
    assertEquals(
        List.of(5L),
        ids(
            service.searchReturnedChecks(
                RETURN_DATE, "juan", 8L, "MXN", null, null, null, null, 0, 100)));
    assertEquals(
        List.of(6L),
        ids(
            service.searchReturnedChecks(
                RETURN_DATE, "juan", 7L, "USD", null, null, null, null, 0, 100)));
    assertEquals(
        List.of(8L),
        ids(
            service.searchReturnedChecks(
                RETURN_DATE, "maria", 7L, "MXN", null, null, null, null, 0, 100)));
    assertEquals(
        List.of(1L),
        ids(
            service.searchReturnedChecks(
                RETURN_DATE, "juan", 7L, "MXN", " chk-1 ", null, null, null, 0, 100)));
    assertEquals(
        List.of(3L),
        ids(
            service.searchReturnedChecks(
                RETURN_DATE, "juan", 7L, "MXN", null, null, null, "settled", 0, 100)));
    assertEquals(
        List.of(),
        ids(
            service.searchReturnedChecks(
                "2026-11-06", "juan", 7L, "MXN", null, null, null, null, 0, 100)));

    final Page<BaseTellerReturnedCheckSearchData> second =
        service.searchReturnedChecks(RETURN_DATE, "juan", 7L, "MXN", null, null, null, null, 1, 1);
    assertEquals(2, second.getTotalFilteredRecords());
    assertEquals(List.of(2L), ids(second));
  }

  @Test
  void enforcesOfficeHierarchyForSearchAndDetail() {
    assertEquals(
        List.of(),
        ids(
            service(".2.")
                .searchReturnedChecks(
                    RETURN_DATE, "juan", 7L, "MXN", null, null, 3L, null, 0, 100)));
    assertThrows(
        PlatformDataIntegrityException.class, () -> service(".2.").retrieveReturnedCheck(4L));
    assertEquals(
        List.of(1L, 2L, 4L),
        ids(
            service(".")
                .searchReturnedChecks(
                    RETURN_DATE, "juan", 7L, "MXN", null, null, null, null, 0, 100)));
  }

  @Test
  void detailExposesOriginForSettlementEligibility() {
    final BaseTellerReadPlatformServiceImpl service = service(".2.");
    final BaseTellerReturnedCheckDetailData savings = service.retrieveReturnedCheck(1L);
    assertEquals("SAVINGS", savings.originType());
    assertEquals("DEP-30", savings.originalReceiptNumber());
    assertEquals("LOAN", service.retrieveReturnedCheck(2L).originType());
  }

  @Test
  void searchPerformsNoWritesAndPersistenceRejectsDuplicateReturns() {
    final String before = snapshot();
    service(".").searchReturnedChecks(null, null, null, null, null, null, null, null, null, null);
    service(".").retrieveReturnedCheck(1L);
    assertEquals(before, snapshot());

    assertThrows(
        DataIntegrityViolationException.class,
        () -> returned(9, 101L, 10, 2, 7, "MXN", RETURN_DATE, "RETURNED", "SAVINGS", "CHK-1"));
  }

  private BaseTellerReadPlatformServiceImpl service(final String hierarchy) {
    final Office office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(hierarchy);
    final AppUser user = mock(AppUser.class);
    when(user.getOffice()).thenReturn(office);
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    when(context.authenticatedUser()).thenReturn(user);
    return new BaseTellerReadPlatformServiceImpl(namedJdbcTemplate, context, null, null);
  }

  private void returned(
      final long id,
      final Long detailId,
      final long clientId,
      final long officeId,
      final long tellerId,
      final String currency,
      final String date,
      final String status,
      final String origin,
      final String checkNumber) {
    jdbcTemplate.update(
        "INSERT INTO m_base_teller_returned_check (id,deposit_id,deposit_check_detail_id,client_id,"
            + "savings_account_id,check_type,check_bank,check_number,amount,currency_code,office_id,"
            + "teller_id,returned_on_date,return_reason,status,origin_type)"
            + " VALUES (?,?,?,?,?,'PERSONAL','Bank',?,125.50,?,?,?,CAST(? AS DATE),'NSF',?,?)",
        id,
        detailId == null ? null : 30L,
        detailId,
        clientId,
        detailId == null ? null : 20L,
        checkNumber,
        currency,
        officeId,
        tellerId,
        date,
        status,
        origin);
  }

  private String snapshot() {
    return jdbcTemplate.queryForObject(
        "SELECT (SELECT md5(string_agg(rc::text, '|' ORDER BY rc.id))"
            + " FROM m_base_teller_returned_check rc) || ':'"
            + " || (SELECT COUNT(*) FROM m_base_teller_returned_check_payment)",
        String.class);
  }

  private static List<Long> ids(final Page<BaseTellerReturnedCheckSearchData> page) {
    return page.getPageItems().stream().map(BaseTellerReturnedCheckSearchData::id).toList();
  }
}
