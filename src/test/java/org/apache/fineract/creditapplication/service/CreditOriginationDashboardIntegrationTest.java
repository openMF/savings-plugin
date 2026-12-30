/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.StageDistribution;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.StalledApplication;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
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
class CreditOriginationDashboardIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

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
    CreditOriginationTestSchema.create(jdbc);
  }

  /**
   * Business date 2026-01-20. Visible to '.1.': clients 10-14 and 17 (office 3 is a child office).
   * Client 12 has two applications; 150 is rejected, 160 cancelled and 200 sits in office 2. The
   * last recorded actions are: 100 on 01-12 (8 days, orange), 110 on 01-13 (7 days, orange), 120
   * and 121 on 01-01 (19 days, red), 130 none (unknown), 140 on 01-15 (5 days, yellow) and 170 in
   * the future (unknown). No CRM adapter answers unless a test stubs the reader.
   */
  @BeforeEach
  void seed() {
    CreditOriginationTestSchema.truncate(jdbc);
    CreditOriginationTestSchema.businessDate(LocalDate.of(2026, 1, 20));
    named = new NamedParameterJdbcTemplate(jdbc);
    previousTenant = CreditOriginationCrmFixtures.bindTenant();
    reader = mock(CreditOriginationProjectionReader.class);
    jdbc.update("INSERT INTO m_office VALUES (1, '.1.'), (2, '.2.'), (3, '.1.3.')");
    jdbc.update("INSERT INTO m_staff VALUES (7, 'Ana Officer')");
    client(10, 1, "Eight Days");
    client(11, 1, "Seven Days");
    client(12, 3, "Two Applications");
    client(13, 1, "Unknown Entry");
    client(14, 1, "In Scoring");
    client(15, 1, "Rejected");
    client(16, 1, "Cancelled");
    client(17, 1, "Future Entry");
    client(20, 2, "Other Office");
    loan(100, 10, 1, 100);
    loan(110, 11, 1, 100);
    loan(120, 12, 1, 200);
    loan(121, 12, 2, 100);
    loan(130, 13, 1, 100);
    loan(140, 14, 1, 100);
    loan(150, 15, 1, 500);
    loan(160, 16, 1, 100);
    loan(170, 17, 1, 100);
    loan(200, 20, 1, 100);
    prospect(30, 10, "PENDING", "2026-01-12 00:00:00", "2026-01-12 00:00:00");
    prospect(31, 11, "PENDING", "2026-01-13 15:00:00", "2026-01-13 15:00:00");
    // An older registration for the same client must not create a second prospect.
    prospect(29, 11, "PENDING", "2025-12-01 00:00:00", "2025-12-01 00:00:00");
    prospect(33, 13, "COMPLETED", "2026-01-01 00:00:00", null);
    prospect(34, 14, "COMPLETED", "2026-01-05 00:00:00", "2026-01-05 00:00:00");
    prospect(37, 17, "PENDING", "2026-02-01 00:00:00", "2026-02-01 00:00:00");
    prospect(40, 20, "PENDING", "2025-12-01 00:00:00", "2025-12-01 00:00:00");
    jdbc.update(
        "INSERT INTO m_client_kyc_verification VALUES"
            + " (44, 14, 'Approved', 1768471200000, TIMESTAMP '2026-01-15 10:00:00',"
            + " TIMESTAMP '2026-01-15 10:00:00')");
    jdbc.update(
        "INSERT INTO m_credit_origination_stage_event (loan_id, client_id, stage_code,"
            + " new_status, occurred_on_utc, recorded_on_utc, source, event_key)"
            + " VALUES (160, 16, 'ONBOARDING', 'CANCELLED', TIMESTAMP '2026-01-02 00:00:00',"
            + " TIMESTAMP '2026-01-02 00:00:00', 'TEST', 'cancel-160')");
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void summaryAndDistributionCountApplicationsAndDistinctProspects() {
    final CreditOriginationDashboardData dashboard = dashboard(null, null, 0, 50);

    assertEquals(LocalDate.of(2026, 1, 20), dashboard.businessDate());
    assertEquals(5, dashboard.stalledThresholdDays());
    assertEquals(10, dashboard.inactiveThresholdDays());
    assertEquals(7, dashboard.summary().activeApplications());
    assertEquals(6, dashboard.summary().activeProspects());
    assertEquals(4, dashboard.summary().stalledApplications());
    assertEquals(2, dashboard.summary().stalledOrangeApplications());
    assertEquals(2, dashboard.summary().stalledRedApplications());
    assertEquals(3, dashboard.summary().stalledProspects());
    assertEquals(2, dashboard.summary().stalledOrangeProspects());
    assertEquals(1, dashboard.summary().stalledRedProspects());
    assertEquals(2, dashboard.summary().unknownAgingApplications());
    assertEquals(1, dashboard.summary().parametricScoreApplications());
    assertEquals(1, dashboard.summary().parametricScoreProspects());
    assertNull(dashboard.summary().progressRate());
    assertEquals("UNDEFINED", dashboard.summary().progressRateAvailability());
    assertNull(dashboard.summary().slaCompliance());
    assertEquals("UNDEFINED", dashboard.summary().slaComplianceAvailability());
    assertEquals(7, dashboard.summary().scoreDistribution().notFinalized());
    assertEquals(0, dashboard.summary().scoreDistribution().preApproved());
    assertEquals(10, dashboard.summary().inactivityRule().thresholdDays());
    assertEquals(5, dashboard.summary().inactivityRule().measured());
    assertEquals(3, dashboard.summary().inactivityRule().withinThreshold());
    // The stubbed adapter answers with an empty pipeline: available, nothing to add.
    assertEquals("AVAILABLE", dashboard.crmSync().status());
    assertEquals(0, dashboard.crmSync().staleCount());

    assertEquals(
        Arrays.stream(CreditOriginationStageCode.values()).map(Enum::name).toList(),
        dashboard.stages().stream().map(StageDistribution::code).toList());
    final StageDistribution onboarding = dashboard.stages().get(0);
    final StageDistribution compliance = dashboard.stages().get(1);
    assertEquals(List.of(1, 3, 3, 2, 2, 1), counts(onboarding));
    assertEquals(2, onboarding.stalledOrangeApplicationCount());
    assertEquals(0, onboarding.stalledRedApplicationCount());
    assertEquals(List.of(2, 2, 3, 1, 2, 1), counts(compliance));
    assertEquals(2, compliance.stalledRedApplicationCount());
    assertEquals(0, compliance.stalledOrangeApplicationCount());
    assertEquals("EVENTS_ONLY", dashboard.stages().get(2).statusAvailability());
    assertEquals("DERIVED", compliance.statusAvailability());
    assertEquals(
        dashboard.summary().activeApplications(),
        dashboard.stages().stream().mapToLong(StageDistribution::applicationCount).sum());
  }

  @Test
  void inactiveListIsStrictlyOverTenDaysOrderedAndPaginated() {
    final CreditOriginationDashboardData first = dashboard(null, null, 0, 1);
    final CreditOriginationDashboardData second = dashboard(null, null, 1, 1);

    assertEquals(2, first.stalledApplications().getTotalFilteredRecords());
    assertEquals(List.of(120L), ids(first.stalledApplications().getPageItems()));
    assertEquals(List.of(121L), ids(second.stalledApplications().getPageItems()));
    assertEquals(2, second.stalledApplications().getTotalFilteredRecords());
    assertTrue(dashboard(null, null, 50, 2).stalledApplications().getPageItems().isEmpty());

    final StalledApplication worst = first.stalledApplications().getPageItems().getFirst();
    assertEquals(19L, worst.daysSinceLastAction());
    assertEquals("RED", worst.trafficLight());
    assertEquals(19L, worst.daysInStage());
    assertEquals("COMPLIANCE", worst.currentStage());
    assertEquals("CURRENT", worst.currentStageStatus());
    assertEquals(12L, worst.clientId());
    assertNull(worst.prospectId());
    assertNull(worst.applicationId());
    assertEquals("Two Applications", worst.customerName());
    assertEquals(3L, worst.officeId());
    assertEquals(7L, worst.responsibleStaffId());
    assertEquals("Ana Officer", worst.responsibleParty());
  }

  @Test
  void tenDaysWithoutActionIsOrangeAndElevenIsRed() {
    client(18, 1, "Ten Days");
    client(19, 1, "Eleven Days");
    loan(180, 18, 1, 100);
    loan(190, 19, 1, 100);
    prospect(38, 18, "PENDING", "2026-01-10 23:59:59", "2026-01-10 23:59:59");
    prospect(39, 19, "PENDING", "2026-01-09 00:00:00", "2026-01-09 00:00:00");

    final CreditOriginationDashboardData dashboard = dashboard(null, null, 0, 50);

    assertEquals(3, dashboard.summary().stalledOrangeApplications());
    assertEquals(3, dashboard.summary().stalledRedApplications());
    assertEquals(List.of(120L, 121L, 190L), ids(dashboard.stalledApplications().getPageItems()));
    assertEquals(4, dashboard.summary().inactivityRule().withinThreshold());
  }

  @Test
  void dashboardEntriesAgreeWithTheIndividualBoard() {
    final CreditOriginationBoardReadPlatformService board =
        new CreditOriginationBoardReadPlatformServiceImpl(
            named,
            user(".1."),
            CreditOriginationCrmFixtures.service(null),
            new EnrollmentFileAccessLog(jdbc));

    for (StalledApplication stalled :
        dashboard(null, null, 0, 50).stalledApplications().getPageItems()) {
      final var aging = board.retrieve(stalled.creditApplicationId()).currentStageAging();
      assertEquals(stalled.currentStage(), aging.stage());
      assertEquals(stalled.daysSinceLastAction(), aging.daysSinceLastAction());
      assertEquals(stalled.daysInStage(), aging.daysInStage());
      assertEquals("STALLED", aging.status());
      assertEquals("RED", aging.trafficLight());
    }
    final var sevenDays = board.retrieve(110L).currentStageAging();
    assertEquals("STALLED", sevenDays.status());
    assertEquals("ORANGE", sevenDays.trafficLight());
    assertEquals(7L, sevenDays.daysSinceLastAction());
    assertEquals("YELLOW", board.retrieve(140L).currentStageAging().trafficLight());
    assertEquals("UNKNOWN", board.retrieve(170L).currentStageAging().status());
  }

  @Test
  void officeAndProductFiltersApplyToCountsAndListAlike() {
    final CreditOriginationDashboardData office = dashboard(3L, null, 0, 50);
    final CreditOriginationDashboardData product = dashboard(null, 2L, 0, 50);

    assertEquals(2, office.summary().activeApplications());
    assertEquals(1, office.summary().activeProspects());
    assertEquals(2, office.stalledApplications().getTotalFilteredRecords());
    assertEquals(3L, office.officeId());
    assertEquals(1, product.summary().activeApplications());
    assertEquals(List.of(121L), ids(product.stalledApplications().getPageItems()));
    assertEquals(2L, product.productId());
  }

  @Test
  void customerProfileFilterUsesTheResolvedProfile() {
    jdbc.update("UPDATE m_client SET legal_form_enum = 2 WHERE id IN (12, 14)");
    jdbc.update("UPDATE m_client SET legal_form_enum = 1 WHERE id IN (10, 11)");

    final CreditOriginationDashboardData entities =
        dashboard(request(null, null, 0, 50, "LEGAL_ENTITY"));
    final CreditOriginationDashboardData persons =
        dashboard(request(null, null, 0, 50, "NATURAL_PERSON"));

    assertEquals(3, entities.summary().activeApplications());
    assertEquals(2, entities.summary().activeProspects());
    assertEquals("LEGAL_ENTITY", entities.customerProfile());
    assertEquals(List.of(120L, 121L), ids(entities.stalledApplications().getPageItems()));
    // Fineract cannot tell a natural person from a sole proprietorship without CRM evidence.
    assertEquals(0, persons.summary().activeApplications());
  }

  @Test
  void crmPipelineAddsProspectsWithoutLoansAndEnrichesCorrelatedLoans() {
    final Instant at = Instant.parse("2026-01-05T09:00:00Z");
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT))
        .thenReturn(
            List.of(
                CreditOriginationCrmFixtures.prospect("SOL-A", PipelineStatus.BUREAU_CONSULTED)
                    .office(1L)
                    .lastAction(CreditOriginationStageCode.PARAMETRIC_SCORE, at)
                    .components(CreditOriginationCrmFixtures.perfectScore(at))
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-B", PipelineStatus.NEW)
                    .office(2L)
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-C", PipelineStatus.DATA_CAPTURED)
                    .linked(11L, null)
                    .office(99L)
                    .lastAction(
                        CreditOriginationStageCode.ONBOARDING,
                        Instant.parse("2026-01-19T09:00:00Z"))
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-D", PipelineStatus.HUMAN_REVIEW)
                    .linked(14L, 140L)
                    .lastAction(
                        CreditOriginationStageCode.CREDIT_ANALYSIS,
                        Instant.parse("2026-01-19T09:00:00Z"))
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-E", PipelineStatus.NEW)
                    .kind(ProductKind.DEPOSIT)
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-F", PipelineStatus.NEW)
                    .observedAt(CreditOriginationCrmFixtures.NOW.minusSeconds(300))
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-G", PipelineStatus.LOST).build(),
                CreditOriginationCrmFixtures.prospect("SOL-H", PipelineStatus.NEW)
                    .office(null)
                    .build()));

    final CreditOriginationDashboardData dashboard = dashboard(null, null, 0, 50);

    // 7 Fineract applications plus SOL-A and SOL-C; SOL-C belongs to client 11's prospect.
    assertEquals(9, dashboard.summary().activeApplications());
    assertEquals(7, dashboard.summary().activeProspects());
    // SOL-D moved loan 140 to credit analysis; SOL-A is the only application in scoring.
    assertEquals(1, dashboard.summary().parametricScoreApplications());
    assertEquals(1, dashboard.stages().get(4).applicationCount());
    assertEquals(1, dashboard.summary().scoreDistribution().preApproved());
    assertEquals(8, dashboard.summary().scoreDistribution().notFinalized());
    assertEquals(3, dashboard.summary().stalledRedApplications());
    final List<StalledApplication> red = dashboard.stalledApplications().getPageItems();
    assertEquals(List.of(120L, 121L), ids(red.subList(0, 2)));
    final StalledApplication crmOnly = red.get(2);
    assertNull(crmOnly.creditApplicationId());
    assertEquals("SOL-A", crmOnly.applicationId());
    assertEquals(15L, crmOnly.daysSinceLastAction());
    assertEquals("PARAMETRIC_SCORE", crmOnly.currentStage());
    assertEquals("NATURAL_PERSON", crmOnly.customerProfile());
    assertEquals("PRE_APPROVED", crmOnly.scoreOutcome());
    assertEquals("Carlos Ramirez", crmOnly.responsibleParty());
    assertEquals("Customer SOL-A", crmOnly.customerName());
    assertEquals("AVAILABLE", dashboard.crmSync().status());
    assertEquals(1, dashboard.crmSync().staleCount());

    // Filters apply to CRM prospects on the server too.
    assertEquals(1, dashboard(null, 2L, 0, 50).summary().activeApplications());
    assertEquals(
        3, dashboard(request(null, null, 0, 50, "NATURAL_PERSON")).summary().activeApplications());
    // Office 1 itself: Fineract loans 100, 110, 130, 140 and 170, SOL-A and SOL-C.
    assertEquals(7, dashboard(1L, null, 0, 50).summary().activeApplications());

    // One bulk CRM read per dashboard request; never one call per application.
    verify(reader, times(4)).findCreditPipeline(CreditOriginationCrmFixtures.TENANT);
    verify(reader, never()).findByLoan(any(), any(), any());
    verify(reader, never()).findByApplicationId(any(), any());
  }

  @Test
  void correlatedCrmAndFineractApplicationsAreCountedOnce() {
    final CreditOriginationDashboardData before = dashboard(null, null, 0, 50);
    final Instant older = CreditOriginationCrmFixtures.NOW.minusSeconds(50);
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT))
        .thenReturn(
            List.of(
                // The same application, observed twice.
                CreditOriginationCrmFixtures.prospect("SOL-A", PipelineStatus.NEW)
                    .observedAt(older)
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-A", PipelineStatus.DATA_CAPTURED)
                    .build(),
                // An application already written back with loan 140.
                CreditOriginationCrmFixtures.prospect("SOL-D", PipelineStatus.HUMAN_REVIEW)
                    .observedAt(older)
                    .build(),
                CreditOriginationCrmFixtures.prospect("SOL-D", PipelineStatus.HUMAN_REVIEW)
                    .linked(14L, 140L)
                    .build(),
                // A second application of the client of loan 140, known by its idHash.
                CreditOriginationCrmFixtures.prospect("SOL-E", PipelineStatus.NEW)
                    .idHash("hash-SOL-D")
                    .build()));

    final CreditOriginationDashboardData dashboard = dashboard(null, null, 0, 50);

    assertEquals(
        before.summary().activeApplications() + 2, dashboard.summary().activeApplications());
    assertEquals(before.summary().activeProspects() + 1, dashboard.summary().activeProspects());
  }

  @Test
  void unauthorizedOfficesAreExcludedFromAggregatesAndList() {
    final CreditOriginationDashboardData branch =
        new CreditOriginationDashboardReadPlatformServiceImpl(
                named, user(".1.3."), CreditOriginationCrmFixtures.service(reader))
            .retrieve(request(null, null, 0, 50, null));
    final CreditOriginationDashboardData foreignFilter = dashboard(2L, null, 0, 50);

    assertEquals(2, branch.summary().activeApplications());
    assertEquals(List.of(120L, 121L), ids(branch.stalledApplications().getPageItems()));
    assertEquals(0, foreignFilter.summary().activeApplications());
    assertEquals(0, foreignFilter.stalledApplications().getTotalFilteredRecords());
  }

  @Test
  void dashboardReadsNeverWrite() {
    final String snapshot =
        "SELECT (SELECT COUNT(*) FROM m_credit_origination_stage_event) || ':'"
            + " || (SELECT COUNT(*) FROM m_loan) || ':'"
            + " || (SELECT COUNT(*) FROM m_loan WHERE approvedon_date IS NOT NULL) || ':'"
            + " || (SELECT COUNT(*) FROM m_prospect_registration)";
    final String before = jdbc.queryForObject(snapshot, String.class);

    dashboard(null, null, 0, 50);

    assertEquals(before, jdbc.queryForObject(snapshot, String.class));
    assertTrue(
        CreditOriginationDashboardReadPlatformServiceImpl.class
            .getAnnotation(Transactional.class)
            .readOnly());
  }

  @Test
  void invalidPaginationIdentifiersAndProfilesAreRejected() {
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(null, null, 0, 0));
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(null, null, 0, 201));
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(null, null, -1, 10));
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(null, null, 10_001, 10));
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(0L, null, 0, 10));
    assertThrows(PlatformApiDataValidationException.class, () -> dashboard(null, -2L, 0, 10));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> dashboard(request(null, null, 0, 10, "COOPERATIVE")));
  }

  private CreditOriginationDashboardData dashboard(
      final Long officeId, final Long productId, final int offset, final int limit) {
    return dashboard(request(officeId, productId, offset, limit, null));
  }

  private CreditOriginationDashboardData dashboard(
      final CreditOriginationDashboardRequest request) {
    return new CreditOriginationDashboardReadPlatformServiceImpl(
            named, user(".1."), CreditOriginationCrmFixtures.service(reader))
        .retrieve(request);
  }

  private static CreditOriginationDashboardRequest request(
      final Long officeId,
      final Long productId,
      final int offset,
      final int limit,
      final String profile) {
    final CreditOriginationDashboardRequest request = new CreditOriginationDashboardRequest();
    request.setOfficeId(officeId);
    request.setProductId(productId);
    request.setOffset(offset);
    request.setLimit(limit);
    request.setCustomerProfile(profile);
    return request;
  }

  private static PlatformSecurityContext user(final String hierarchy) {
    return CreditOriginationTestSchema.userIn(hierarchy);
  }

  private static List<Integer> counts(final StageDistribution stage) {
    return List.of(
        stage.order(),
        (int) stage.prospectCount(),
        (int) stage.applicationCount(),
        (int) stage.stalledProspectCount(),
        (int) stage.stalledApplicationCount(),
        (int) stage.unknownAgingApplicationCount());
  }

  private static List<Long> ids(final List<StalledApplication> items) {
    return items.stream().map(StalledApplication::creditApplicationId).toList();
  }

  private static void client(final long id, final long officeId, final String name) {
    jdbc.update(
        "INSERT INTO m_client VALUES (?, ?, NULL, 300, DATE '2026-01-01', ?)", id, officeId, name);
  }

  private static void loan(
      final long id, final long clientId, final long productId, final int status) {
    jdbc.update(
        "INSERT INTO m_loan VALUES (?, ?, ?, ?, 'USD', NULL, NULL, NULL, NULL, NULL, 7)",
        id,
        clientId,
        productId,
        status);
  }

  private static void prospect(
      final long id,
      final long clientId,
      final String status,
      final String createdOn,
      final String modifiedOn) {
    jdbc.update(
        "INSERT INTO m_prospect_registration VALUES (?, ?, ?, CAST(? AS TIMESTAMP),"
            + " CAST(? AS TIMESTAMP))",
        id,
        clientId,
        status,
        createdOn,
        modifiedOn);
  }
}
