/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.data.CashAllocationFundingSourceData;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationStandardFundData;
import org.apache.fineract.baseteller.data.VaultFundingSourceData;
import org.apache.fineract.baseteller.data.VaultFundingSourceRequest;
import org.apache.fineract.baseteller.data.VaultStandardFundData;
import org.apache.fineract.baseteller.data.VaultStandardFundRequest;
import org.apache.fineract.baseteller.data.VaultStandardFundRequest.Item;
import org.apache.fineract.baseteller.service.VaultFundingSourcePlatformService.FundingSourceNotFoundException;
import org.apache.fineract.baseteller.service.VaultSettings.OfficeNotFoundException;
import org.apache.fineract.baseteller.service.VaultStandardFundPlatformService.StandardFundNotFoundException;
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

/** WEB-1747: vault standard funds, funding sources and migration 124, against the real schema. */
@Testcontainers
class VaultFundSettingsIntegrationTest {

  private static final List<String> CHANGELOGS =
      List.of(
          "db/changelog/tenant/module/savings/parts/061-create-cash-allocation-schema.xml",
          "db/changelog/tenant/module/savings/parts/122-cash-allocation-drawer-top-ups.xml",
          "db/changelog/tenant/module/savings/parts/123-cash-allocation-vault-limit.xml",
          "db/changelog/tenant/module/savings/parts/124-cash-allocation-standard-fund-and-funding-sources.xml");
  private static final String FUND = "validation.msg.baseTeller.vaultStandardFund.";
  private static final String SOURCE = "validation.msg.baseTeller.vaultFundingSource.";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private AppUser user;
  private Office office;
  private VaultStandardFundPlatformService funds;
  private VaultFundingSourcePlatformService sources;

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
            "m_cash_allocation_funding_source",
            "m_cash_allocation_standard_fund_denomination",
            "m_cash_allocation_standard_fund",
            "m_cash_allocation_vault_limit",
            "m_service_payment_denomination",
            "acc_gl_account",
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
      jdbcTemplate.execute("DROP TABLE IF EXISTS " + table + " CASCADE");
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
        "CREATE TABLE m_service_payment_denomination (id BIGSERIAL PRIMARY KEY, identifier"
            + " VARCHAR(100), currency_code VARCHAR(3), value DECIMAL(19,6), active BOOLEAN)");
    jdbcTemplate.execute(
        "CREATE TABLE acc_gl_account (id BIGINT PRIMARY KEY, name VARCHAR(100), gl_code"
            + " VARCHAR(45), disabled BOOLEAN, manual_journal_entries_allowed BOOLEAN)");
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
    jdbcTemplate.update("INSERT INTO m_currency VALUES ('MXN',2),('USD',2),('EUR',2)");
    jdbcTemplate.update("INSERT INTO m_organisation_currency VALUES ('MXN',2),('USD',2)");
    jdbcTemplate.update(
        "INSERT INTO m_service_payment_denomination (identifier,currency_code,value,active) VALUES"
            + " ('MXN-B1000','MXN',1000,true),('MXN-B500','MXN',500,true),"
            + "('MXN-C10','MXN',10,true),('MXN-B20-OLD','MXN',20,false),('USD-B100','USD',100,true)");
    // 10 bank funding, 11 branch transfers, 12 disabled, 13 closed to manual entries.
    jdbcTemplate.update(
        "INSERT INTO acc_gl_account VALUES (10,'Bancos','1102',false,true),"
            + "(11,'Traspasos','1105',false,true),(12,'Cerrada','1199',true,true),"
            + "(13,'Automatica','1198',false,false)");
    jdbcTemplate.update("INSERT INTO m_role (name) VALUES ('Super user')");
    for (String changelog : CHANGELOGS) apply(changelog);

    user = mock(AppUser.class);
    office = mock(Office.class);
    when(user.getId()).thenReturn(7L);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".");
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    when(context.authenticatedUser()).thenReturn(user);
    final NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(dataSource);
    funds = new VaultStandardFundPlatformService(jdbc, context);
    sources = new VaultFundingSourcePlatformService(jdbc, context);
  }

  @Test
  void migrationGuardsTheSettingsAndGrantsOnlyTheSettingsPermissions() {
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM m_role_permission rp JOIN m_permission p ON p.id=rp.permission_id"
                + " WHERE p.code IN ('READ_BASE_TELLER_VAULT_SETTINGS',"
                + "'UPDATE_BASE_TELLER_VAULT_SETTINGS')"));
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM information_schema.columns WHERE table_name='m_cash_allocation'"
                + " AND column_name IN ('funding_source_id','funding_gl_account_id')"));
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_standard_fund (office_id,currency_code,updated_by,"
            + "updated_on_utc) VALUES (1,'MXN',7,CURRENT_TIMESTAMP)");
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbcTemplate.update(
                "INSERT INTO m_cash_allocation_standard_fund_denomination"
                    + " (standard_fund_id,denomination_identifier,quantity)"
                    + " SELECT id,'MXN-B500',0 FROM m_cash_allocation_standard_fund"));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbcTemplate.update(
                "INSERT INTO m_cash_allocation_funding_source (name,gl_account_id,active,"
                    + "created_by,created_on_utc,updated_by,updated_on_utc)"
                    + " VALUES ('Sin cuenta',999,true,7,CURRENT_TIMESTAMP,7,CURRENT_TIMESTAMP)"));
  }

  @Test
  void standardFundIsPricedFromTheCatalogAndReplacedWhole() {
    final VaultStandardFundData created =
        funds.set(
            1L,
            "mxn",
            fund(item("mxn-b1000", 100L), item("MXN-B500", 200L), item("MXN-C10", 0L)));
    assertEquals(0, new BigDecimal("200000").compareTo(created.amount()));
    assertTrue(created.usable());
    assertEquals(
        List.of(
            new CashAllocationHoldingData("MXN-B1000", 100),
            new CashAllocationHoldingData("MXN-B500", 200)),
        created.denominations());
    assertEquals(7L, created.updatedBy());

    when(user.getId()).thenReturn(8L);
    final VaultStandardFundData replaced = funds.set(1L, "MXN", fund(item("MXN-C10", 5L)));
    assertEquals(0, new BigDecimal("50").compareTo(replaced.amount()));
    assertEquals(List.of(new CashAllocationHoldingData("MXN-C10", 5)), replaced.denominations());
    assertEquals(8L, replaced.updatedBy());
    assertEquals(1, count("SELECT COUNT(*) FROM m_cash_allocation_standard_fund_denomination"));
  }

  @Test
  void contextGetsTheFundInCatalogOrderUnlessADenominationWasDeactivated() {
    funds.set(1L, "MXN", fund(item("MXN-C10", 10L), item("MXN-B1000", 2L)));

    final CashAllocationStandardFundData offered =
        funds.fund(1L, "mxn", List.of("MXN-B1000", "MXN-B500", "MXN-C10"));
    assertEquals(0, new BigDecimal("2100").compareTo(offered.amount()));
    assertEquals(
        List.of(
            new CashAllocationHoldingData("MXN-B1000", 2),
            new CashAllocationHoldingData("MXN-C10", 10)),
        offered.denominations());
    assertNull(funds.fund(1L, "USD", List.of()));
    assertNull(funds.fund(2L, "MXN", List.of()));

    jdbcTemplate.update(
        "UPDATE m_service_payment_denomination SET active=false WHERE identifier='MXN-C10'");
    assertNull(funds.fund(1L, "MXN", List.of("MXN-B1000", "MXN-B500")));
    final VaultStandardFundData listed = funds.retrieve(1L, "MXN").getFirst();
    assertFalse(listed.usable());
    assertNull(listed.amount());
    assertEquals(2, listed.denominations().size());
  }

  @Test
  void invalidStandardFundsAreRejectedWithoutWriting() {
    assertEquals(List.of(FUND + "denominations.required"), fundCodes(null));
    assertEquals(List.of(FUND + "denominations.required"), fundCodes(fund()));
    assertEquals(List.of(FUND + "denominations.empty"), fundCodes(fund(item("MXN-B500", 0L))));
    assertEquals(
        List.of(FUND + "denominations.quantity.invalid"), fundCodes(fund(item("MXN-B500", -1L))));
    assertEquals(
        List.of(FUND + "denominations.quantity.invalid"), fundCodes(fund(item("MXN-B500", null))));
    assertEquals(
        List.of(FUND + "denominations.identifier.required"), fundCodes(fund(item(" ", 1L))));
    assertEquals(
        List.of(FUND + "denominations.duplicate"),
        fundCodes(fund(item("MXN-B500", 1L), item("mxn-b500", 2L))));
    assertEquals(
        List.of(FUND + "denominations.unsupported", FUND + "denominations.unsupported"),
        fundCodes(fund(item("MXN-B20-OLD", 1L), item("USD-B100", 1L))));
    assertEquals(
        List.of(FUND + "currencyCode.not.enabled"),
        codes(() -> funds.set(1L, "EUR", fund(item("MXN-B500", 1L)))));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_standard_fund"));
  }

  @Test
  void standardFundsAreScopedToTheOfficeHierarchyAndCanBeRemoved() {
    funds.set(2L, "MXN", fund(item("MXN-B500", 1L)));
    funds.set(3L, "MXN", fund(item("MXN-B500", 3L)));

    when(office.getHierarchy()).thenReturn(".2.");
    assertEquals(List.of(2L), funds.retrieve(null, null).stream().map(f -> f.officeId()).toList());
    assertThrows(
        OfficeNotFoundException.class, () -> funds.set(3L, "MXN", fund(item("MXN-B500", 1L))));
    assertThrows(OfficeNotFoundException.class, () -> funds.delete(3L, "MXN"));

    funds.delete(2L, "MXN");
    assertNull(funds.fund(2L, "MXN", List.of()));
    assertThrows(StandardFundNotFoundException.class, () -> funds.delete(2L, "MXN"));
    assertEquals(1, count("SELECT COUNT(*) FROM m_cash_allocation_standard_fund_denomination"));
  }

  @Test
  void fundingSourcesNameAPostableAccountAndAreOfferedWhileActive() {
    final VaultFundingSourceData bank =
        sources.create(new VaultFundingSourceRequest(" Fondeo inicial del banco ", 10L, null));
    assertEquals("Fondeo inicial del banco", bank.name());
    assertEquals("1102", bank.glCode());
    assertTrue(bank.active());
    final VaultFundingSourceData transfer =
        sources.create(new VaultFundingSourceRequest("Traspaso de sucursal", 11L, false));

    assertEquals(
        List.of(new CashAllocationFundingSourceData(bank.id(), "Fondeo inicial del banco")),
        sources.active());
    final VaultFundingSourcePlatformService.Snapshot snapshot = sources.forOpening(bank.id());
    assertEquals(10L, snapshot.glAccountId());
    assertTrue(snapshot.accountPostable());
    assertNull(sources.forOpening(transfer.id()));

    when(user.getId()).thenReturn(8L);
    final VaultFundingSourceData moved =
        sources.update(bank.id(), new VaultFundingSourceRequest(null, 11L, null));
    assertEquals("Fondeo inicial del banco", moved.name());
    assertEquals(11L, moved.glAccountId());
    assertEquals(8L, moved.updatedBy());
    assertEquals(7L, moved.createdBy());
    sources.update(bank.id(), new VaultFundingSourceRequest(null, null, false));
    assertEquals(List.of(), sources.active());
    assertEquals(2, sources.retrieve().size());

    // An account closed after the source was set up makes the source unusable for openings.
    sources.update(transfer.id(), new VaultFundingSourceRequest(null, null, true));
    jdbcTemplate.update("UPDATE acc_gl_account SET disabled=true WHERE id=11");
    assertFalse(sources.forOpening(transfer.id()).accountPostable());
  }

  @Test
  void invalidFundingSourcesAreRejected() {
    sources.create(new VaultFundingSourceRequest("Fondeo inicial del banco", 10L, true));

    assertEquals(
        List.of(SOURCE + "name.required", SOURCE + "glAccountId.required"),
        codes(() -> sources.create(new VaultFundingSourceRequest(" ", null, null))));
    assertEquals(
        List.of(SOURCE + "name.too.long"),
        codes(() -> sources.create(new VaultFundingSourceRequest("x".repeat(101), 10L, null))));
    assertEquals(
        List.of(SOURCE + "glAccountId.not.found"),
        codes(() -> sources.create(new VaultFundingSourceRequest("Otro", 999L, null))));
    assertEquals(
        List.of(SOURCE + "glAccountId.not.postable"),
        codes(() -> sources.create(new VaultFundingSourceRequest("Otro", 12L, null))));
    assertEquals(
        List.of(SOURCE + "glAccountId.not.postable"),
        codes(() -> sources.create(new VaultFundingSourceRequest("Otro", 13L, null))));
    assertEquals(
        List.of(SOURCE + "name.duplicate"),
        codes(
            () -> sources.create(new VaultFundingSourceRequest("FONDEO INICIAL DEL BANCO", 11L, null))));
    final Long other = sources.create(new VaultFundingSourceRequest("Otro", 11L, null)).id();
    assertEquals(
        List.of(SOURCE + "name.duplicate"),
        codes(
            () ->
                sources.update(
                    other, new VaultFundingSourceRequest("fondeo inicial del banco", null, null))));
    assertEquals(
        List.of(SOURCE + "request.empty"),
        codes(() -> sources.update(other, new VaultFundingSourceRequest(null, null, null))));
    assertThrows(
        FundingSourceNotFoundException.class,
        () -> sources.update(999L, new VaultFundingSourceRequest("X", null, null)));
    assertEquals(2, count("SELECT COUNT(*) FROM m_cash_allocation_funding_source"));
  }

  @Test
  void everySettingRequiresTheVaultSettingsPermissions() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasReadPermission("BASE_TELLER_VAULT_SETTINGS");
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("UPDATE_BASE_TELLER_VAULT_SETTINGS");

    assertThrows(NoAuthorizationException.class, () -> funds.retrieve(null, null));
    assertThrows(
        NoAuthorizationException.class, () -> funds.set(1L, "MXN", fund(item("MXN-B500", 1L))));
    assertThrows(NoAuthorizationException.class, () -> funds.delete(1L, "MXN"));
    assertThrows(NoAuthorizationException.class, () -> sources.retrieve());
    assertThrows(
        NoAuthorizationException.class,
        () -> sources.create(new VaultFundingSourceRequest("X", 10L, null)));
    assertThrows(
        NoAuthorizationException.class,
        () -> sources.update(1L, new VaultFundingSourceRequest("X", null, null)));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_funding_source"));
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

  private static Item item(final String id, final Long quantity) {
    return new Item(id, quantity);
  }

  private static VaultStandardFundRequest fund(final Item... items) {
    return new VaultStandardFundRequest(Arrays.asList(items));
  }

  private List<String> fundCodes(final VaultStandardFundRequest request) {
    return codes(() -> funds.set(1L, "MXN", request));
  }

  private static List<String> codes(final Runnable call) {
    final PlatformApiDataValidationException failure =
        assertThrows(PlatformApiDataValidationException.class, call::run);
    return failure.getErrors().stream()
        .map(ApiParameterError::getUserMessageGlobalisationCode)
        .toList();
  }

  private int count(final String sql) {
    final Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
    return value == null ? 0 : value;
  }
}
