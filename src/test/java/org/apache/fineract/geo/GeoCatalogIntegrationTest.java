/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import static org.apache.fineract.geo.GeoCatalogCsvTest.FIRST;
import static org.apache.fineract.geo.GeoCatalogCsvTest.HEADER;
import static org.apache.fineract.geo.GeoCatalogCsvTest.input;
import static org.junit.jupiter.api.Assertions.*;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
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
class GeoCatalogIntegrationTest {
  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static JdbcTemplate jdbc;
  private static TransactionTemplate transaction;
  private static GeoCatalogImportService importer;
  private static final String OTHER_CITY =
      "MX,MÉXICO,01,AGUASCALIENTES,01001,VILLA DE ÁLAMOS,"
          + "01001002,JARDINES,010010020001,10010020001,JARDÍN,COLONIA,00123\n";
  private static final String OTHER_STATE =
      "MX,MÉXICO,32,ZACATECAS,32001,VILLA DE ÁLAMOS,"
          + "32001001,CENTRO,320010010001,320010010001,CENTRO,COLONIA,98000\n";

  @BeforeAll
  static void installMigration() throws Exception {
    var source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(source);
    jdbc.execute("CREATE TABLE m_code (id INT PRIMARY KEY, code_name VARCHAR(100))");
    jdbc.execute(
        "CREATE TABLE m_code_value (id INT PRIMARY KEY, code_id INT, code_value VARCHAR(100), is_active BOOLEAN)");
    jdbc.execute(
        "CREATE TABLE m_permission (grouping VARCHAR(100), code VARCHAR(100), entity_name VARCHAR(100), action_name VARCHAR(100), can_maker_checker BOOLEAN)");
    jdbc.update("INSERT INTO m_code VALUES (1, 'STATE')");
    jdbc.update("INSERT INTO m_code_value VALUES (1,1,'AGU',true), (2,1,'ZAC',true)");
    try (var connection = source.getConnection()) {
      var database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      var liquibase =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/108-geographic-catalog.xml",
              new ClassLoaderResourceAccessor(),
              database);
      liquibase.update(new Contexts(), new LabelExpression());
    }
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    importer = new GeoCatalogImportService(jdbc, new NamedParameterJdbcTemplate(jdbc));
  }

  @AfterEach
  void resetTenantContext() {
    ThreadLocalContextUtil.reset();
  }

  @Test
  void importsAtomicallyAndServesScopedCatalogWithLeadingZerosAndLargeResults() {
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier("geo-test").build());
    var read = new GeoCatalogReadService(jdbc);
    assertFalse(read.countries().getFirst().hasCatalog());
    assertThrows(
        AbstractPlatformResourceNotFoundException.class, () -> read.postalCode("MX", "00123"));

    String largeList =
        IntStream.rangeClosed(10, 366)
            .mapToObj(
                i ->
                    "MX,MÉXICO,01,AGUASCALIENTES,01001,VILLA DE ÁLAMOS,01001001,CENTRO,"
                        + String.format("01001001%04d", i)
                        + ",0,JARDÍN,FRACCIONAMIENTO,00124\n")
            .collect(Collectors.joining());
    String csv = HEADER + FIRST + OTHER_CITY + OTHER_STATE + largeList;
    var imported = transaction.execute(status -> importer.importMexico(input(csv)));
    assertEquals(360, imported.validRows());
    assertTrue(read.countries().getFirst().hasCatalog());
    assertEquals(2, read.postalCode("MX", "00123").cities().size());
    assertEquals(357, read.postalCode("MX", "00124").settlements().size());
    assertEquals(
        357, read.settlements("01001001", "00124").stream().map(s -> s.id()).distinct().count());
    assertEquals(
        "00123", read.municipalities("01", "Ál", 20).items().getFirst().representativePostalCode());
    assertEquals("32001", read.municipalities("32", "AL", 1).items().getFirst().id());
    assertEquals(0, read.municipalities("01", "%", 20).matches());
    assertThrows(
        PlatformApiDataValidationException.class, () -> read.settlements("01001002", "00124"));

    jdbc.update(
        "UPDATE m_geo_municipality SET display_name = 'Villa de los Álamos' WHERE id = '01001'");
    var reimported = transaction.execute(status -> importer.importMexico(input(csv)));
    assertEquals(0, reimported.insertedRecords());
    assertEquals(0, reimported.updatedRecords());
    assertEquals(
        "Villa de los Álamos", read.municipalities("01", "ál", 20).items().getFirst().name());

    assertThrows(
        GeoCatalogCsv.Invalid.class,
        () ->
            transaction.execute(
                status ->
                    importer.importMexico(
                        input(HEADER + FIRST.replace("JARDÍN, NORTE", "RENOMBRADO") + FIRST))));
    assertEquals("Jardín, Norte", read.postalCode("MX", "00123").settlements().getFirst().name());
    assertEquals(imported.catalogCounts(), importer.counts());
  }
}
