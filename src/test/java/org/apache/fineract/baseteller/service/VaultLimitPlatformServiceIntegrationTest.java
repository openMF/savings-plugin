/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.data.VaultLimitData;
import org.apache.fineract.baseteller.data.VaultLimitRequest;
import org.apache.fineract.baseteller.service.VaultSettings.OfficeNotFoundException;
import org.apache.fineract.baseteller.service.VaultLimitPlatformService.VaultLimitNotFoundException;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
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

/** WEB-1747: vault limit administration and migration 123, against the real schema. */
@Testcontainers
class VaultLimitPlatformServiceIntegrationTest {

  private static final List<String> CHANGELOGS =
      List.of(
          "db/changelog/tenant/module/savings/parts/061-create-cash-allocation-schema.xml",
          "db/changelog/tenant/module/savings/parts/122-cash-allocation-drawer-top-ups.xml",
          "db/changelog/tenant/module/savings/parts/123-cash-allocation-vault-limit.xml");
  private static final String PREFIX = "validation.msg.baseTeller.vaultLimit.";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private AppUser user;
  private Office office;
  private VaultLimitPlatformService service;

  @BeforeEach
  void setUp() throws Exception {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbcTemplate = new JdbcTemplate(dataSource);
    for (String table :
        List.of(
            "m_cash_allocation_vault_limit",
            "m_cash_allocation_denomination",
            "m_cash_allocation",
            "m_role_permission",
            "m_permission",
            "m_role",
            "m_cashiers",
            "m_appuser",
            "m_office",
            "m_organisation_currency",
            "m_currency",
            "databasechangelog",
            "databasechangeloglock"))
      jdbcTemplate.execute("DROP TABLE IF EXISTS " + table);
    jdbcTemplate.execute(
        "CREATE TABLE m_office (id BIGINT PRIMARY KEY, name VARCHAR(100), hierarchy VARCHAR(100))");
    jdbcTemplate.execute("CREATE TABLE m_appuser (id BIGINT PRIMARY KEY)");
    jdbcTemplate.execute("CREATE TABLE m_cashiers (id BIGINT PRIMARY KEY)");
    jdbcTemplate.execute(
        "CREATE TABLE m_currency (code VARCHAR(3) PRIMARY KEY, decimal_places SMALLINT)");
    jdbcTemplate.execute(
        "CREATE TABLE m_organisation_currency (code VARCHAR(3) PRIMARY KEY, decimal_places"
            + " SMALLINT)");
    jdbcTemplate.execute(
        "CREATE TABLE m_permission (id BIGSERIAL PRIMARY KEY, grouping VARCHAR(100),"
            + " code VARCHAR(100) UNIQUE, entity_name VARCHAR(100), action_name VARCHAR(100),"
            + " can_maker_checker BOOLEAN)");
    jdbcTemplate.execute("CREATE TABLE m_role (id BIGSERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role_permission (role_id BIGINT, permission_id BIGINT,"
            + " UNIQUE(role_id, permission_id))");
    jdbcTemplate.update(
        "INSERT INTO m_office VALUES (1,'Head Office','.'),(2,'Centro','.2.'),(3,'Norte','.3.')");
    jdbcTemplate.update("INSERT INTO m_appuser VALUES (7),(8)");
    // EUR exists but is not enabled for the organization.
    jdbcTemplate.update("INSERT INTO m_currency VALUES ('MXN',2),('JPY',0),('EUR',2)");
    jdbcTemplate.update("INSERT INTO m_organisation_currency VALUES ('MXN',2),('JPY',0)");
    jdbcTemplate.update("INSERT INTO m_role (name) VALUES ('Super user')");
    for (String changelog : CHANGELOGS) apply(changelog);

    user = mock(AppUser.class);
    office = mock(Office.class);
    when(user.getId()).thenReturn(7L);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".");
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    when(context.authenticatedUser()).thenReturn(user);
    service = new VaultLimitPlatformService(new NamedParameterJdbcTemplate(dataSource), context);
  }

  @Test
  void migrationGrantsSuperUserAndGuardsTheLimitRows() {
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM m_role_permission rp JOIN m_role r ON r.id=rp.role_id"
                + " JOIN m_permission p ON p.id=rp.permission_id WHERE r.name='Super user'"
                + " AND p.code IN ('READ_BASE_TELLER_VAULT_SETTINGS','UPDATE_BASE_TELLER_VAULT_SETTINGS')"));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM information_schema.columns WHERE table_name='m_cash_allocation'"
                + " AND column_name='vault_limit'"));
    insertLimit(1, "MXN", "10");
    assertThrows(DataIntegrityViolationException.class, () -> insertLimit(1, "MXN", "20"));
    assertThrows(DataIntegrityViolationException.class, () -> insertLimit(2, "MXN", "0"));
    assertThrows(DataIntegrityViolationException.class, () -> insertLimit(9, "MXN", "10"));
  }

  @Test
  void setCreatesThenReplacesTheLimitThatOpeningsAreCheckedAgainst() {
    assertNull(service.limit(1L, "MXN"));

    final VaultLimitData created = service.set(1L, " mxn ", request("400000"));
    assertEquals(1L, created.officeId());
    assertEquals("Head Office", created.officeName());
    assertEquals("MXN", created.currencyCode());
    assertEquals(0, new BigDecimal("400000").compareTo(created.limitAmount()));
    assertEquals(7L, created.updatedBy());
    assertNotNull(created.updatedOnUtc());

    when(user.getId()).thenReturn(8L);
    final VaultLimitData replaced = service.set(1L, "MXN", request("250000.50"));
    assertEquals(0, new BigDecimal("250000.50").compareTo(replaced.limitAmount()));
    assertEquals(8L, replaced.updatedBy());
    assertEquals(1, count("SELECT COUNT(*) FROM m_cash_allocation_vault_limit"));

    assertEquals(0, new BigDecimal("250000.50").compareTo(service.limit(1L, "mxn")));
    assertNull(service.limit(1L, "JPY"));
    assertNull(service.limit(2L, "MXN"));
  }

  @Test
  void invalidLimitsAreRejectedWithoutWriting() {
    assertEquals(List.of(PREFIX + "limitAmount.required"), codes(() -> service.set(1L, "MXN", null)));
    assertEquals(
        List.of(PREFIX + "limitAmount.required"),
        codes(() -> service.set(1L, "MXN", new VaultLimitRequest(null))));
    assertEquals(
        List.of(PREFIX + "limitAmount.positive"), codes(() -> service.set(1L, "MXN", request("0"))));
    assertEquals(
        List.of(PREFIX + "limitAmount.positive"),
        codes(() -> service.set(1L, "MXN", request("-5"))));
    assertEquals(
        List.of(PREFIX + "limitAmount.precision.invalid"),
        codes(() -> service.set(1L, "MXN", request("10.001"))));
    assertEquals(
        List.of(PREFIX + "limitAmount.precision.invalid"),
        codes(() -> service.set(1L, "JPY", request("10.5"))));
    assertEquals(
        List.of(PREFIX + "limitAmount.precision.invalid"),
        codes(() -> service.set(1L, "MXN", request("12345678901234"))));
    assertEquals(
        List.of(PREFIX + "currencyCode.not.enabled"),
        codes(() -> service.set(1L, "EUR", request("10"))));
    assertEquals(
        List.of(PREFIX + "currencyCode.invalid"), codes(() -> service.set(1L, "MX", request("10"))));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_vault_limit"));
  }

  @Test
  void usersManageAndSeeOnlyTheOfficesInTheirHierarchy() {
    service.set(2L, "MXN", request("100"));
    service.set(3L, "MXN", request("300"));
    service.set(3L, "JPY", request("30"));
    assertEquals(
        List.of("Centro:MXN", "Norte:JPY", "Norte:MXN"), labels(service.retrieve(null, null)));
    assertEquals(List.of("Norte:JPY", "Norte:MXN"), labels(service.retrieve(3L, null)));
    assertEquals(List.of("Norte:JPY"), labels(service.retrieve(null, "jpy")));

    when(office.getHierarchy()).thenReturn(".2.");
    assertEquals(List.of("Centro:MXN"), labels(service.retrieve(null, null)));
    assertEquals(List.of(), labels(service.retrieve(3L, null)));
    service.set(2L, "JPY", request("20"));
    assertThrows(OfficeNotFoundException.class, () -> service.set(3L, "MXN", request("1")));
    assertThrows(OfficeNotFoundException.class, () -> service.set(1L, "MXN", request("1")));
    assertThrows(OfficeNotFoundException.class, () -> service.set(null, "MXN", request("1")));
    assertThrows(OfficeNotFoundException.class, () -> service.delete(3L, "MXN"));
    assertEquals(0, new BigDecimal("300").compareTo(service.limit(3L, "MXN")));
  }

  @Test
  void deletingALimitLiftsIt() {
    service.set(2L, "MXN", request("100"));

    service.delete(2L, "mxn");

    assertNull(service.limit(2L, "MXN"));
    assertThrows(VaultLimitNotFoundException.class, () -> service.delete(2L, "MXN"));
  }

  @Test
  void eachOperationRequiresItsVaultLimitPermission() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasReadPermission("BASE_TELLER_VAULT_SETTINGS");
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("UPDATE_BASE_TELLER_VAULT_SETTINGS");

    assertThrows(NoAuthorizationException.class, () -> service.retrieve(null, null));
    assertThrows(NoAuthorizationException.class, () -> service.set(1L, "MXN", request("10")));
    assertThrows(NoAuthorizationException.class, () -> service.delete(1L, "MXN"));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_vault_limit"));
  }

  private static void apply(final String changelog) throws Exception {
    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final Database database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      new Liquibase(changelog, new ClassLoaderResourceAccessor(), database)
          .update(new Contexts(), new LabelExpression());
    }
  }

  private void insertLimit(final long officeId, final String currency, final String amount) {
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_vault_limit"
            + " (office_id,currency_code,limit_amount,updated_by,updated_on_utc)"
            + " VALUES (?,?,?,7,CURRENT_TIMESTAMP)",
        officeId,
        currency,
        new BigDecimal(amount));
  }

  private static VaultLimitRequest request(final String amount) {
    return new VaultLimitRequest(new BigDecimal(amount));
  }

  private static List<String> codes(final Runnable call) {
    final PlatformApiDataValidationException failure =
        assertThrows(PlatformApiDataValidationException.class, call::run);
    return failure.getErrors().stream()
        .map(ApiParameterError::getUserMessageGlobalisationCode)
        .toList();
  }

  private static List<String> labels(final List<VaultLimitData> limits) {
    return limits.stream().map(limit -> limit.officeName() + ":" + limit.currencyCode()).toList();
  }

  private int count(final String sql) {
    final Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
    return value == null ? 0 : value;
  }
}
