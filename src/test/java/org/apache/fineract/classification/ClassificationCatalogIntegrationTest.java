/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static org.apache.fineract.classification.ClassificationCatalogFixtures.SCIAN;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SCIAN_RISKS;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SINCO;
import static org.apache.fineract.classification.ClassificationCatalogFixtures.SINCO_RISKS;
import static org.apache.fineract.classification.ClassificationFilesTest.input;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.util.List;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.classification.ClassificationViews.IndustryClass;
import org.apache.fineract.classification.ClassificationViews.Node;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Migration 118 and the catalog services against PostgreSQL, without the Fineract runtime. */
@Testcontainers
class ClassificationCatalogIntegrationTest {
  private static final String MIGRATION =
      "db/changelog/tenant/module/savings/parts/118-economic-classification-catalog.xml";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static DataSource source;
  private static JdbcTemplate jdbc;
  private static TransactionTemplate transaction;

  private ClassificationCatalogStore store;
  private ClassificationImportService importer;
  private IndustryCatalogReadService industry;
  private OccupationCatalogReadService occupations;
  private ClassificationRiskService risks;
  private ClassificationLegalFigureCatalog adapter;

  @BeforeAll
  static void migrate() throws Exception {
    source = dataSource(POSTGRES.getDatabaseName());
    jdbc = new JdbcTemplate(source);
    stubFineractTables(jdbc);
    update(source);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
  }

  @BeforeEach
  void services() {
    jdbc.execute(
        """
        TRUNCATE m_occupation_industry_rule, m_classification_risk_change, m_classification_import,
          m_legal_figure_shareholding, m_industry_node, m_industry_catalog, m_occupation,
          m_occupation_catalog RESTART IDENTITY CASCADE
        """);
    store = new ClassificationCatalogStore(jdbc);
    importer = new ClassificationImportService(jdbc, store);
    var cache = new ClassificationCache();
    industry = new IndustryCatalogReadService(jdbc, store, cache);
    occupations = new OccupationCatalogReadService(jdbc, store, cache);
    var context = mock(PlatformSecurityContext.class);
    var user = mock(AppUser.class);
    when(user.getId()).thenReturn(1L);
    when(context.authenticatedUser()).thenReturn(user);
    risks = new ClassificationRiskService(jdbc, store, context);
    adapter = new ClassificationLegalFigureCatalog(jdbc);
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier("catalog-test").build());
  }

  @AfterEach
  void resetTenant() {
    ThreadLocalContextUtil.reset();
  }

  // ------------------------------------------------------------------ schema

  @Test
  void freshSchemaEnforcesLevelsRisksAndPermissions() {
    assertThat(
            jdbc.queryForList(
                "SELECT code FROM m_permission WHERE code LIKE '%CLASSIFICATION%' OR code LIKE '%RISK%' OR code LIKE '%RULE%' ORDER BY code",
                String.class))
        .containsExactly(
            "IMPORT_CLASSIFICATION_CATALOG",
            "READ_CLASSIFICATION_CATALOG",
            "UPDATE_INDUSTRY_CLASS_RISK",
            "UPDATE_INDUSTRY_CLASS_RISK_CHECKER",
            "UPDATE_OCCUPATION_INDUSTRY_RULE",
            "UPDATE_OCCUPATION_INDUSTRY_RULE_CHECKER",
            "UPDATE_OCCUPATION_RISK",
            "UPDATE_OCCUPATION_RISK_CHECKER");
    importIndustry("0001", SCIAN, null, null);
    long catalog = jdbc.queryForObject("SELECT id FROM m_industry_catalog", Long.class);
    long rama = nodeId("2111");
    // A class needs six digits and a parent; only classes carry risk; sectors need a group.
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO m_industry_node (catalog_id, code, level, parent_id, name, name_search, display_code) VALUES (?, '21119', 'CLASE', ?, 'x', 'x', '21119')",
                    catalog,
                    rama))
        .hasMessageContaining("ck_industry_node_level");
    assertThatThrownBy(
            () -> jdbc.update("UPDATE m_industry_node SET risk_level = 'HIGH' WHERE id = ?", rama))
        .hasMessageContaining("ck_industry_node_level");
    assertThatThrownBy(
            () -> jdbc.update("UPDATE m_industry_node SET economic_group = NULL WHERE code = '21'"))
        .hasMessageContaining("ck_industry_node_level");
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE m_industry_node SET risk_level = 'SEVERE' WHERE code = '211112'"))
        .hasMessageContaining("ck_industry_node_level");
    // The legal figure shareholding now references the catalogs.
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO m_legal_figure_shareholding (figure_id, shares, industry_class_id) VALUES (1, 1, 999999)"))
        .hasMessageContaining("fk_lf_shares_industry_class");
  }

  @Test
  void upgradeStopsWhenShareholdingsReferenceMissingEntries() throws Exception {
    jdbc.execute("CREATE DATABASE orphan_upgrade");
    DataSource orphanSource = dataSource("orphan_upgrade");
    var orphanJdbc = new JdbcTemplate(orphanSource);
    stubFineractTables(orphanJdbc);
    orphanJdbc.update(
        "INSERT INTO m_legal_figure_shareholding (figure_id, shares, industry_class_id) VALUES (1, 10, 157201)");

    assertThatThrownBy(() -> update(orphanSource))
        .hasStackTraceContaining("references SCIAN or SINCO entries that do not exist");

    orphanJdbc.update("DELETE FROM m_legal_figure_shareholding");
    update(orphanSource);
    assertEquals(
        2,
        orphanJdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_name IN ('fk_lf_shares_industry_class', 'fk_lf_shares_occupation')",
            Integer.class));
    update(orphanSource); // Rerunning the changelog is a no-op.
  }

  // ------------------------------------------------------------------ imports

  @Test
  void reimportsAreIdempotentKeepIdsAndDeactivateAbsentNodes() {
    var first = importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    assertEquals(31, first.inserted());
    assertEquals(8, first.activeEntries());
    assertEquals(2, first.riskChanges());
    assertTrue(first.active());
    assertEquals(31, first.structureRows());

    var again = importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    assertEquals(0, again.inserted() + again.updated() + again.deactivated() + again.riskChanges());
    assertEquals(31, again.unchanged());

    long gas = nodeId("211112");
    long postal = nodeId("491110");
    String withoutPostal =
        SCIAN
            .replace("Extracción sintética de gas natural no asociado", "Gas natural sintético")
            .replaceAll("(?m)^49[0-9]*,.*\\n", "");
    var renamed = importIndustry("0001", withoutPostal, null, null);
    assertEquals(0, renamed.inserted());
    assertEquals(1, renamed.updated());
    assertEquals(4, renamed.deactivated());
    assertEquals(7, renamed.activeEntries());
    assertEquals(gas, nodeId("211112"));
    var catalog = industry.activeCatalog();
    assertEquals("Gas natural sintético", industry.classByCode(catalog, "211112").name());
    assertEquals(RiskLevel.HIGH, industry.classByCode(catalog, "211112").riskLevel());
    assertFalse(industry.classByCode(catalog, "491110").active());
    assertThat(industry.search(catalog, "postal", 10).items()).isEmpty();
    assertFalse(adapter.isActiveScianClass(postal));

    var restored = importIndustry("0001", SCIAN, null, null);
    assertEquals(5, restored.updated());
    assertEquals(postal, nodeId("491110"));
    assertTrue(adapter.isActiveScianClass(postal));
    assertEquals(
        4, jdbc.queryForObject("SELECT COUNT(*) FROM m_classification_import", Integer.class));
  }

  @Test
  void rejectedImportsRollBackEveryChange() {
    importIndustry("0001", SCIAN, null, null);
    long revision = industry.activeCatalog().revision();
    var error =
        assertThrows(
            ClassificationCsv.Invalid.class,
            () ->
                importIndustry(
                    "0001",
                    SCIAN.replace("Minería sintética", "Minería renombrada"),
                    "code,risk_level\n999999,HIGH\n",
                    null));
    assertEquals("unknown-code", error.reason());
    assertEquals("riskLevels", error.file());
    assertEquals(1, error.row());
    assertEquals("Minería sintética", industry.sectors(industry.activeCatalog()).get(1).name());
    assertEquals(revision, industry.activeCatalog().revision());
    assertEquals(
        1, jdbc.queryForObject("SELECT COUNT(*) FROM m_classification_import", Integer.class));

    assertEquals(
        "invalid-version",
        assertThrows(ClassificationCsv.Invalid.class, () -> importIndustry("23", SCIAN, null, null))
            .reason());
    assertEquals(
        "missing-file",
        assertThrows(
                ClassificationCsv.Invalid.class, () -> importIndustry("0002", null, null, null))
            .reason());
    assertEquals(
        "unknown-catalog-version",
        assertThrows(
                ClassificationCsv.Invalid.class,
                () -> importIndustry("0002", null, SCIAN_RISKS, null))
            .reason());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM m_industry_catalog", Integer.class));
  }

  @Test
  void versionsAreStagedUntilActivated() {
    importIndustry("0001", SCIAN, null, null);
    long oldGas = nodeId("211112");
    var staged =
        importIndustry("0002", SCIAN.replace("Aserraderos", "Aserraderos nuevos"), null, null);
    assertFalse(staged.active());
    var metadata = industry.metadata();
    assertEquals("0001", metadata.activeVersion());
    assertEquals(8, metadata.activeEntries());
    assertThat(metadata.versions())
        .extracting(ClassificationViews.CatalogVersion::version)
        .containsExactly("0002", "0001");
    assertEquals(RiskLevel.LOW, metadata.defaultRiskLevel());
    var before = industry.search(industry.activeCatalog(), "aserraderos", 5);
    assertEquals("0001", before.catalog().version());

    var activated = importIndustry("0002", null, "code,risk_level\n321111,HIGH\n", true);
    assertTrue(activated.active());
    assertEquals(1, activated.riskChanges());
    var catalog = industry.activeCatalog();
    assertEquals("0002", catalog.version());
    var after = industry.search(catalog, "aserraderos", 5);
    assertEquals("Aserraderos nuevos sintéticos", after.items().getFirst().name());
    assertEquals(RiskLevel.HIGH, after.items().getFirst().riskLevel());
    // Records keep pointing at the old version's ids, which are no longer selectable.
    assertFalse(adapter.isActiveScianClass(oldGas));
    assertTrue(adapter.isActiveScianClass(industry.classByCode(catalog, "211112").id()));
    assertEquals("0001", industry.classById(oldGas).catalog().version());
  }

  // ------------------------------------------------------------------ reads

  @Test
  void navigatesTheHierarchyIncludingGroupedSectors() {
    importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    var catalog = industry.activeCatalog();

    var sectors = industry.sectors(catalog);
    assertThat(sectors)
        .extracting(ClassificationViews.Sector::displayCode)
        .containsExactly("11", "21", "31–33", "48–49");
    assertThat(sectors)
        .extracting(ClassificationViews.Sector::economicGroup)
        .containsExactly("PRIMARIA", "SECUNDARIA", "SECUNDARIA", "TERCIARIA");

    for (String code : List.of("31", "31-33", "31–33")) {
      var manufacturing = industry.children(catalog, code);
      assertEquals("SUBSECTOR", manufacturing.childLevel());
      assertEquals("31–33", manufacturing.parent().displayCode());
      assertThat(manufacturing.nodes()).extracting(Node::code).containsExactly("311", "321");
    }
    assertThat(industry.children(catalog, "48").nodes())
        .extracting(Node::code)
        .containsExactly("481", "491");
    assertThat(industry.children(catalog, "211").nodes())
        .extracting(Node::code)
        .containsExactly("2111");

    var rama = industry.children(catalog, "2111");
    assertEquals("SUBRAMA", rama.childLevel());
    assertThat(rama.nodes()).isEmpty();
    assertThat(rama.subramas())
        .extracting(g -> g.subrama().code())
        .containsExactly("21111", "21112");
    var oil = rama.subramas().getFirst().classes();
    assertThat(oil).extracting(Node::code).containsExactly("211111", "211112");
    assertEquals(RiskLevel.HIGH, oil.get(1).riskLevel());
    assertTrue(oil.get(1).riskLevelConfigured());
    var unconfigured = rama.subramas().get(1).classes().getFirst();
    assertEquals(RiskLevel.LOW, unconfigured.riskLevel());
    assertFalse(unconfigured.riskLevelConfigured());

    var subrama = industry.children(catalog, "21111");
    assertEquals("CLASE", subrama.childLevel());
    assertThat(subrama.nodes()).extracting(Node::code).containsExactly("211111", "211112");

    assertValidation(() -> industry.children(catalog, "211112"), "industry.node.has.no.children");
    assertValidation(() -> industry.children(catalog, "2x"), "industry.node.code.invalid");
    assertThrows(
        AbstractPlatformResourceNotFoundException.class, () -> industry.children(catalog, "32"));
  }

  @Test
  void classesCarryTheirFullHierarchyAndEconomicGroup() {
    importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    var catalog = industry.activeCatalog();
    IndustryClass gas = industry.classByCode(catalog, "211112");
    assertEquals("SECUNDARIA", gas.economicGroup());
    assertEquals(RiskLevel.HIGH, gas.riskLevel());
    assertEquals(new ClassificationViews.CatalogRef("SCIAN_MX", "0001"), gas.catalog());
    assertThat(gas.path())
        .extracting(ClassificationViews.PathNode::level)
        .containsExactly("SECTOR", "SUBSECTOR", "RAMA", "SUBRAMA");
    assertThat(gas.path())
        .extracting(ClassificationViews.PathNode::code)
        .containsExactly("21", "211", "2111", "21111");
    var wood = industry.classByCode(catalog, "321111");
    assertEquals("31–33", wood.path().getFirst().displayCode());
    assertEquals(wood, industry.classById(wood.id()));

    assertValidation(() -> industry.classByCode(catalog, "2111"), "industry.class.code.invalid");
    assertThrows(
        AbstractPlatformResourceNotFoundException.class,
        () -> industry.classByCode(catalog, "999999"));
    assertThrows(
        AbstractPlatformResourceNotFoundException.class, () -> industry.classById(nodeId("2111")));
  }

  @Test
  void searchesByCodePrefixAndAccentInsensitiveNames() {
    importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    var catalog = industry.activeCatalog();

    var prefix = industry.search(catalog, "2111", 25);
    assertEquals("CODE", prefix.matchedBy());
    assertThat(prefix.items())
        .extracting(IndustryClass::code)
        .containsExactly("211111", "211112", "211121");
    assertThat(industry.search(catalog, "211112", 25).items())
        .extracting(IndustryClass::code)
        .containsExactly("211112");
    assertThat(industry.search(catalog, "4", 25).items())
        .extracting(IndustryClass::code)
        .containsExactly("481111", "491110");

    var gas = industry.search(catalog, "GAS NATURÁL", 25);
    assertEquals("NAME", gas.matchedBy());
    assertThat(gas.items()).extracting(IndustryClass::code).containsExactly("211112");
    assertThat(industry.search(catalog, "natural gas", 25).items()).hasSize(1);
    assertThat(industry.search(catalog, "extraccion", 25).items())
        .extracting(IndustryClass::code)
        .containsExactly("211121", "211112", "211111");
    // A name starting with the query ranks before names that only contain it.
    assertThat(industry.search(catalog, "servicios", 25).items().getFirst().code())
        .isEqualTo("491110");

    var limited = industry.search(catalog, "sintética", 2);
    assertEquals(2, limited.items().size());
    assertTrue(limited.truncated());
    assertThat(industry.search(catalog, "%", 25).items()).isEmpty();
  }

  @Test
  void occupationsSearchByCodeAndNameAndReportTheirMajorGroup() {
    importOccupations("0001", SINCO, SINCO_RISKS, null);
    var catalog = occupations.activeCatalog();
    var engineers = occupations.search(catalog, "INGENIEROS sinteticos", 20);
    assertThat(engineers.items())
        .extracting(ClassificationViews.Occupation::code)
        .containsExactly("2271", "2272");
    assertEquals("2", engineers.items().getFirst().majorGroup());
    assertEquals(RiskLevel.LOW, engineers.items().getFirst().riskLevel());
    var cleaning = occupations.search(catalog, "91", 20).items();
    assertThat(cleaning).extracting(ClassificationViews.Occupation::code).containsExactly("9111");
    assertEquals(RiskLevel.MEDIUM, cleaning.getFirst().riskLevel());
    assertTrue(cleaning.getFirst().riskLevelConfigured());
    assertEquals(cleaning.getFirst(), occupations.byId(cleaning.getFirst().id()));
    assertEquals("SINCO_MX", occupations.metadata().code());
    assertEquals(3, occupations.metadata().activeEntries());

    var reimport = importOccupations("0001", SINCO.replaceAll("(?m)^2272,.*\\n", ""), null, null);
    assertEquals(1, reimport.deactivated());
    assertThat(occupations.search(occupations.activeCatalog(), "telecomunicaciones", 20).items())
        .isEmpty();
  }

  // ------------------------------------------------------------------ risk maintenance

  @Test
  void riskCommandsLogEffectiveChangesAndInvalidateCachedReads() {
    importIndustry("0001", SCIAN, SCIAN_RISKS, null);
    importOccupations("0001", SINCO, null, null);
    var before = industry.search(industry.activeCatalog(), "211112", 5);
    assertEquals(RiskLevel.HIGH, before.items().getFirst().riskLevel());

    long gas = risks.activeEntryId(Family.INDUSTRY, "211112");
    var result = risks.updateRisk(Family.INDUSTRY, gas, "{\"riskLevel\":\"LOW\"}");
    assertEquals(gas, result.getResourceId());
    assertEquals("HIGH", result.getChanges().get("previousRiskLevel"));
    var after = industry.search(industry.activeCatalog(), "211112", 5);
    assertEquals(RiskLevel.LOW, after.items().getFirst().riskLevel());
    assertTrue(after.items().getFirst().riskLevelConfigured());

    // Same value: nothing changes and nothing is logged.
    assertThat(risks.updateRisk(Family.INDUSTRY, gas, "{\"riskLevel\":\"LOW\"}").getChanges())
        .isNullOrEmpty();
    // Configuring LOW on an unconfigured class changes no effective level.
    long associated = risks.activeEntryId(Family.INDUSTRY, "211121");
    assertThat(
            risks.updateRisk(Family.INDUSTRY, associated, "{\"riskLevel\":\"LOW\"}").getChanges())
        .containsOnlyKeys("riskLevel");
    long engineer = risks.activeEntryId(Family.OCCUPATION, "2271");
    risks.updateRisk(Family.OCCUPATION, engineer, "{\"riskLevel\":\"HIGH\"}");

    var changes = store.riskChanges(0, true, 100);
    assertThat(changes)
        .extracting(
            c ->
                c.entryCode()
                    + ":"
                    + c.previousRiskLevel()
                    + ">"
                    + c.newRiskLevel()
                    + ":"
                    + c.source())
        .containsExactly(
            "211112:LOW>HIGH:IMPORT",
            "211111:LOW>MEDIUM:IMPORT",
            "211112:HIGH>LOW:COMMAND",
            "2271:LOW>HIGH:COMMAND");
    assertThat(changes.get(0).importId()).isNotNull();
    assertNull(changes.get(2).importId());
    assertEquals("SINCO_MX", changes.get(3).catalog().code());
    assertThat(store.riskChanges(changes.get(1).id(), true, 1)).hasSize(1);
    jdbc.update(
        "UPDATE m_classification_risk_change SET processed_on = CURRENT_TIMESTAMP WHERE id = ?",
        changes.get(0).id());
    assertThat(store.riskChanges(0, true, 100)).hasSize(3);
    assertThat(store.riskChanges(0, false, 100)).hasSize(4);

    assertThrows(
        AbstractPlatformResourceNotFoundException.class,
        () -> risks.activeEntryId(Family.INDUSTRY, "999999"));
    assertThrows(
        AbstractPlatformResourceNotFoundException.class,
        () -> risks.updateRisk(Family.INDUSTRY, nodeId("2111"), "{\"riskLevel\":\"HIGH\"}"));
    assertValidation(() -> risks.activeEntryId(Family.OCCUPATION, "227"), "risk.code.invalid");
  }

  @Test
  void majorGroupRulesReplaceTheGroupsSectorRules() {
    importIndustry("0001", SCIAN, null, null);
    assertThrows(AbstractPlatformResourceNotFoundException.class, () -> risks.rules());
    importOccupations("0001", SINCO, null, null);

    risks.replaceRules(
        ClassificationRiskService.rulesJson(
            "2",
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":false},{\"sectorCode\":\"31-33\",\"allowed\":true}]}"));
    risks.replaceRules(
        ClassificationRiskService.rulesJson(
            "9", "{\"rules\":[{\"sectorCode\":\"48\",\"allowed\":true}]}"));
    var rules = risks.rules();
    assertThat(rules.groups())
        .extracting(ClassificationViews.MajorGroupRules::majorGroup)
        .containsExactly("2", "9");
    assertThat(rules.groups().getFirst().rules())
        .extracting(r -> r.sectorDisplayCode() + ":" + r.allowed())
        .containsExactly("21:false", "31–33:true");

    var replaced =
        risks.replaceRules(
            ClassificationRiskService.rulesJson(
                "2", "{\"rules\":[{\"sectorCode\":\"11\",\"allowed\":true}]}"));
    assertEquals(2, replaced.getChanges().get("removedRules"));
    assertThat(risks.rules().groups().getFirst().rules())
        .extracting(ClassificationViews.SectorRule::sectorCode)
        .containsExactly("11");

    assertValidation(
        () ->
            risks.replaceRules(
                ClassificationRiskService.rulesJson(
                    "2", "{\"rules\":[{\"sectorCode\":\"55\",\"allowed\":true}]}")),
        "occupation.rules.sector.not.found");
    assertValidation(
        () -> risks.replaceRules(ClassificationRiskService.rulesJson("5", "{\"rules\":[]}")),
        "occupation.major.group.not.found");
    assertValidation(
        () -> risks.replaceRules("{\"majorGroup\":\"2\",\"rules\":[1]}"),
        "occupation.rules.invalid");
  }

  // ------------------------------------------------------------------ WEB-1572 adapter

  @Test
  void legalFigureAdapterAcceptsOnlyActiveEntriesOfActiveVersions() {
    assertFalse(adapter.isAvailable());
    importIndustry("0001", SCIAN, null, null);
    assertFalse(adapter.isAvailable());
    importOccupations("0001", SINCO, null, null);
    assertTrue(adapter.isAvailable());

    assertTrue(adapter.isActiveScianClass(nodeId("211112")));
    assertFalse(adapter.isActiveScianClass(nodeId("21111")));
    assertFalse(adapter.isActiveScianClass(nodeId("21")));
    assertFalse(adapter.isActiveScianClass(999_999));
    long engineer =
        jdbc.queryForObject("SELECT id FROM m_occupation WHERE code = '2271'", Long.class);
    assertTrue(adapter.isActiveSincoOccupation(engineer));
    assertFalse(adapter.isActiveSincoOccupation(999_999));

    importOccupations("0001", SINCO.replaceAll("(?m)^2271,.*\\n", ""), null, null);
    assertFalse(adapter.isActiveSincoOccupation(engineer));
    jdbc.update("UPDATE m_industry_catalog SET is_active = false");
    assertFalse(adapter.isActiveScianClass(nodeId("211112")));
    assertFalse(adapter.isAvailable());
  }

  // ------------------------------------------------------------------ helpers

  private ClassificationImportService.Result importIndustry(
      String version, String structure, String risks, Boolean activate) {
    return transaction.execute(
        status ->
            importer.importIndustry(
                new ClassificationImportService.Request(
                    version,
                    structure == null ? null : input(structure),
                    risks == null ? null : input(risks),
                    activate),
                1L));
  }

  private ClassificationImportService.Result importOccupations(
      String version, String structure, String risks, Boolean activate) {
    return transaction.execute(
        status ->
            importer.importOccupation(
                new ClassificationImportService.Request(
                    version,
                    structure == null ? null : input(structure),
                    risks == null ? null : input(risks),
                    activate),
                1L));
  }

  private long nodeId(String code) {
    return jdbc.queryForObject(
        """
        SELECT n.id FROM m_industry_node n JOIN m_industry_catalog c ON c.id = n.catalog_id
        WHERE n.code = ? ORDER BY c.is_active DESC, c.version LIMIT 1
        """,
        Long.class,
        code);
  }

  private static void assertValidation(Runnable call, String reason) {
    var error = assertThrows(PlatformApiDataValidationException.class, call::run);
    assertEquals("error.msg.classification." + reason, error.getGlobalisationMessageCode());
  }

  private static DataSource dataSource(String database) {
    return new DriverManagerDataSource(
        POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName() + "?", "/" + database + "?"),
        POSTGRES.getUsername(),
        POSTGRES.getPassword());
  }

  /** The Fineract tables migration 118 references, reduced to the referenced columns. */
  private static void stubFineractTables(JdbcTemplate jdbc) {
    jdbc.execute("CREATE TABLE m_appuser (id BIGINT PRIMARY KEY)");
    jdbc.execute("INSERT INTO m_appuser VALUES (1)");
    jdbc.execute(
        "CREATE TABLE m_permission (grouping VARCHAR(45), code VARCHAR(100), entity_name VARCHAR(100), action_name VARCHAR(100), can_maker_checker BOOLEAN)");
    jdbc.execute(
        "CREATE TABLE m_legal_figure_shareholding (figure_id BIGINT PRIMARY KEY, shares BIGINT NOT NULL, industry_class_id BIGINT NOT NULL, occupation_id BIGINT)");
  }

  private static void update(DataSource dataSource) throws Exception {
    try (Connection connection = dataSource.getConnection()) {
      var database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      new Liquibase(MIGRATION, new ClassLoaderResourceAccessor(), database)
          .update(new Contexts(), new LabelExpression());
    }
  }
}
