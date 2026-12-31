/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelTestSupport;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.DecisionType;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.financialpanel.data.FinancialPanelHistoryData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.SectionSummary;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelTransitionData;
import org.apache.fineract.financialpanel.exception.FinancialPanelTaskNotFoundException;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class FinancialPanelIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final Instant NOW = CreditOriginationPanelTestSupport.NOW;
  private static final Set<String> ALL =
      Set.of("FINANCIAL_PANEL", "PROSPECT", "LOAN", "AUDIT", "CLIENT");

  private static JdbcTemplate jdbc;
  private NamedParameterJdbcTemplate named;
  private CreditOriginationProjectionReader reader;
  private FineractPlatformTenant previousTenant;

  @BeforeAll
  static void createSchema() {
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    CreditOriginationPanelTestSupport.createOriginationSchema(jdbc);
    jdbc.execute("ALTER TABLE m_appuser ADD COLUMN staff_id BIGINT");
    jdbc.execute(
        "ALTER TABLE m_loan ADD COLUMN created_on_utc TIMESTAMP WITH TIME ZONE,"
            + " ADD COLUMN created_by BIGINT, ADD COLUMN rejectedon_date DATE,"
            + " ADD COLUMN rejectedon_userid BIGINT, ADD COLUMN withdrawnon_date DATE,"
            + " ADD COLUMN withdrawnon_userid BIGINT, ADD COLUMN closedon_userid BIGINT");
    jdbc.execute(
        "ALTER TABLE m_prospect_registration ADD COLUMN external_ref VARCHAR(100),"
            + " ADD COLUMN display_name VARCHAR(255), ADD COLUMN office_id BIGINT,"
            + " ADD COLUMN assigned_user_id BIGINT");
    jdbc.execute(
        "CREATE TABLE m_prospect_stage_event (id BIGINT PRIMARY KEY, case_id BIGINT,"
            + " sequence_no BIGINT, stage_code VARCHAR(100), previous_status VARCHAR(50),"
            + " new_status VARCHAR(50), occurred_on_utc TIMESTAMP, recorded_on_utc TIMESTAMP,"
            + " actor_id BIGINT, source VARCHAR(100), source_reference VARCHAR(255),"
            + " reason VARCHAR(500))");
    jdbc.execute("CREATE TABLE m_savings_product (id BIGINT PRIMARY KEY, name VARCHAR(100))");
    jdbc.execute(
        "CREATE TABLE m_portfolio_command_source (id BIGSERIAL PRIMARY KEY, loan_id BIGINT,"
            + " entity_name VARCHAR(100), action_name VARCHAR(100),"
            + " made_on_date_utc TIMESTAMP WITH TIME ZONE, maker_id BIGINT, status INT,"
            + " command_as_json VARCHAR(1000))");
    jdbc.execute(
        "CREATE TABLE m_loan_arrears_aging (loan_id BIGINT PRIMARY KEY,"
            + " total_overdue_derived DECIMAL(19,6), overdue_since_date_derived DATE)");
    jdbc.execute(
        "CREATE TABLE m_delinquency_range (id BIGINT PRIMARY KEY, classification VARCHAR(100))");
    jdbc.execute(
        "CREATE TABLE m_loan_delinquency_tag_history (id BIGINT PRIMARY KEY,"
            + " delinquency_range_id BIGINT, loan_id BIGINT, addedon_date DATE,"
            + " liftedon_date DATE, created_by BIGINT, last_modified_by BIGINT)");
    jdbc.execute(
        "CREATE TABLE m_loan_delinquency_action (id BIGINT PRIMARY KEY, loan_id BIGINT,"
            + " action VARCHAR(128), start_date DATE, end_date DATE)");
  }

  /**
   * Business date 2026-01-20; the user sees offices 1 and 3 ('.1.'), never office 2.
   *
   * <ul>
   *   <li>Prospects: registration 40 (documents in two parts, last 01-18, 2 days), registration 41
   *       (KYC, last 01-09, 11 days, red), registration 45 (no event, unknown), loan 100 at
   *       onboarding (registration 43 is its evidence and is folded), deposit DEP-1 (12 days).
   *   <li>Credits: loan 110 at the parametric score (last event 01-14, 6 days) enriched by CRM
   *       SOL-W, and CRM application SOL-C without a loan (last action 01-19, 1 day).
   *   <li>Collections: loan 300 in arrears (last repayment 01-12, 8 days), loan 310 current, loan
   *       320 in arrears without any collection action (unknown, never aged from disbursement).
   * </ul>
   */
  @BeforeEach
  void seed() {
    jdbc.execute(
        "TRUNCATE m_credit_origination_stage_event, m_loan_transaction, m_client_kyc_decision,"
            + " m_client_kyc_verification, m_prospect_registration, m_prospect_stage_event,"
            + " m_loan, m_client, m_product_loan, m_savings_product, m_staff, m_appuser,"
            + " m_office, m_portfolio_command_source, m_loan_arrears_aging, m_delinquency_range,"
            + " m_loan_delinquency_tag_history, m_loan_delinquency_action RESTART IDENTITY");
    CreditOriginationPanelTestSupport.businessDate(LocalDate.of(2026, 1, 20));
    named = new NamedParameterJdbcTemplate(jdbc);
    previousTenant = CreditOriginationPanelTestSupport.bindTenant();
    reader = mock(CreditOriginationProjectionReader.class);
    jdbc.update(
        "INSERT INTO m_office (id, hierarchy, name) VALUES (1, '.1.', 'Head Office'),"
            + " (2, '.2.', 'Other Office'), (3, '.1.3.', 'North Branch')");
    jdbc.update(
        "INSERT INTO m_staff (id, display_name, office_id) VALUES (7, 'Ana Officer', 1),"
            + " (8, 'Beto Staff', 3), (9, 'Foreign Staff', 2)");
    jdbc.update(
        "INSERT INTO m_appuser (id, username, staff_id) VALUES (5, 'maria', 7),"
            + " (6, 'collector', NULL)");
    jdbc.update("INSERT INTO m_product_loan (id, name) VALUES (1, 'Simple credit')");
    jdbc.update("INSERT INTO m_savings_product (id, name) VALUES (70, 'Term deposit')");

    client(10, 1, 100, "Onboarding Credit", null);
    client(11, 3, 300, "Scored Credit", 8L);
    client(30, 1, 300, "Arrears Customer", null);
    client(31, 1, 300, "Current Customer", null);
    client(32, 1, 300, "Silent Arrears", null);
    client(33, 2, 300, "Foreign Arrears", null);
    client(34, 1, 300, "Closed Loan", null);
    loan(100, 10, 100, "2026-01-04", null, null, 7L);
    loan(110, 11, 100, "2026-01-08", null, null, null);
    jdbc.update(
        "UPDATE m_loan SET created_on_utc = TIMESTAMP WITH TIME ZONE '2026-01-08 14:30:00+00',"
            + " created_by = 5 WHERE id = 110");
    loan(300, 30, 300, "2025-12-20", "2025-12-28", "2026-01-05", 7L);
    loan(310, 31, 300, "2025-12-20", "2025-12-28", "2026-01-06", null);
    loan(320, 32, 300, "2025-12-20", "2025-12-28", "2026-01-02", null);
    loan(330, 33, 300, "2025-12-20", "2025-12-28", "2026-01-03", null);
    loan(340, 34, 600, "2025-11-20", "2025-11-28", "2025-12-01", null);
    jdbc.update(
        "INSERT INTO m_client_kyc_verification (id, client_id, kyc_status, kyc_timestamp,"
            + " created_on_utc, last_modified_on_utc) VALUES (1, 11, 'APPROVED', ?,"
            + " TIMESTAMP '2026-01-10 09:00:00', TIMESTAMP '2026-01-10 09:00:00')",
        millis("2026-01-10T09:00:00Z"));
    originationEvent(1, 110, 11, "PARAMETRIC_SCORE", "IN_PROGRESS", "2026-01-12 09:00:00");
    originationEvent(2, 110, 11, "PARAMETRIC_SCORE", "PAUSED", "2026-01-14 09:00:00");

    registration(40, 1, null, "PENDING", "Laura Docs", 5L, "2026-01-10 08:00:00");
    registration(41, 3, null, "PENDING", "Eleven Days", null, "2026-01-08 08:00:00");
    registration(42, 2, null, "PENDING", "Foreign Prospect", null, "2026-01-08 08:00:00");
    registration(43, 1, 10L, "PENDING", "Onboarding Credit", null, "2026-01-03 08:00:00");
    registration(44, 1, null, "COMPLETED", "Done Prospect", null, "2026-01-03 08:00:00");
    registration(45, 1, null, "SUBMITTED", "Silent Prospect", null, "2026-01-19 08:00:00");
    jdbc.update(
        "UPDATE m_prospect_registration SET last_modified_on_utc = '2026-01-17 10:00:00'"
            + " WHERE id = 43");
    prospectEvent(
        1,
        40,
        1,
        "COMMERCIAL_REGISTRATION",
        null,
        "IN_PROGRESS",
        "2026-01-11 09:00:00",
        5L,
        "Uploaded identification (part 1 of 2)");
    prospectEvent(
        2,
        40,
        2,
        "COMMERCIAL_REGISTRATION",
        "IN_PROGRESS",
        "IN_PROGRESS",
        "2026-01-18 10:00:00",
        5L,
        "Uploaded proof of address (part 2 of 2)");
    prospectEvent(3, 41, 1, "KYC_LEVEL_1", null, "IN_PROGRESS", "2026-01-09 08:00:00", null, null);
    prospectEvent(4, 42, 1, "KYC_LEVEL_1", null, "IN_PROGRESS", "2026-01-15 08:00:00", null, null);

    jdbc.update(
        "INSERT INTO m_loan_arrears_aging VALUES (300, 150, '2026-01-15'),"
            + " (320, 80, '2026-01-10'), (330, 40, '2026-01-10')");
    jdbc.update("INSERT INTO m_delinquency_range VALUES (1, 'RANGE_1')");
    jdbc.update(
        "INSERT INTO m_loan_delinquency_tag_history VALUES (1, 1, 300, '2026-01-16', NULL, 5,"
            + " NULL)");
    command(300, "LOAN", "DISBURSE", "2026-01-05 09:00:00+00", 5, 1);
    command(300, "LOAN", "REPAYMENT", "2026-01-12 10:00:00+00", 6, 1);
    command(300, "LOAN", "REPAYMENT", "2026-01-18 10:00:00+00", 6, 2);
    command(300, "LOAN", "REPAYMENT", "2026-01-19 10:00:00+00", 6, 3);
    command(310, "LOAN", "REPAYMENT", "2026-01-19 10:00:00+00", 6, 1);
    command(320, "LOAN", "DISBURSE", "2026-01-02 09:00:00+00", 5, 1);
    command(330, "LOAN", "REPAYMENT", "2026-01-19 10:00:00+00", 6, 1);
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void summaryCountsTheCompleteAuthorizedPopulationOnce() {
    stubCrm();
    final FinancialPanelSummaryData summary = service(user(".1.", ALL)).summary(null);

    final SectionSummary prospects = section(summary, "PROSPECTS");
    assertEquals(5, prospects.population());
    assertEquals(5, prospects.pending());
    assertEquals(2, prospects.aging().yellow());
    assertEquals(2, prospects.aging().red());
    assertEquals(1, prospects.aging().unknown());
    assertEquals(2, prospects.overThreshold());

    final SectionSummary credits = section(summary, "CREDITS");
    assertEquals(2, credits.pending());
    assertEquals(1, credits.aging().yellow());
    assertEquals(1, credits.aging().orange());

    final SectionSummary collections = section(summary, "COLLECTIONS");
    assertEquals(3, collections.population());
    assertEquals(2, collections.pending());
    assertEquals(1, collections.aging().orange());
    assertEquals(1, collections.aging().unknown());

    assertEquals(9, summary.totals().pending());
    assertEquals(4, summary.totals().unknown() + summary.totals().red());
    assertEquals(2, summary.prospectTenDayTarget().actual());
    assertEquals(0, summary.prospectTenDayTarget().target());
    assertFalse(summary.prospectTenDayTarget().met());
    // Registration 43 is loan 100's onboarding evidence: counted once, as the application.
    assertEquals(1, summary.deduplication().registrationsFoldedIntoApplications());
    assertEquals(1, source(summary.sources(), "DEPOSIT_INVESTMENT_PROSPECTS").staleCount());
  }

  /** Acceptance 1: documents uploaded in parts age from the most recent upload. */
  @Test
  void partialDocumentUploadsResetAgingFromTheLatestUpload() {
    CreditOriginationPanelTestSupport.businessDate(LocalDate.of(2026, 12, 10));
    registration(50, 1, null, "IN_PROGRESS", "Partial Uploads", 5L, "2026-11-30 08:00:00");
    prospectEvent(
        10,
        50,
        1,
        "COMMERCIAL_REGISTRATION",
        null,
        "IN_PROGRESS",
        "2026-12-01 09:00:00",
        5L,
        "First document uploaded");
    prospectEvent(
        11,
        50,
        2,
        "COMMERCIAL_REGISTRATION",
        "IN_PROGRESS",
        "IN_PROGRESS",
        "2026-12-08 16:00:00",
        5L,
        "Latest document uploaded");

    final FinancialPanelTaskData task = task(tasks(request -> {}), "REGISTRATION-50");

    assertEquals(2L, task.aging().daysSinceLastAction());
    assertEquals("YELLOW", task.aging().trafficLight());
    assertEquals("Latest document uploaded", task.lastAction().description());
    assertEquals(OffsetDateTime.parse("2026-12-08T16:00:00Z"), task.lastAction().occurredOn());
    assertEquals("maria", task.lastAction().responsible());
    assertEquals("DOCUMENTATION_IN_PROGRESS", task.stage().code());
  }

  /** Acceptance 2: a disbursed loan appears in Collections from authoritative Fineract data. */
  @Test
  void disbursedLoansAppearInCollectionsAgedFromTheAuditLog() {
    stubCrm();
    final FinancialPanelTasksData page = tasks(request -> request.setSection("COLLECTIONS"));

    assertEquals(List.of("LOAN-300", "LOAN-320", "LOAN-310"), keys(page));
    final FinancialPanelTaskData arrears = task(page, "LOAN-300");
    assertEquals("COLLECTIONS", arrears.section());
    assertEquals("IN_ARREARS", arrears.collection().status());
    assertEquals("RANGE_1", arrears.collection().delinquencyClassification());
    assertEquals(new BigDecimal("150.000000"), arrears.collection().overdueAmount());
    assertEquals(LocalDate.of(2026, 1, 15), arrears.collection().overdueSince());
    assertEquals("OVERDUE_REPAYMENT", arrears.pendingTask().code());
    // Only the processed repayment counts; the disbursement, pending and rejected commands do not.
    assertEquals("Repayment recorded", arrears.lastAction().description());
    assertEquals("collector", arrears.lastAction().responsible());
    assertEquals("m_portfolio_command_source", arrears.lastAction().source());
    assertEquals(8L, arrears.aging().daysSinceLastAction());
    assertEquals("ORANGE", arrears.aging().trafficLight());
    assertEquals("Ana Officer", arrears.responsible().name());
    assertEquals("/v1/loans/300", arrears.record().path());
    assertNull(arrears.score());

    final FinancialPanelTaskData silent = task(page, "LOAN-320");
    assertEquals("UNKNOWN", silent.aging().trafficLight());
    assertEquals("NO_COLLECTION_ACTION_RECORDED", silent.aging().unknownReason());
    assertNull(silent.lastAction());

    final FinancialPanelTaskData current = task(page, "LOAN-310");
    assertEquals("CURRENT", current.collection().status());
    assertNull(current.pendingTask());
    assertEquals("NOT_APPLICABLE", current.aging().trafficLight());
    assertEquals(1L, current.aging().daysSinceLastAction());

    // The disbursed loans are never credits as well.
    assertTrue(
        keys(tasks(request -> request.setSection("CREDITS"))).stream()
            .noneMatch(key -> key.startsWith("LOAN-3")));
  }

  /** Acceptance 3: eleven days without action is red under Prospects. */
  @Test
  void elevenDaysOfInactivityIsRedUnderProspects() {
    stubCrm();
    final FinancialPanelTasksData page =
        tasks(
            request -> {
              request.setSection("PROSPECTS");
              request.setAging("RED");
            });

    assertEquals(List.of("CRM-DEP-1", "REGISTRATION-41"), keys(page));
    final FinancialPanelTaskData eleven = task(page, "REGISTRATION-41");
    assertEquals(11L, eleven.aging().daysSinceLastAction());
    assertEquals("KYC_VERIFICATION", eleven.stage().code());
    assertEquals("SYSTEM", eleven.lastAction().responsibleType());
    assertEquals("North Branch", eleven.officeName());

    final FinancialPanelTaskData deposit = task(page, "CRM-DEP-1");
    assertEquals("DEPOSIT", deposit.product().productType());
    assertEquals("Term deposit", deposit.product().productName());
    assertEquals("KYC_VERIFICATION", deposit.stage().code());
    assertEquals("Biometric check requested", deposit.lastAction().description());
    assertEquals("Sofia KYC", deposit.lastAction().responsible());
    assertNull(deposit.score());
  }

  @Test
  void creditApplicationsReuseTheOriginationBoardWithoutDuplicates() {
    stubCrm();
    final FinancialPanelTasksData all = tasks(request -> request.setLimit(200));

    // One task per verified identity: SOL-W is loan 110, registration 43 is loan 100.
    assertEquals(
        List.of(
            "CRM-DEP-1",
            "REGISTRATION-41",
            "LOAN-300",
            "LOAN-110",
            "LOAN-100",
            "REGISTRATION-40",
            "CRM-SOL-C",
            "REGISTRATION-45",
            "LOAN-320",
            "LOAN-310"),
        keys(all));
    final FinancialPanelTaskData scored = task(all, "LOAN-110");
    assertEquals("CREDITS", scored.section());
    assertEquals("PARAMETRIC_SCORE", scored.stage().code());
    assertEquals("SCORE_EVALUATION", scored.stage().crmStatus());
    assertEquals("SOL-W", scored.applicationId());
    assertEquals(6L, scored.aging().daysSinceLastAction());
    assertNotNull(scored.score());
    assertEquals("Beto Staff", scored.responsible().name());
    assertEquals("CREDIT_APPLICATION", scored.record().type());

    final FinancialPanelTaskData onboarding = task(all, "LOAN-100");
    assertEquals("PROSPECTS", onboarding.section());
    assertEquals("CREDIT", onboarding.product().productType());
    assertEquals(43L, onboarding.references().prospectId());

    final FinancialPanelTaskData crmOnly = task(all, "CRM-SOL-C");
    assertEquals("CREDITS", crmOnly.section());
    assertNull(crmOnly.references().loanId());
    assertEquals("CRM_PROSPECT", crmOnly.record().type());
  }

  @Test
  void filtersPaginationAndFacetsAreServerSide() {
    stubCrm();
    final List<String> pages = new ArrayList<>();
    for (int offset = 0; offset < 10; offset += 3) {
      final int start = offset;
      final FinancialPanelTasksData page =
          tasks(
              request -> {
                request.setOffset(start);
                request.setLimit(3);
              });
      assertEquals(10, page.totalFilteredRecords());
      pages.addAll(keys(page));
    }
    assertEquals(keys(tasks(request -> request.setLimit(200))), pages);

    final FinancialPanelTasksData search = tasks(request -> request.setQ("sol-c"));
    assertEquals(List.of("CRM-SOL-C"), keys(search));
    assertEquals(List.of("REGISTRATION-40"), keys(tasks(request -> request.setQ("laura docs"))));
    assertEquals(List.of("LOAN-300"), keys(tasks(request -> request.setQ("000000300"))));
    // Loan officer of 300 and 100, and staff of registration 40's assigned user.
    assertEquals(
        List.of("LOAN-300", "LOAN-100", "REGISTRATION-40"),
        keys(tasks(request -> request.setResponsible("ana officer"))));
    assertEquals(List.of("LOAN-110"), keys(tasks(request -> request.setResponsibleStaffId(8L))));
    assertEquals(
        List.of("REGISTRATION-41", "LOAN-110"), keys(tasks(request -> request.setOfficeId(3L))));
    assertEquals(
        List.of("CRM-SOL-C"),
        keys(
            tasks(
                request -> {
                  request.setStage("PARAMETRIC_SCORE");
                  request.setAging("YELLOW");
                })));
    final FinancialPanelTasksData ascending = tasks(request -> request.setSortOrder("ASC"));
    assertEquals("CRM-SOL-C", ascending.pageItems().getFirst().taskKey());

    final FinancialPanelTasksData filtered = tasks(request -> request.setSection("CREDITS"));
    assertEquals(2, filtered.totalFilteredRecords());
    assertEquals(5, count(filtered.facets().sections(), "PROSPECTS"));
    assertEquals(3, count(filtered.facets().sections(), "COLLECTIONS"));
    assertEquals(
        2,
        filtered.facets().stages().stream()
            .filter(stage -> "PARAMETRIC_SCORE".equals(stage.code()))
            .findFirst()
            .orElseThrow()
            .count());
  }

  @Test
  void sectionsBranchesAndStaffAreAuthorized() {
    stubCrm();
    final FinancialPanelReadPlatformServiceImpl withoutAudit =
        service(user(".1.", Set.of("FINANCIAL_PANEL", "PROSPECT", "LOAN")));
    final FinancialPanelSummaryData summary = withoutAudit.summary(null);
    final SectionSummary collections = section(summary, "COLLECTIONS");
    assertFalse(collections.authorized());
    assertNull(collections.population());
    assertEquals(List.of("COLLECTIONS_REQUIRE_READ_AUDIT"), collections.coverage());
    assertThrows(
        NoAuthorizationException.class,
        () -> withoutAudit.tasks(request(request -> request.setSection("COLLECTIONS"))));
    assertTrue(
        keys(withoutAudit.tasks(request(request -> request.setLimit(200)))).stream()
            .noneMatch(key -> key.startsWith("LOAN-3")));

    final FinancialPanelReadPlatformServiceImpl prospectsOnly =
        service(user(".1.", Set.of("FINANCIAL_PANEL", "PROSPECT")));
    final FinancialPanelTasksData prospects =
        prospectsOnly.tasks(request(request -> request.setLimit(200)));
    // Without READ_LOAN the credit prospect is hidden and its registration is shown instead;
    // without a recorded stage event its aging is unknown, never dated from its last edit.
    assertEquals(
        List.of(
            "CRM-DEP-1",
            "REGISTRATION-41",
            "REGISTRATION-40",
            "REGISTRATION-43",
            "REGISTRATION-45"),
        keys(prospects));
    assertEquals("NO_RECORDED_ACTION", task(prospects, "REGISTRATION-43").aging().unknownReason());
    assertEquals(
        List.of("CREDIT_PROSPECTS_REQUIRE_READ_LOAN"),
        section(prospectsOnly.summary(null), "PROSPECTS").coverage());

    assertThrows(
        NoAuthorizationException.class,
        () -> service(user(".1.", Set.of("FINANCIAL_PANEL"))).summary(null));
    final AppUser denied = mock(AppUser.class);
    final PlatformSecurityContext deniedContext = context(denied, ".1.", ALL);
    org.mockito.Mockito.doThrow(new NoAuthorizationException("no panel"))
        .when(denied)
        .validateHasReadPermission("FINANCIAL_PANEL");
    assertThrows(NoAuthorizationException.class, () -> service(deniedContext).summary(null));

    final FinancialPanelReadPlatformServiceImpl full = service(user(".1.", ALL));
    assertThrows(NoAuthorizationException.class, () -> full.summary(2L));
    assertThrows(
        NoAuthorizationException.class,
        () -> full.tasks(request(request -> request.setResponsibleStaffId(9L))));

    final FinancialPanelTasksData branch = service(user(".1.3.", ALL)).tasks(request(r -> {}));
    assertEquals(List.of("REGISTRATION-41", "LOAN-110"), keys(branch));
  }

  @Test
  void unavailableCrmKeepsMifosEvidenceAndReportsTheSource() {
    final FinancialPanelReadPlatformServiceImpl service =
        new FinancialPanelReadPlatformServiceImpl(
            named,
            user(".1.", ALL),
            new FinancialPanelPopulationReader(
                named, CreditOriginationPanelTestSupport.panelReader(named, null)),
            new FinancialPanelTransitionReader(named),
            CreditOriginationPanelTestSupport.panelReader(named, null));

    final FinancialPanelSummaryData summary = service.summary(null);
    assertEquals("UNAVAILABLE", source(summary.sources(), "CREDIT_PIPELINE").status());
    assertEquals(
        List.of("DEPOSIT_INVESTMENT_PROSPECTS_UNAVAILABLE"),
        section(summary, "PROSPECTS").coverage());
    assertEquals(3, section(summary, "COLLECTIONS").population());
    final FinancialPanelTaskData scored =
        task(service.tasks(request(request -> request.setLimit(200))), "LOAN-110");
    assertEquals("UNAVAILABLE", scored.sync().status());
    assertNull(scored.applicationId());
    assertThrows(PlatformServiceUnavailableException.class, () -> service.history("CRM-DEP-1"));
  }

  /** Acceptance 4: the report holds every recorded transition with user, date and time. */
  @Test
  void timeAndMotionReportIncludesEveryRecordedTransition() {
    stubCrm();
    final FinancialPanelReportRequest request = new FinancialPanelReportRequest();
    request.setFromDate("2026-01-01");
    request.setToDate("2026-01-20");
    final FinancialPanelReportData report = service(user(".1.", ALL)).timeAndMotionReport(request);

    final Map<String, Long> bySource =
        report.transitions().stream()
            .collect(
                Collectors.groupingBy(
                    transition -> transition.source().split(":")[0], Collectors.counting()));
    assertEquals(3L, bySource.get("m_prospect_stage_event"));
    assertEquals(2L, bySource.get("m_credit_origination_stage_event"));
    assertEquals(
        5L,
        report.transitions().stream()
            .filter(transition -> transition.source().startsWith("m_loan."))
            .count());
    assertEquals(2L, bySource.get("m_portfolio_command_source"));
    assertEquals(1L, bySource.get("m_loan_delinquency_tag_history"));
    assertEquals(9L, bySource.get("TWENTY_CRM_TIMELINE") + bySource.get("TWENTY_CRM"));
    assertEquals(22, report.totalTransitions());
    assertEquals(22, report.transitions().size());
    for (FinancialPanelTransitionData transition : report.transitions()) {
      assertNotNull(transition.responsible(), transition.toString());
      assertNotNull(transition.occurredOn(), transition.toString());
      assertNotNull(transition.section(), transition.toString());
    }
    for (int i = 1; i < report.transitions().size(); i++) {
      assertFalse(
          report
              .transitions()
              .get(i)
              .occurredOn()
              .isBefore(report.transitions().get(i - 1).occurredOn()));
    }

    final FinancialPanelTransitionData paused =
        transition(report, "LOAN-110", "STAGE_EVENT", "PAUSED");
    assertEquals("IN_PROGRESS", paused.previousStatus());
    assertEquals("PRIOR_RECORDED_EVENT", paused.previousStatusEvidence());
    assertEquals("maria", paused.responsible());

    final FinancialPanelTransitionData upload =
        transition(report, "REGISTRATION-40", "PROSPECT_STAGE_EVENT", "IN_PROGRESS");
    assertEquals("Uploaded identification (part 1 of 2)", upload.actionDescription());
    assertEquals("NOT_RECORDED", upload.previousStatusEvidence());

    final FinancialPanelTransitionData submitted =
        transition(report, "LOAN-110", "LOAN_SUBMITTED", "SUBMITTED_AND_PENDING_APPROVAL");
    assertEquals(OffsetDateTime.parse("2026-01-08T14:30:00Z"), submitted.occurredOn());
    assertEquals("INSTANT", submitted.timestampPrecision());
    assertEquals(
        "DATE", transition(report, "LOAN-300", "LOAN_DISBURSED", "ACTIVE").timestampPrecision());

    final List<FinancialPanelTransitionData> decisions =
        report.transitions().stream()
            .filter(transition -> "CRM_HUMAN_DECISION".equals(transition.type()))
            .toList();
    assertEquals(
        List.of(
            "Customer creation approval: APPROVED",
            "AML opinion: NO_MATCH",
            "Credit Bureau authorization: AUTHORIZED"),
        decisions.stream()
            .map(FinancialPanelTransitionData::actionDescription)
            .sorted((a, b) -> 0)
            .toList()
            .stream()
            .sorted(
                java.util.Comparator.comparing(
                    description ->
                        decisions.stream()
                            .filter(d -> d.actionDescription().equals(description))
                            .findFirst()
                            .orElseThrow()
                            .occurredOn()))
            .toList());
    assertEquals("LOAN-110", decisions.getLast().taskKey());
    assertEquals("Laura Buro", decisions.getLast().responsible());
    assertEquals("CRM_USER", decisions.getLast().responsibleType());

    assertFalse(report.complete());
    assertTrue(
        report.completeness().stream()
            .anyMatch(item -> "m_loan".equals(item.source()) && "PARTIAL".equals(item.status())));

    final FinancialPanelReportRequest collectionsOnly = new FinancialPanelReportRequest();
    collectionsOnly.setFromDate("2026-01-01");
    collectionsOnly.setToDate("2026-01-20");
    collectionsOnly.setSection("COLLECTIONS");
    assertEquals(
        3, service(user(".1.", ALL)).timeAndMotionReport(collectionsOnly).totalTransitions());
  }

  @Test
  void reportRefusesAScopeLargerThanItsBoundInsteadOfTruncating() {
    jdbc.update(
        "INSERT INTO m_portfolio_command_source (loan_id, entity_name, action_name,"
            + " made_on_date_utc, maker_id, status)"
            + " SELECT 300, 'LOAN', 'REPAYMENT', TIMESTAMP WITH TIME ZONE '2026-01-13 00:00:00+00'"
            + " + (g * INTERVAL '1 second'), 6, 1 FROM generate_series(1, ?) g",
        FinancialPanelReadPlatformServiceImpl.MAX_REPORT_TRANSITIONS + 1);
    final FinancialPanelReportRequest request = new FinancialPanelReportRequest();
    request.setSection("COLLECTIONS");
    request.setFromDate("2026-01-01");
    request.setToDate("2026-01-20");

    assertThrows(
        PlatformApiDataValidationException.class,
        () -> service(user(".1.", ALL)).timeAndMotionReport(request));
  }

  @Test
  void historyListsTheWholeLifecycleOfOneTask() {
    stubCrm();
    final FinancialPanelReadPlatformServiceImpl service = service(user(".1.", ALL));

    final FinancialPanelHistoryData loan = service.history("LOAN-300");
    assertEquals(
        List.of(
            "LOAN_SUBMITTED",
            "LOAN_APPROVED",
            "LOAN_DISBURSED",
            "COLLECTION_ACTION",
            "DELINQUENCY_CLASSIFICATION"),
        loan.transitions().stream().map(FinancialPanelTransitionData::type).toList());
    assertEquals("Arrears Customer", loan.customerName());
    assertFalse(loan.complete());

    final FinancialPanelHistoryData scored = service.history("CRM-SOL-W");
    assertEquals("LOAN-110", scored.taskKey());
    assertEquals("SOL-W", scored.applicationId());

    final FinancialPanelHistoryData registration = service.history("REGISTRATION-40");
    assertEquals(2, registration.transitions().size());
    assertTrue(registration.complete());

    final FinancialPanelHistoryData deposit = service.history("CRM-DEP-1");
    assertEquals(6, deposit.transitions().size());
    assertEquals("DEP-1", deposit.applicationId());

    final FinancialPanelHistoryData onboarding = service.history("LOAN-100");
    assertEquals(
        List.of("LOAN_SUBMITTED"),
        onboarding.transitions().stream().map(FinancialPanelTransitionData::type).toList());

    assertThrows(FinancialPanelTaskNotFoundException.class, () -> service.history("LOAN-330"));
    assertThrows(
        FinancialPanelTaskNotFoundException.class, () -> service.history("REGISTRATION-42"));
    assertThrows(FinancialPanelTaskNotFoundException.class, () -> service.history("CRM-DEP-OTHER"));
    assertThrows(PlatformApiDataValidationException.class, () -> service.history("LOAN-x"));
  }

  /** WEB-1841: the end of a credit starts its retention, so its timeline shows it. */
  @Test
  void aClosedCreditListsItsRecordedClosureWithoutInventingThePreviousStatus() {
    jdbc.update(
        "UPDATE m_loan SET closedon_date = '2025-12-31', closedon_userid = 5 WHERE id = 340");

    final List<FinancialPanelTransitionData> transitions =
        service(user(".1.", ALL)).history("LOAN-340").transitions();

    assertEquals(
        List.of("LOAN_SUBMITTED", "LOAN_APPROVED", "LOAN_DISBURSED", "LOAN_CLOSED"),
        transitions.stream().map(FinancialPanelTransitionData::type).toList());
    final FinancialPanelTransitionData closed = transitions.getLast();
    assertEquals("maria", closed.responsible());
    assertNull(closed.previousStatus());
    assertEquals("NOT_RECORDED", closed.previousStatusEvidence());
    assertEquals("CLOSED_OBLIGATIONS_MET", closed.newStatus());
  }

  @Test
  void servicesAreReadOnly() {
    stubCrm();
    final String snapshot =
        "SELECT (SELECT COUNT(*) FROM m_prospect_stage_event) || ':'"
            + " || (SELECT COUNT(*) FROM m_portfolio_command_source) || ':'"
            + " || (SELECT COUNT(*) FROM m_credit_origination_stage_event) || ':'"
            + " || (SELECT string_agg(id || '/' || loan_status_id, ',' ORDER BY id) FROM m_loan)";
    final String before = jdbc.queryForObject(snapshot, String.class);
    final FinancialPanelReadPlatformServiceImpl service = service(user(".1.", ALL));
    service.summary(null);
    service.tasks(request(request -> {}));
    service.history("LOAN-300");
    service.timeAndMotionReport(new FinancialPanelReportRequest());
    assertEquals(before, jdbc.queryForObject(snapshot, String.class));
    assertTrue(
        FinancialPanelReadPlatformServiceImpl.class.getAnnotation(Transactional.class).readOnly());
  }

  private void stubCrm() {
    final Instant observed = NOW.minusSeconds(20);
    final Map<CreditOriginationStageCode, StageEvidence> solC =
        new EnumMap<>(CreditOriginationStageCode.class);
    solC.put(
        CreditOriginationStageCode.PARAMETRIC_SCORE,
        new StageEvidence(
            Instant.parse("2026-01-15T09:00:00Z"),
            null,
            Instant.parse("2026-01-19T09:00:00Z"),
            "Bureau report requested",
            "Carlos Ramirez"));
    final Map<CreditOriginationStageCode, StageEvidence> dep =
        new EnumMap<>(CreditOriginationStageCode.class);
    dep.put(
        CreditOriginationStageCode.ONBOARDING,
        new StageEvidence(
            Instant.parse("2026-01-05T09:00:00Z"),
            Instant.parse("2026-01-07T09:00:00Z"),
            null,
            null,
            "Pedro Ops"));
    dep.put(
        CreditOriginationStageCode.COMPLIANCE,
        new StageEvidence(
            Instant.parse("2026-01-07T09:00:00Z"),
            null,
            Instant.parse("2026-01-08T11:00:00Z"),
            "Biometric check requested",
            "Sofia KYC"));
    when(reader.findCreditPipeline(CreditOriginationPanelTestSupport.tenant()))
        .thenReturn(
            List.of(
                CreditOriginationPanelTestSupport.snapshot("SOL-C", PipelineStatus.SCORE_EVALUATION)
                    .observedAt(observed)
                    .stages(solC)
                    .build(),
                CreditOriginationPanelTestSupport.snapshot("SOL-W", PipelineStatus.SCORE_EVALUATION)
                    .linked(11L, 110L)
                    .office(3L)
                    .observedAt(observed)
                    .decisions(
                        List.of(
                            new HumanDecision(
                                DecisionType.CREDIT_BUREAU_AUTHORIZATION,
                                "AUTHORIZED",
                                "Laura Buro",
                                Instant.parse("2026-01-13T10:00:00Z"))))
                    .build()));
    when(reader.findProspectPipeline(CreditOriginationPanelTestSupport.tenant()))
        .thenReturn(
            List.of(
                CreditOriginationPanelTestSupport.snapshot(
                        "DEP-1", PipelineStatus.UNDER_VERIFICATION)
                    .kind(ProductKind.DEPOSIT)
                    .product(70L)
                    .observedAt(observed)
                    .stages(dep)
                    .decisions(
                        List.of(
                            new HumanDecision(
                                DecisionType.ONBOARDING_APPROVAL,
                                "APPROVED",
                                "Pedro Ops",
                                Instant.parse("2026-01-07T15:00:00Z")),
                            new HumanDecision(
                                DecisionType.AML_DECISION,
                                "NO_MATCH",
                                "Ana AML",
                                Instant.parse("2026-01-08T10:00:00Z"))))
                    .build(),
                CreditOriginationPanelTestSupport.snapshot("INV-1", PipelineStatus.WON)
                    .kind(ProductKind.INVESTMENT)
                    .product(70L)
                    .observedAt(observed)
                    .build(),
                CreditOriginationPanelTestSupport.snapshot(
                        "DEP-STALE", PipelineStatus.UNDER_VERIFICATION)
                    .kind(ProductKind.DEPOSIT)
                    .observedAt(NOW.minusSeconds(300))
                    .build(),
                CreditOriginationPanelTestSupport.snapshot(
                        "DEP-OTHER", PipelineStatus.UNDER_VERIFICATION)
                    .kind(ProductKind.DEPOSIT)
                    .office(2L)
                    .observedAt(observed)
                    .build(),
                CreditOriginationPanelTestSupport.snapshot("CRD-IN-PROSPECTS", PipelineStatus.NEW)
                    .observedAt(observed)
                    .build()));
  }

  private FinancialPanelReadPlatformServiceImpl service(final PlatformSecurityContext context) {
    final CreditOriginationPanelReader panelReader =
        CreditOriginationPanelTestSupport.panelReader(named, reader);
    return new FinancialPanelReadPlatformServiceImpl(
        named,
        context,
        new FinancialPanelPopulationReader(named, panelReader),
        new FinancialPanelTransitionReader(named),
        panelReader);
  }

  private FinancialPanelTasksData tasks(final Consumer<FinancialPanelTasksRequest> customizer) {
    return service(user(".1.", ALL)).tasks(request(customizer));
  }

  private static FinancialPanelTasksRequest request(
      final Consumer<FinancialPanelTasksRequest> customizer) {
    final FinancialPanelTasksRequest request = new FinancialPanelTasksRequest();
    customizer.accept(request);
    return request;
  }

  /** A user in the hierarchy holding READ_ permissions for the given resources only. */
  private static PlatformSecurityContext user(final String hierarchy, final Set<String> reads) {
    return context(mock(AppUser.class), hierarchy, reads);
  }

  private static PlatformSecurityContext context(
      final AppUser user, final String hierarchy, final Set<String> reads) {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final Office office = mock(Office.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(hierarchy);
    for (String resource : List.of("FINANCIAL_PANEL", "PROSPECT", "LOAN", "AUDIT", "CLIENT")) {
      when(user.hasNotPermissionForAnyOf(
              eq("ALL_FUNCTIONS"), eq("ALL_FUNCTIONS_READ"), eq("READ_" + resource)))
          .thenReturn(!reads.contains(resource));
    }
    if (!reads.contains("FINANCIAL_PANEL")) {
      org.mockito.Mockito.doThrow(new NoAuthorizationException("no panel"))
          .when(user)
          .validateHasReadPermission("FINANCIAL_PANEL");
    }
    return context;
  }

  private static SectionSummary section(
      final FinancialPanelSummaryData summary, final String section) {
    return summary.sections().stream()
        .filter(item -> section.equals(item.section()))
        .findFirst()
        .orElseThrow();
  }

  private static org.apache.fineract.financialpanel.data.FinancialPanelSourceData source(
      final List<org.apache.fineract.financialpanel.data.FinancialPanelSourceData> sources,
      final String scope) {
    return sources.stream().filter(item -> scope.equals(item.scope())).findFirst().orElseThrow();
  }

  private static List<String> keys(final FinancialPanelTasksData page) {
    return page.pageItems().stream().map(FinancialPanelTaskData::taskKey).toList();
  }

  private static FinancialPanelTaskData task(final FinancialPanelTasksData page, final String key) {
    return page.pageItems().stream()
        .filter(item -> key.equals(item.taskKey()))
        .findFirst()
        .orElseThrow(() -> new AssertionError(key + " not in " + keys(page)));
  }

  private static long count(final List<FinancialPanelTasksData.Count> counts, final String code) {
    return counts.stream()
        .filter(item -> code.equals(item.code()))
        .findFirst()
        .orElseThrow()
        .count();
  }

  private static FinancialPanelTransitionData transition(
      final FinancialPanelReportData report,
      final String taskKey,
      final String type,
      final String newStatus) {
    return report.transitions().stream()
        .filter(
            item ->
                taskKey.equals(item.taskKey())
                    && type.equals(item.type())
                    && newStatus.equals(item.newStatus()))
        .findFirst()
        .orElseThrow(() -> new AssertionError(taskKey + " " + type + " " + newStatus));
  }

  private static long millis(final String instant) {
    return Instant.parse(instant).toEpochMilli();
  }

  private static void client(
      final long id, final long office, final int status, final String name, final Long staff) {
    jdbc.update(
        "INSERT INTO m_client (id, office_id, status_enum, activation_date, display_name,"
            + " legal_form_enum, staff_id) VALUES (?, ?, ?, ?, ?, 1, ?)",
        id,
        office,
        status,
        status == 300 ? java.sql.Date.valueOf("2026-01-02") : null,
        name,
        staff);
  }

  private static void loan(
      final long id,
      final long client,
      final int status,
      final String submitted,
      final String approved,
      final String disbursed,
      final Long officer) {
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code,"
            + " approvedon_date, approvedon_userid, disbursedon_date, disbursedon_userid,"
            + " loan_officer_id, submittedon_date, account_no)"
            + " VALUES (?, ?, 1, ?, 'USD', ?, ?, ?, ?, ?, ?, ?)",
        id,
        client,
        status,
        approved == null ? null : java.sql.Date.valueOf(approved),
        approved == null ? null : 5L,
        disbursed == null ? null : java.sql.Date.valueOf(disbursed),
        disbursed == null ? null : 5L,
        officer,
        java.sql.Date.valueOf(submitted),
        String.format("%09d", id));
  }

  private static void originationEvent(
      final long id,
      final long loan,
      final long client,
      final String stage,
      final String status,
      final String occurred) {
    jdbc.update(
        "INSERT INTO m_credit_origination_stage_event (id, loan_id, client_id, stage_code,"
            + " new_status, occurred_on_utc, recorded_on_utc, actor_id, source, event_key)"
            + " VALUES (?, ?, ?, ?, ?, CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP), 5,"
            + " 'ORCHESTRATOR', ?)",
        id,
        loan,
        client,
        stage,
        status,
        occurred,
        occurred,
        "event-" + id);
  }

  private static void registration(
      final long id,
      final long office,
      final Long client,
      final String status,
      final String name,
      final Long assignee,
      final String created) {
    jdbc.update(
        "INSERT INTO m_prospect_registration (id, client_id, registration_status,"
            + " created_on_utc, last_modified_on_utc, external_ref, display_name, office_id,"
            + " assigned_user_id) VALUES (?, ?, ?, CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP),"
            + " ?, ?, ?, ?)",
        id,
        client,
        status,
        created,
        created,
        "PR-" + id,
        name,
        office,
        assignee);
  }

  private static void prospectEvent(
      final long id,
      final long registration,
      final long sequence,
      final String stage,
      final String previous,
      final String status,
      final String occurred,
      final Long actor,
      final String reason) {
    jdbc.update(
        "INSERT INTO m_prospect_stage_event (id, case_id, sequence_no, stage_code,"
            + " previous_status, new_status, occurred_on_utc, recorded_on_utc, actor_id, source,"
            + " source_reference, reason) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS TIMESTAMP),"
            + " CAST(? AS TIMESTAMP), ?, 'TWENTY_CRM', ?, ?)",
        id,
        registration,
        sequence,
        stage,
        previous,
        status,
        occurred,
        occurred,
        actor,
        "timeline-" + id,
        reason);
  }

  private static void command(
      final long loan,
      final String entity,
      final String action,
      final String madeOn,
      final long maker,
      final int status) {
    jdbc.update(
        "INSERT INTO m_portfolio_command_source (loan_id, entity_name, action_name,"
            + " made_on_date_utc, maker_id, status, command_as_json)"
            + " VALUES (?, ?, ?, CAST(? AS TIMESTAMP WITH TIME ZONE), ?, ?, '{\"note\":\"x\"}')",
        loan,
        entity,
        action,
        madeOn,
        maker,
        status);
  }
}
