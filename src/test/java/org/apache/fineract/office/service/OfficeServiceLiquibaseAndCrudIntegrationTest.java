/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.data.OfficeServiceData;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.servicecatalog.ServiceCatalogService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class OfficeServiceLiquibaseAndCrudIntegrationTest {

  private static final String CHANGELOG =
      "db/changelog/tenant/module/savings/parts/045-create-office-services-table.xml";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private NamedParameterJdbcTemplate namedJdbcTemplate;
  private PlatformSecurityContext context;
  private FromJsonHelper fromJsonHelper;
  private TransactionTemplate transaction;
  private OfficeExtensionWritePlatformServiceImpl writeService;

  @BeforeEach
  void setUp() throws Exception {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    this.jdbcTemplate = new JdbcTemplate(dataSource);
    this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    this.namedJdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
    this.context = mock(PlatformSecurityContext.class);
    this.fromJsonHelper = mock(FromJsonHelper.class);

    final AppUser user = mock(AppUser.class);
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".1.");
    when(user.getOffice()).thenReturn(office);
    when(this.context.authenticatedUser()).thenReturn(user);
    writeService =
        new OfficeExtensionWritePlatformServiceImpl(
            jdbcTemplate,
            namedJdbcTemplate,
            context,
            fromJsonHelper,
            mock(ServiceCatalogService.class),
            new OfficeOperationalService(jdbcTemplate, namedJdbcTemplate, context, fromJsonHelper));

    this.jdbcTemplate.execute("DROP SCHEMA public CASCADE");
    this.jdbcTemplate.execute("CREATE SCHEMA public");
    this.jdbcTemplate.execute("CREATE TABLE m_code_value (id INT PRIMARY KEY)");
    this.jdbcTemplate.execute(
        "CREATE TABLE m_permission (grouping text, code text PRIMARY KEY, entity_name text,"
            + " action_name text, can_maker_checker boolean)");
    this.jdbcTemplate.execute(
        "CREATE TABLE m_office (id BIGINT PRIMARY KEY, parent_id BIGINT, hierarchy TEXT)");
    this.jdbcTemplate.update("INSERT INTO m_office VALUES (1, NULL, '.1.')");

    migrate(CHANGELOG);
    jdbcTemplate.update(
        "INSERT INTO m_selfservice_office_service (office_id,service_name) VALUES (1,'Legacy"
            + " walk-in')");
    for (int pass = 0; pass < 2; pass++) {
      migrate("db/changelog/tenant/module/savings/parts/120-m_office_operational_profile.xml");
      migrate("db/changelog/tenant/module/savings/parts/121-office-mobile-stop.xml");
      migrate("db/changelog/tenant/module/savings/parts/122-service-catalog.xml");
    }
  }

  @Test
  void conflictingCodesStopUpgradeWithoutChangingServices() throws Exception {
    String migration = "db/changelog/tenant/module/savings/parts/137-service-catalog-code-case.xml";
    String insert =
        "INSERT INTO m_service_catalog (code, name, created_by, updated_by)"
            + " VALUES (?, 'Service', 'test', 'test')";
    jdbcTemplate.update(insert, "Transfer");
    jdbcTemplate.update(insert, "TRANSFER");
    assertThrows(liquibase.exception.LiquibaseException.class, () -> migrate(migration));
    assertEquals(
        java.util.List.of("TRANSFER", "Transfer"),
        jdbcTemplate.queryForList(
            "SELECT code FROM m_service_catalog ORDER BY id DESC", String.class));

    jdbcTemplate.update("UPDATE m_service_catalog SET code='Other' WHERE code='TRANSFER'");
    migrate(migration);
    migrate(migration);
    assertThrows(
        org.springframework.dao.DuplicateKeyException.class,
        () -> jdbcTemplate.update(insert, "transfer"));
    jdbcTemplate.update("UPDATE m_service_catalog SET deleted_on=NOW() WHERE code='Transfer'");
    assertEquals(1, jdbcTemplate.update(insert, "transfer"));
  }

  private static void migrate(String changelog) throws Exception {
    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final Database database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      final Liquibase liquibase =
          new Liquibase(changelog, new ClassLoaderResourceAccessor(), database);
      liquibase.update(new Contexts(), new LabelExpression());
    }
  }

  @Test
  void migrationPreservesExistingOfficeServiceAndSeedsCatalogPermissions() {
    var existing =
        new OfficeExtensionReadPlatformServiceImpl(jdbcTemplate, context)
            .retrieveOfficeServices(1L)
            .iterator()
            .next();
    assertEquals("Legacy walk-in", existing.getServiceName());
    assertTrue(existing.isActive());
    assertNull(existing.getCatalogServiceId());
    assertEquals(
        6, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM m_permission", Integer.class));
    assertTrue(tableExists("m_office_mobile_stop"));
    assertEquals(
        0,
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_office_operational_profile", Integer.class));
  }

  @Test
  void officeServiceMigrationLoadsAndCrudWorks() {
    assertTrue(tableExists("m_selfservice_office_service"));
    jdbcTemplate.update(
        "DELETE FROM m_selfservice_office_service WHERE service_name='Legacy walk-in'");

    final OfficeExtensionReadPlatformServiceImpl readService =
        new OfficeExtensionReadPlatformServiceImpl(this.jdbcTemplate, this.context);

    final String createJson =
        "{\"serviceName\":\"Cash"
            + " Deposit\",\"serviceExternalId\":\"cash-deposit\",\"workingHours\":\"09:00-17:00\"}";
    final JsonElement createElement = JsonParser.parseString(createJson);
    when(this.fromJsonHelper.parse(createJson)).thenReturn(createElement);
    when(this.fromJsonHelper.extractStringNamed("serviceName", createElement))
        .thenReturn("Cash Deposit");
    when(this.fromJsonHelper.extractStringNamed("serviceExternalId", createElement))
        .thenReturn("cash-deposit");
    when(this.fromJsonHelper.extractStringNamed("workingHours", createElement))
        .thenReturn("09:00-17:00");

    final CommandProcessingResult createResult = writeService.createOfficeService(1L, createJson);
    final Long serviceId = createResult.getResourceId();
    assertNotNull(serviceId);

    Collection<OfficeServiceData> services = readService.retrieveOfficeServices(1L);
    assertEquals(1, services.size());
    OfficeServiceData service = services.iterator().next();
    assertEquals("Cash Deposit", service.getServiceName());
    assertEquals("cash-deposit", service.getServiceExternalId());
    assertEquals("09:00-17:00", service.getWorkingHours());

    final String updateJson =
        "{\"serviceName\":\"Cash Withdrawal\",\"workingHours\":\"10:00-16:00\"}";
    final JsonElement updateElement = JsonParser.parseString(updateJson);
    when(this.fromJsonHelper.parse(updateJson)).thenReturn(updateElement);
    when(this.fromJsonHelper.parameterExists("serviceName", updateElement)).thenReturn(true);
    when(this.fromJsonHelper.extractStringNamed("serviceName", updateElement))
        .thenReturn("Cash Withdrawal");
    when(this.fromJsonHelper.parameterExists("serviceExternalId", updateElement)).thenReturn(false);
    when(this.fromJsonHelper.parameterExists("workingHours", updateElement)).thenReturn(true);
    when(this.fromJsonHelper.extractStringNamed("workingHours", updateElement))
        .thenReturn("10:00-16:00");

    writeService.updateOfficeService(1L, serviceId, updateJson);
    service = readService.retrieveOfficeService(serviceId);
    assertEquals("Cash Withdrawal", service.getServiceName());
    assertEquals("10:00-16:00", service.getWorkingHours());

    writeService.deleteOfficeService(1L, serviceId);
    services = readService.retrieveOfficeServices(1L);
    assertFalse(services.iterator().hasNext());
  }

  @Test
  void assignmentWriteWaitsForOfficeMoveAndRechecksItsScope() throws Exception {
    jdbcTemplate.update("INSERT INTO m_office VALUES (2, 1, '.1.2.')");
    Long serviceId =
        jdbcTemplate.queryForObject(
            "INSERT INTO m_selfservice_office_service (office_id,service_name) VALUES"
                + " (2,'Original') RETURNING id",
            Long.class);
    String body = "{\"active\":false}";
    when(fromJsonHelper.parse(body)).thenReturn(JsonParser.parseString(body));
    var started = new CountDownLatch(1);
    try (var worker = Executors.newSingleThreadExecutor();
        var move = jdbcTemplate.getDataSource().getConnection()) {
      move.setAutoCommit(false);
      try (var statement = move.createStatement()) {
        statement.executeUpdate("UPDATE m_office SET parent_id=3, hierarchy='.3.2.' WHERE id=2");
      }
      var edit =
          worker.submit(
              () -> {
                started.countDown();
                return transaction.execute(
                    status -> writeService.updateOfficeService(2L, serviceId, body));
              });
      try {
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> edit.get(250, TimeUnit.MILLISECONDS));
        move.commit();
      } finally {
        move.rollback();
      }
      var rejected = assertThrows(ExecutionException.class, () -> edit.get(10, TimeUnit.SECONDS));
      var error =
          org.junit.jupiter.api.Assertions.assertInstanceOf(
              WebApplicationException.class, rejected.getCause());
      assertEquals(404, error.getResponse().getStatus());
    }
    assertEquals(
        true,
        jdbcTemplate.queryForObject(
            "SELECT is_active FROM m_selfservice_office_service WHERE id=?",
            Boolean.class,
            serviceId));
  }

  private boolean tableExists(final String tableName) {
    final Integer count =
        this.jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND"
                + " table_name = ?",
            Integer.class,
            tableName);
    return count != null && count > 0;
  }
}
