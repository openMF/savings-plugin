/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.staff.domain.Staff;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class CreditPaymentCashierResolverIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  private static final LocalDate DATE = LocalDate.of(2026, 9, 15);
  private JdbcTemplate jdbc;
  private CreditPaymentCashierResolver resolver;
  private AppUser user;

  @BeforeEach
  void setUp() throws Exception {
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    jdbc.execute("DROP SCHEMA public CASCADE");
    jdbc.execute("CREATE SCHEMA public");
    jdbc.execute("CREATE TABLE m_office(id bigint PRIMARY KEY)");
    jdbc.execute(
        "CREATE TABLE m_staff(id bigint PRIMARY KEY,office_id bigint REFERENCES m_office,is_active"
            + " boolean NOT NULL)");
    jdbc.execute(
        "CREATE TABLE m_appuser(id bigint PRIMARY KEY,office_id bigint REFERENCES m_office,staff_id"
            + " bigint REFERENCES m_staff,is_deleted boolean NOT NULL DEFAULT false)");
    jdbc.execute(
        "CREATE TABLE m_tellers(id bigint PRIMARY KEY,office_id bigint REFERENCES m_office,state"
            + " int,valid_from date,valid_to date)");
    jdbc.execute(
        "CREATE TABLE m_cashiers(id bigint PRIMARY KEY,staff_id bigint REFERENCES m_staff,teller_id"
            + " bigint REFERENCES m_tellers,start_date date,end_date date,full_day"
            + " boolean,start_time varchar(10),end_time varchar(10))");
    jdbc.update("INSERT INTO m_office VALUES (1),(2)");
    jdbc.update("INSERT INTO m_staff VALUES (3,1,true),(4,1,true)");
    jdbc.update("INSERT INTO m_appuser(id,office_id,staff_id) VALUES (5,1,3)");
    jdbc.update("INSERT INTO m_tellers VALUES (6,1,300,NULL,NULL)");
    jdbc.update("INSERT INTO m_cashiers VALUES (7,3,6,NULL,NULL,true,NULL,NULL)");
    final Office office = entity(Office.class, 1L);
    final Staff staff = entity(Staff.class, 3L);
    ReflectionTestUtils.setField(staff, "office", office);
    user = entity(AppUser.class, 5L);
    ReflectionTestUtils.setField(user, "office", office);
    ReflectionTestUtils.setField(user, "staff", staff);
    ThreadLocalContextUtil.setTenant(
        new FineractPlatformTenant(1L, "default", "Default", "UTC", null));
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
    resolver = new CreditPaymentCashierResolver(jdbc);
  }

  @AfterEach
  void reset() {
    ThreadLocalContextUtil.reset();
  }

  @Test
  void resolvesAuthoritativeIdsInAReadOnlyTransaction() throws Exception {
    try (var connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      connection.setReadOnly(true);
      connection.setAutoCommit(false);
      var reader =
          new CreditPaymentCashierResolver(
              new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
      var cashier = reader.resolve(user);
      assertEquals(7L, cashier.getId());
      assertEquals(6L, cashier.getTellerId());
      assertEquals(1L, cashier.getOfficeId());
      assertEquals(3L, cashier.getStaffId());
      connection.rollback();
    }
  }

  @Test
  void missingStaffAndOfficeHaveDistinctActionableErrors() {
    jdbc.update("UPDATE m_appuser SET staff_id=NULL");
    error("cashier.context.required");
    jdbc.update("UPDATE m_appuser SET staff_id=3,office_id=NULL");
    error("cashier.office.required");
    jdbc.update("UPDATE m_appuser SET office_id=1");
    ReflectionTestUtils.setField(user, "office", null);
    error("cashier.office.required");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DELETE FROM m_cashiers",
        "UPDATE m_cashiers SET staff_id=4",
        "UPDATE m_cashiers SET end_date='2026-09-14'",
        "UPDATE m_cashiers SET start_date='2026-09-16'",
        "UPDATE m_tellers SET office_id=2",
        "UPDATE m_tellers SET state=100",
        "UPDATE m_tellers SET state=400",
        "UPDATE m_tellers SET state=600",
        "UPDATE m_tellers SET valid_from='2026-09-16'",
        "UPDATE m_tellers SET valid_to='2026-09-14'",
        "UPDATE m_cashiers SET full_day=false,start_time='00:00',end_time='00:00'"
      })
  void rejectsIneligibleAssignments(String sql) {
    jdbc.update(sql);
    error("cashier.not.allocated");
  }

  @Test
  void dateBoundariesAreInclusiveAndFollowTenantBusinessDate() {
    jdbc.update("UPDATE m_cashiers SET start_date=?,end_date=?", DATE, DATE);
    jdbc.update("UPDATE m_tellers SET valid_from=?,valid_to=?", DATE, DATE);
    assertEquals(7L, resolver.resolve(user).getId());
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE.plusDays(1))));
    error("cashier.not.allocated");
  }

  @Test
  void refusesOverlappingEligibleAssignments() {
    jdbc.update("INSERT INTO m_cashiers VALUES (8,3,6,NULL,NULL,true,NULL,NULL)");
    error("cashier.allocation.ambiguous");
    jdbc.update("UPDATE m_cashiers SET end_date='2026-09-14' WHERE id=8");
    assertEquals(7L, resolver.resolve(user).getId());
  }

  @Test
  void rechecksStaffEligibilityAndCurrentAssociations() {
    resolver.resolve(user);
    jdbc.update("UPDATE m_staff SET is_active=false WHERE id=3");
    error("cashier.staff.inactive");
    jdbc.update("UPDATE m_staff SET is_active=true,office_id=2 WHERE id=3");
    error("cashier.office.mismatch");
    jdbc.update("UPDATE m_staff SET office_id=1 WHERE id=3");
    jdbc.update("UPDATE m_appuser SET staff_id=4");
    error("cashier.context.changed");
    jdbc.update("UPDATE m_appuser SET staff_id=3,office_id=2");
    error("cashier.context.changed");
    jdbc.update("UPDATE m_appuser SET is_deleted=true");
    error("cashier.context.changed");
  }

  private void error(String suffix) {
    var error =
        assertThrows(GeneralPlatformDomainRuleException.class, () -> resolver.resolve(user));
    assertEquals(
        "error.msg.base.teller.credit.payment." + suffix, error.getGlobalisationMessageCode());
  }

  private static <T> T entity(Class<T> type, Long id) throws Exception {
    var constructor = type.getDeclaredConstructor();
    constructor.setAccessible(true);
    T entity = constructor.newInstance();
    ReflectionTestUtils.setField(entity, "id", id);
    return entity;
  }
}
