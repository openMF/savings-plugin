/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.C0441Totals;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.FileIndexTotals;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.UpdatedBureauTotals;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData.Event;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.BureauConsultation;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.C0441Evidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.DecisionType;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.FileIndexEntry;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PreviousLoan;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class CreditCommercialPortfolioIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final Instant NOW = CreditOriginationCrmFixtures.NOW;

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
   * Business date 2026-01-20, reporting period January. Visible to '.1.': offices 1 and 3.
   *
   * <ul>
   *   <li>100: onboarding, last action 01-13 (7 days, orange), loan officer 7.
   *   <li>110: compliance (KYC in review since 01-16), approved 01-18 (2 days, yellow), no officer,
   *       client staff 8, office 3.
   *   <li>150: onboarding without any recorded action (unknown aging).
   *   <li>120: disbursed 01-10, onboarding entered 01-02 (cycle 8 days).
   *   <li>Excluded: 130 disbursed in December, 140 rejected, 200 in office 2.
   * </ul>
   */
  @BeforeEach
  void seed() {
    CreditOriginationTestSchema.truncate(jdbc);
    CreditOriginationTestSchema.businessDate(LocalDate.of(2026, 1, 20));
    named = new NamedParameterJdbcTemplate(jdbc);
    previousTenant = CreditOriginationCrmFixtures.bindTenant();
    reader = mock(CreditOriginationProjectionReader.class);
    jdbc.update(
        "INSERT INTO m_office (id, hierarchy, name) VALUES (1, '.1.', 'Head Office'),"
            + " (2, '.2.', 'Other Office'), (3, '.1.3.', 'North Branch')");
    jdbc.update(
        "INSERT INTO m_staff (id, display_name, office_id) VALUES (7, 'Ana Officer', 1),"
            + " (8, 'Beto Staff', 3), (9, 'Foreign Staff', 2)");
    jdbc.update("INSERT INTO m_appuser (id, username) VALUES (5, 'maria')");
    jdbc.update(
        "INSERT INTO m_product_loan (id, name) VALUES (1, 'Simple credit'), (2, 'SME credit')");
    client(10, 1, 300, "Seven Days", null);
    client(11, 3, 300, "Branch Client", 8L);
    client(12, 1, 300, "Disbursed In Period", null);
    client(13, 1, 300, "Disbursed Before", null);
    client(14, 1, 300, "Rejected", null);
    client(15, 1, 100, "Unknown Aging", null);
    client(20, 2, 300, "Other Office", null);
    loan(100, 10, 1, 100, null, null, 7L);
    loan(110, 11, 2, 200, "2026-01-18", null, null);
    loan(120, 12, 1, 300, "2026-01-05", "2026-01-10", null);
    loan(130, 13, 1, 300, "2025-12-01", "2025-12-15", null);
    loan(140, 14, 1, 500, null, null, null);
    loan(150, 15, 1, 100, null, null, null);
    loan(200, 20, 1, 100, null, null, null);
    prospect(30, 10, "PENDING", "2026-01-13 09:00:00");
    prospect(32, 12, "COMPLETED", "2026-01-02 09:00:00");
    // Real TIMESTAMP audit columns: the compliance reader must not take them as epoch millis.
    jdbc.update(
        "INSERT INTO m_client_kyc_verification VALUES"
            + " (60, 11, 'In Review', NULL, TIMESTAMP '2026-01-16 09:00:00',"
            + " TIMESTAMP '2026-01-16 09:00:00')");
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void portfolioHoldsApplicationsInOriginationAndDisbursementsOfThePeriod() {
    final CreditCommercialPortfolioData portfolio = portfolio(request -> {});

    assertEquals(LocalDate.of(2026, 1, 1), portfolio.period().from());
    assertEquals(LocalDate.of(2026, 1, 20), portfolio.period().to());
    assertEquals(List.of(100L, 110L, 150L, 120L), loanIds(portfolio));
    assertEquals(4, portfolio.metrics().totalApplications());
    assertEquals(3, portfolio.metrics().inOrigination());
    assertEquals(1, portfolio.metrics().disbursedInPeriod());
    assertEquals(0, portfolio.metrics().inactiveOverThreshold());
    assertEquals(1, portfolio.metrics().aging().orange());
    assertEquals(1, portfolio.metrics().aging().yellow());
    assertEquals(1, portfolio.metrics().aging().unknown());
    assertEquals(2, portfolio.metrics().tenDayRule().measured());
    assertEquals(new BigDecimal("100.00"), portfolio.metrics().tenDayRule().compliancePercent());
    assertEquals(new BigDecimal("8.00"), portfolio.metrics().cycleTime().medianDays());
    assertEquals(4, portfolio.metrics().scoreDistribution().notScored());
    assertEquals(8, portfolio.stages().size());
    assertEquals(2, portfolio.stages().get(0).applications());
    assertEquals(1, portfolio.stages().get(1).applications());
    assertEquals(1, portfolio.stages().get(7).completed());
    assertEquals("AVAILABLE", portfolio.crmSync().status());

    final Application sevenDays = application(portfolio, 100L);
    assertEquals("ONBOARDING", sevenDays.currentStage());
    assertEquals(7L, sevenDays.aging().daysSinceLastAction());
    assertEquals("ORANGE", sevenDays.aging().trafficLight());
    assertEquals(7L, sevenDays.executive().staffId());
    assertEquals("m_loan.loan_officer_id", sevenDays.executive().source());
    assertEquals("Head Office", sevenDays.officeName());
    assertEquals("Simple credit", sevenDays.productName());
    assertEquals("000000100", sevenDays.references().loanAccountNo());
    assertEquals(30L, sevenDays.references().prospectId());
    assertEquals(10L, sevenDays.references().clientId());
    assertNull(sevenDays.applicationId());
    assertEquals("MISSING", sevenDays.crmSync().status());
    assertEquals("COMMERCIAL_EXECUTIVE", sevenDays.responsibleDepartment());

    final Application clientStaff = application(portfolio, 110L);
    assertEquals("COMPLIANCE", clientStaff.currentStage());
    assertEquals(8L, clientStaff.executive().staffId());
    assertEquals("m_client.staff_id", clientStaff.executive().source());
    assertEquals("North Branch", clientStaff.officeName());

    final Application disbursed = application(portfolio, 120L);
    assertEquals("DISBURSEMENT", disbursed.currentStage());
    assertEquals("COMPLETED", disbursed.stageStatus());
    assertEquals(LocalDate.of(2026, 1, 10), disbursed.aging().disbursedOn());
    assertEquals(8L, disbursed.aging().daysInOrigination());
  }

  @Test
  void reportingPeriodSelectsTheDisbursedCohort() {
    final CreditCommercialPortfolioData december =
        portfolio(
            request -> {
              request.setPeriodFrom("2025-12-01");
              request.setPeriodTo("2025-12-31");
            });

    assertEquals(List.of(100L, 110L, 150L, 130L), loanIds(december));
    assertEquals(1, december.metrics().disbursedInPeriod());
    // No onboarding entry is recorded for loan 130: its cycle is not measured.
    assertEquals(1, december.metrics().cycleTime().unmeasured());
    assertNull(december.metrics().cycleTime().medianDays());
  }

  /** Acceptance 4: each row references its individual board, and both agree. */
  @Test
  void applicationsAgreeWithTheirIndividualOriginationBoards() {
    final CreditOriginationBoardReadPlatformService boards =
        new CreditOriginationBoardReadPlatformServiceImpl(
            named,
            user(".1."),
            CreditOriginationCrmFixtures.service(reader),
            new EnrollmentFileAccessLog(jdbc));

    for (Application application : portfolio(request -> {}).applications().getPageItems()) {
      assertEquals("CREDIT_APPLICATION", application.board().type());
      assertEquals(
          "/v2/credit-applications/" + application.references().loanId() + "/origination-board",
          application.board().path());
      final CreditOriginationBoardData board =
          boards.retrieve(Long.valueOf(application.board().key()));
      assertEquals(application.references().loanId(), board.creditApplicationId());
      assertEquals(application.aging().lastActionOn(), board.currentStageAging().lastActionOn());
      if (!"COMPLETED".equals(application.stageStatus())) {
        assertEquals(board.currentStage(), application.currentStage());
        assertEquals(
            board.currentStageAging().daysSinceLastAction(),
            application.aging().daysSinceLastAction());
        assertEquals(board.currentStageAging().trafficLight(), application.aging().trafficLight());
      }
    }
  }

  @Test
  void crmApplicationsWithoutLoansAndCorrelatedSnapshotsJoinThePortfolio() {
    stubPipeline();

    final CreditCommercialPortfolioData portfolio = portfolio(request -> {});

    assertEquals(
        List.of("SOL-A", "110", "SOL-B", "150", "SOL-C", "120"),
        portfolio.applications().getPageItems().stream()
            .map(item -> item.applicationId() != null ? item.applicationId() : key(item))
            .toList());
    assertEquals(6, portfolio.metrics().totalApplications());
    assertEquals(1, portfolio.metrics().inactiveOverThreshold());
    assertEquals(1, portfolio.crmSync().staleCount());

    final Application crmOnly = application(portfolio, "SOL-A");
    assertNull(crmOnly.references().loanId());
    assertNull(crmOnly.references().clientId());
    assertEquals("FILE_INTEGRATION", crmOnly.currentStage());
    assertEquals("ACTION_REQUIRED", crmOnly.crmStatus());
    assertEquals(12L, crmOnly.aging().daysSinceLastAction());
    assertEquals("RED", crmOnly.aging().trafficLight());
    assertEquals("CRM_PROSPECT", crmOnly.board().type());
    assertEquals("Head Office", crmOnly.officeName());
    assertEquals("Simple credit", crmOnly.productName());
    assertNull(crmOnly.executive());
    assertEquals("Carlos Ramirez", crmOnly.crmResponsibleOfficer());
    assertEquals("AVAILABLE", crmOnly.crmSync().status());

    final Application enriched = application(portfolio, "SOL-B");
    assertEquals(100L, enriched.references().loanId());
    assertEquals("CREDIT_ANALYSIS", enriched.currentStage());
    assertEquals("CREDIT", enriched.responsibleDepartment());
    assertEquals(1L, enriched.aging().daysSinceLastAction());
    assertEquals("3f9c\u2026b521", enriched.application().maskedIdHash());
    assertEquals(NOW.minusSeconds(30), enriched.crmSync().observedAt().toInstant());

    final Application linkedClient = application(portfolio, "SOL-C");
    assertEquals(11L, linkedClient.references().clientId());
    assertNull(linkedClient.references().loanId());
    assertEquals(8L, linkedClient.executive().staffId());
    assertEquals("m_client.staff_id", linkedClient.executive().source());
    assertEquals("North Branch", linkedClient.officeName());

    assertEquals("STALE", application(portfolio, 120L).crmSync().status());
    assertEquals("MISSING", application(portfolio, 150L).crmSync().status());
    // Only SOL-A recorded Action Required; SOL-B's timeline never entered that stage.
    assertEquals(1, portfolio.metrics().actionRequired().numerator());

    // One bulk CRM read per request; never one call per application.
    verify(reader, times(1)).findCreditPipeline(CreditOriginationCrmFixtures.TENANT);
    verify(reader, never()).findByLoan(any(), any(), any());
    verify(reader, never()).findByApplicationId(any(), any());
  }

  @Test
  void unavailableCrmKeepsFineractApplicationsAndSaysSo() {
    final CreditCommercialPortfolioData portfolio =
        new CreditCommercialPortfolioReadPlatformServiceImpl(
                named, user(".1."), CreditOriginationCrmFixtures.service(null))
            .retrieve(new CreditCommercialPortfolioRequest());

    assertEquals("UNAVAILABLE", portfolio.crmSync().status());
    assertEquals(4, portfolio.metrics().totalApplications());
    portfolio
        .applications()
        .getPageItems()
        .forEach(item -> assertEquals("UNAVAILABLE", item.crmSync().status()));
  }

  /** Acceptance 3: an executive filter shows only their applications and recalculates metrics. */
  @Test
  void executiveAndBranchFiltersRecalculateMetrics() {
    stubPipeline();

    final CreditCommercialPortfolioData executive =
        portfolio(request -> request.setExecutiveId(8L));
    assertEquals(List.of("110", "SOL-C"), keys(executive));
    assertEquals(2, executive.metrics().totalApplications());
    assertEquals(0, executive.metrics().disbursedInPeriod());
    assertEquals(1, executive.metrics().aging().unknown());
    assertEquals(8L, executive.filters().executiveId());

    final CreditCommercialPortfolioData officer = portfolio(request -> request.setExecutiveId(7L));
    assertEquals(List.of("100"), keys(officer));

    final CreditCommercialPortfolioData branch = portfolio(request -> request.setOfficeId(3L));
    assertEquals(List.of("110", "SOL-C"), keys(branch));

    final CreditCommercialPortfolioData product = portfolio(request -> request.setProductId(2L));
    assertEquals(List.of("110", "SOL-C"), keys(product));
  }

  @Test
  void filtersOutsideTheOfficeHierarchyAreRefused() {
    assertThrows(NoAuthorizationException.class, () -> portfolio(r -> r.setOfficeId(2L)));
    assertThrows(NoAuthorizationException.class, () -> portfolio(r -> r.setOfficeId(99L)));
    assertThrows(NoAuthorizationException.class, () -> portfolio(r -> r.setExecutiveId(9L)));
    assertThrows(NoAuthorizationException.class, () -> portfolio(r -> r.setExecutiveId(99L)));

    // A branch user cannot reach the parent office or its staff either.
    final CreditCommercialPortfolioReadPlatformServiceImpl branchUser =
        new CreditCommercialPortfolioReadPlatformServiceImpl(
            named, user(".1.3."), CreditOriginationCrmFixtures.service(reader));
    final CreditCommercialPortfolioRequest parent = new CreditCommercialPortfolioRequest();
    parent.setOfficeId(1L);
    assertThrows(NoAuthorizationException.class, () -> branchUser.retrieve(parent));
    final CreditCommercialPortfolioData scoped =
        branchUser.retrieve(new CreditCommercialPortfolioRequest());
    assertEquals(List.of(110L), loanIds(scoped));
    assertEquals(1, scoped.metrics().totalApplications());
  }

  @Test
  void paginationIsStableAndMetricsCoverTheWholePopulation() {
    stubPipeline();

    final CreditCommercialPortfolioData first =
        portfolio(
            request -> {
              request.setOffset(0);
              request.setLimit(2);
            });
    final CreditCommercialPortfolioData second =
        portfolio(
            request -> {
              request.setOffset(2);
              request.setLimit(2);
            });
    final CreditCommercialPortfolioData third =
        portfolio(
            request -> {
              request.setOffset(4);
              request.setLimit(2);
            });

    assertEquals(List.of("SOL-A", "110"), keys(first));
    assertEquals(List.of("100", "150"), keys(second));
    assertEquals(List.of("SOL-C", "120"), keys(third));
    assertEquals(6, first.applications().getTotalFilteredRecords());
    assertEquals(first.metrics(), third.metrics());
    assertEquals(first.stages(), second.stages());

    final CreditCommercialPortfolioData ascending =
        portfolio(request -> request.setSortOrder("ASC"));
    assertEquals(List.of("100", "110", "SOL-A", "150", "SOL-C", "120"), keys(ascending));
  }

  @Test
  void regulatoryValuesAgreeWithTheIndividualBoardsAndAddUp() {
    stubRegulatoryPipeline();

    final CreditCommercialPortfolioData portfolio = portfolio(request -> {});

    final CreditOriginationBoardReadPlatformService boards =
        new CreditOriginationBoardReadPlatformServiceImpl(
            named,
            user(".1."),
            CreditOriginationCrmFixtures.service(reader),
            new EnrollmentFileAccessLog(jdbc));
    for (Application row : portfolio.applications().getPageItems()) {
      final CreditOriginationBoardData board =
          "CRM_PROSPECT".equals(row.board().type())
              ? boards.retrieveProspect(row.board().key())
              : boards.retrieve(Long.valueOf(row.board().key()));
      assertEquals(board.application(), row.application(), key(row));
      assertEquals(board.fileIndexSummary(), row.fileIndexSummary(), key(row));
      assertEquals(board.regulatory().c0441(), row.regulatory().c0441(), key(row));
      assertEquals(board.regulatory().retention(), row.regulatory().retention(), key(row));
      final var expected = board.regulatory().updatedBureau();
      final var actual = row.regulatory().updatedBureau();
      assertEquals(expected.status(), actual.status(), key(row));
      assertEquals(expected.reason(), actual.reason(), key(row));
      assertEquals(expected.blocks(), actual.blocks(), key(row));
    }

    final var renewal = application(portfolio, "SOL-RENEWAL");
    assertEquals("RENEWAL", renewal.application().type());
    assertEquals(101L, renewal.application().previousLoan().loanId());
    assertEquals("000000101", renewal.application().previousLoan().accountNo());
    assertEquals("PROPOSAL", renewal.regulatory().updatedBureau().blocks());
    assertEquals("WON", renewal.regulatory().c0441().blocks());
    // The CRM names a loan of another client: only the reference it gave is shown.
    final var restructuring = application(portfolio, "SOL-RESTRUCTURING");
    assertNull(restructuring.application().previousLoan().loanId());
    assertNull(restructuring.application().previousLoan().accountNo());
    assertEquals("CR-9", restructuring.application().previousLoan().reference());
    // Without the CRM, a top-up is a renewal of the loan that it closes.
    final var topUp = application(portfolio, 150L);
    assertEquals("m_loan.is_topup", topUp.application().typeSource());
    assertEquals(151L, topUp.application().previousLoan().loanId());
    assertNull(application(portfolio, 110L).application().type());

    final var regulatory = portfolio.regulatory();
    assertEquals(6, portfolio.metrics().totalApplications());
    assertEquals(new FileIndexTotals(6, 1, 2, 3, 15), regulatory.fileIndex());
    assertEquals(new UpdatedBureauTotals(3, 2, 1, 1, 2, 0, 0, 2, 2), regulatory.updatedBureau());
    assertEquals(
        new C0441Totals(LocalDate.of(2028, 1, 1), 2, 1, 0, 1, 0, 1, 0, 0, 3), regulatory.c0441());
    assertEquals(2, portfolio.stages().stream().mapToLong(stage -> stage.blocked()).sum());
    assertEquals(
        0, jdbc.queryForObject("SELECT COUNT(*) FROM m_enrollment_file_access", int.class));

    // The cards follow every filter, and a page never changes them.
    final CreditCommercialPortfolioData legalEntities =
        portfolio(
            request -> {
              request.setCustomerProfile("LEGAL_ENTITY");
              request.setLimit(1);
            });
    assertEquals(1, legalEntities.applications().getPageItems().size());
    assertEquals(2, legalEntities.regulatory().fileIndex().total());
    assertEquals(2, legalEntities.regulatory().c0441().legalEntities());
    assertEquals(0, legalEntities.regulatory().c0441().profileUnknown());
  }

  @Test
  void theNumberOfQueriesDoesNotGrowWithTheApplications() {
    stubRegulatoryPipeline();
    final var small = Mockito.spy(named);
    portfolioOver(small, request -> {});
    final int few = queries(small);

    final List<Snapshot> snapshots = new ArrayList<>();
    for (long id = 10_000; id < 11_200; id++) {
      loan(id, 10, 1, 100, null, null, 7L);
      snapshots.add(
          CreditOriginationCrmFixtures.prospect("SOL-" + id, PipelineStatus.SCORE_EVALUATION)
              .linked(10L, id)
              .application(
                  evidence(CreditApplicationType.RENEWAL, new PreviousLoan(id - 1, null), null))
              .build());
    }
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT)).thenReturn(snapshots);
    final var spy = Mockito.spy(named);
    final CreditCommercialPortfolioData large = portfolioOver(spy, request -> request.setLimit(5));

    assertEquals(1_204, large.metrics().totalApplications());
    assertEquals(1_201, large.regulatory().updatedBureau().total());
    assertEquals(5, large.applications().getPageItems().size());
    // Previous loans are read 500 at a time: 1,200 of them take two queries more than one does.
    assertTrue(queries(spy) <= few + 2, () -> queries(spy) + " queries instead of " + few);
    verify(reader, times(2)).findCreditPipeline(CreditOriginationCrmFixtures.TENANT);
    verify(reader, never()).findByLoan(any(), any(), any());
  }

  @Test
  void portfolioReadsNeverWrite() {
    stubPipeline();
    final String snapshot =
        "SELECT (SELECT COUNT(*) FROM m_credit_origination_stage_event) || ':'"
            + " || (SELECT COUNT(*) FROM m_loan) || ':'"
            + " || (SELECT COUNT(*) FROM m_loan WHERE disbursedon_date IS NOT NULL) || ':'"
            + " || (SELECT COUNT(*) FROM m_prospect_registration)";
    final String before = jdbc.queryForObject(snapshot, String.class);

    portfolio(request -> {});
    history().retrieve(100L);

    assertEquals(before, jdbc.queryForObject(snapshot, String.class));
    assertTrue(
        CreditCommercialPortfolioReadPlatformServiceImpl.class
            .getAnnotation(Transactional.class)
            .readOnly());
    assertTrue(
        CreditOriginationHistoryReadPlatformServiceImpl.class
            .getAnnotation(Transactional.class)
            .readOnly());
  }

  @Test
  void loanHistoryListsRecordedEventsNewestFirstWithActors() {
    stubPipeline();
    jdbc.update(
        "INSERT INTO m_credit_origination_stage_event (loan_id, client_id, stage_code,"
            + " new_status, occurred_on_utc, recorded_on_utc, actor_id, source, event_key, reason,"
            + " component_code, income_amount) VALUES"
            + " (100, 10, 'ONBOARDING', 'IN_PROGRESS', TIMESTAMP '2026-01-14 10:00:00',"
            + " TIMESTAMP '2026-01-14 10:00:01', 5, 'ORCHESTRATOR', 'e-1', 'Documents requested',"
            + " NULL, NULL),"
            + " (100, 10, 'PARAMETRIC_SCORE', 'COMPLETED', TIMESTAMP '2026-01-15 08:00:00',"
            + " TIMESTAMP '2026-01-15 08:00:01', NULL, 'ORCHESTRATOR', 'e-2', NULL,"
            + " 'IDENTITY', 12345.67)");
    when(reader.findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 100L))
        .thenReturn(Optional.of(solB()));

    final CreditOriginationHistoryData history = history().retrieve(100L);

    assertEquals(100L, history.creditApplicationId());
    assertEquals("SOL-B", history.applicationId());
    assertEquals("Seven Days", history.customerName());
    assertFalse(history.truncated());
    assertEquals("AVAILABLE", history.crmSync().status());
    final List<String> types = history.events().stream().map(Event::type).toList();
    assertEquals(
        List.of(
            "CRM_STAGE_ACTION",
            "CRM_STAGE_ENTERED",
            "CRM_HUMAN_DECISION",
            "SCORE_COMPONENT_EVENT",
            "STAGE_EVENT",
            "PROSPECT_REGISTERED"),
        types);
    final Event stage = history.events().get(4);
    assertEquals("maria", stage.actorName());
    assertEquals(5L, stage.actorId());
    assertEquals("Documents requested", stage.reason());
    assertEquals("IN_PROGRESS", stage.status());
    final Event component = history.events().get(3);
    assertEquals("IDENTITY", component.subject());
    assertEquals("PARAMETRIC_SCORE", component.stage());
    final Event decision = history.events().get(2);
    assertEquals("HUMAN_REVIEW", decision.subject());
    assertEquals("Laura Credit", decision.actorName());
    assertEquals("CREDIT_ANALYSIS", decision.stage());
    assertEquals("Income of \u2026 verified", decision.reason());
    assertEquals(1, history.humanDecisions().size());
    assertEquals("Laura Credit", history.humanDecisions().getFirst().responsibleUser());
    assertEquals("CREDIT_ANALYSIS", history.humanDecisions().getFirst().stage());
    assertEquals("Income of \u2026 verified", history.humanDecisions().getFirst().reason());
  }

  @Test
  void historyIsOfficeScopedAndFailsClosedOnCrmProblems() {
    stubPipeline();
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-A"))
        .thenReturn(Optional.of(solA()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-B"))
        .thenReturn(Optional.of(solB()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-STALE"))
        .thenReturn(Optional.of(stale()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-OTHER"))
        .thenReturn(Optional.of(other()));

    final CreditOriginationHistoryData prospect = history().retrieveProspect("SOL-A");
    assertNull(prospect.creditApplicationId());
    assertEquals("SOL-A", prospect.applicationId());
    assertEquals(
        List.of("CRM_STAGE_ACTION", "CRM_STAGE_ENTERED"),
        prospect.events().stream().map(Event::type).toList());
    assertEquals("FILE_INTEGRATION", prospect.events().getFirst().stage());
    assertEquals("Timeline action", prospect.events().getFirst().reason());

    // A prospect written back with a loan returns that loan's history.
    assertEquals(100L, history().retrieveProspect("SOL-B").creditApplicationId());

    assertThrows(LoanNotFoundException.class, () -> history().retrieve(200L));
    assertThrows(
        CreditOriginationProspectNotFoundException.class,
        () -> history().retrieveProspect("SOL-OTHER"));
    assertThrows(
        CreditOriginationProspectNotFoundException.class,
        () -> history().retrieveProspect("SOL-NONE"));
    assertThrows(
        PlatformServiceUnavailableException.class, () -> history().retrieveProspect("SOL-STALE"));
    assertThrows(
        PlatformServiceUnavailableException.class,
        () ->
            new CreditOriginationHistoryReadPlatformServiceImpl(
                    named, user(".1."), CreditOriginationCrmFixtures.service(null))
                .retrieveProspect("SOL-A"));
  }

  private void stubPipeline() {
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT))
        .thenReturn(
            List.of(
                solA(),
                solB(),
                CreditOriginationCrmFixtures.prospect("SOL-C", PipelineStatus.BUREAU_CONSULTED)
                    .linked(11L, null)
                    .office(99L)
                    .product(2L)
                    .build(),
                stale(),
                other(),
                CreditOriginationCrmFixtures.prospect("SOL-LOST", PipelineStatus.LOST).build()));
  }

  /**
   * A renewal held back by both rules, a restructuring from the last day before C-0441 that names a
   * loan of another client, a new application with a complete file and a top-up without CRM data.
   */
  private void stubRegulatoryPipeline() {
    jdbc.update(
        "UPDATE m_loan SET is_topup = TRUE, submittedon_date = DATE '2026-01-05' WHERE id = 150");
    loan(101, 10, 1, 600, "2025-01-05", "2025-01-10", null);
    loan(151, 15, 1, 600, "2025-01-05", "2025-01-10", null);
    jdbc.update("INSERT INTO m_loan_topup (loan_id, closure_loan_id) VALUES (150, 151)");
    final Snapshot renewal =
        CreditOriginationCrmFixtures.prospect("SOL-RENEWAL", PipelineStatus.SCORE_EVALUATION)
            .linked(10L, 100L)
            .profile(CreditCustomerProfile.LEGAL_ENTITY)
            .application(
                evidence(
                    CreditApplicationType.RENEWAL,
                    new PreviousLoan(101L, "CR-1"),
                    new C0441Evidence(LocalDate.of(2028, 1, 1), false)))
            .build();
    final Snapshot restructuring =
        CreditOriginationCrmFixtures.prospect("SOL-RESTRUCTURING", PipelineStatus.SCORE_EVALUATION)
            .linked(11L, null)
            .profile(CreditCustomerProfile.LEGAL_ENTITY)
            .application(
                new ApplicationEvidence(
                    CreditApplicationType.RESTRUCTURING,
                    Instant.parse("2026-01-15T00:00:00Z"),
                    CreditClass.COMMERCIAL,
                    false,
                    new PreviousLoan(200L, "CR-9"),
                    new BureauConsultation(
                        Instant.parse("2026-01-16T00:00:00Z"),
                        "SOL-RESTRUCTURING",
                        "bureau-1",
                        "Maria Lopez",
                        Instant.parse("2026-01-15T12:00:00Z")),
                    List.of(),
                    null,
                    new C0441Evidence(LocalDate.of(2027, 12, 31), null)))
            .build();
    final Snapshot complete =
        CreditOriginationCrmFixtures.prospect("SOL-NEW", PipelineStatus.UNDER_VERIFICATION)
            .application(evidence(CreditApplicationType.NEW, null, null))
            .build();
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT))
        .thenReturn(List.of(renewal, restructuring, complete));
    when(reader.findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 100L))
        .thenReturn(Optional.of(renewal));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-RESTRUCTURING"))
        .thenReturn(Optional.of(restructuring));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-NEW"))
        .thenReturn(Optional.of(complete));
  }

  /** The first four documents are indexed: all that a natural person needs until compliance. */
  private static ApplicationEvidence evidence(
      final CreditApplicationType type, final PreviousLoan previous, final C0441Evidence c0441) {
    return new ApplicationEvidence(
        type,
        Instant.parse("2026-01-15T00:00:00Z"),
        CreditClass.COMMERCIAL,
        false,
        previous,
        null,
        Stream.of(
                CreditFileDocument.IDENTIFICATION,
                CreditFileDocument.PROOF_OF_ADDRESS,
                CreditFileDocument.TAX_CERTIFICATE,
                CreditFileDocument.BANK_STATEMENTS)
            .map(
                document ->
                    new FileIndexEntry(document, FileSystem.REPOSITORY, "ref-1", "Repository"))
            .toList(),
        null,
        c0441);
  }

  private CreditCommercialPortfolioData portfolioOver(
      final NamedParameterJdbcTemplate template,
      final Consumer<CreditCommercialPortfolioRequest> setup) {
    final CreditCommercialPortfolioRequest request = new CreditCommercialPortfolioRequest();
    setup.accept(request);
    return new CreditCommercialPortfolioReadPlatformServiceImpl(
            template, user(".1."), CreditOriginationCrmFixtures.service(reader))
        .retrieve(request);
  }

  private static int queries(final NamedParameterJdbcTemplate spy) {
    return (int)
        Mockito.mockingDetails(spy).getInvocations().stream()
            .filter(call -> call.getMethod().getName().startsWith("query"))
            .filter(call -> call.getArguments()[0] instanceof String)
            .count();
  }

  private static Snapshot solA() {
    return CreditOriginationCrmFixtures.prospect("SOL-A", PipelineStatus.ACTION_REQUIRED)
        .office(1L)
        .lastAction(
            CreditOriginationStageCode.FILE_INTEGRATION, Instant.parse("2026-01-08T09:00:00Z"))
        .build();
  }

  private static Snapshot solB() {
    return CreditOriginationCrmFixtures.prospect("SOL-B", PipelineStatus.HUMAN_REVIEW)
        .idHash("3f9c5b0d93f24a6886d0c1f7be2a4d5390ab16ce7788d3f04b5c6e1da2f0b521")
        .linked(10L, 100L)
        .lastAction(
            CreditOriginationStageCode.CREDIT_ANALYSIS, Instant.parse("2026-01-19T09:00:00Z"))
        .decisions(
            List.of(
                new HumanDecision(
                    DecisionType.HUMAN_REVIEW,
                    "APPROVED",
                    "Laura Credit",
                    Instant.parse("2026-01-19T08:00:00Z"),
                    "Income of PEGJ850101HDFRRN09 verified")))
        .build();
  }

  private static Snapshot stale() {
    return CreditOriginationCrmFixtures.prospect("SOL-STALE", PipelineStatus.WON)
        .linked(12L, 120L)
        .observedAt(NOW.minusSeconds(300))
        .build();
  }

  private static Snapshot other() {
    return CreditOriginationCrmFixtures.prospect("SOL-OTHER", PipelineStatus.BUREAU_CONSULTED)
        .office(2L)
        .build();
  }

  private CreditCommercialPortfolioData portfolio(
      final Consumer<CreditCommercialPortfolioRequest> setup) {
    return portfolioOver(named, setup);
  }

  private CreditOriginationHistoryReadPlatformServiceImpl history() {
    return new CreditOriginationHistoryReadPlatformServiceImpl(
        named, user(".1."), CreditOriginationCrmFixtures.service(reader));
  }

  private static PlatformSecurityContext user(final String hierarchy) {
    return CreditOriginationTestSchema.userIn(hierarchy);
  }

  private static List<Long> loanIds(final CreditCommercialPortfolioData portfolio) {
    return portfolio.applications().getPageItems().stream()
        .map(item -> item.references().loanId())
        .toList();
  }

  private static List<String> keys(final CreditCommercialPortfolioData portfolio) {
    return portfolio.applications().getPageItems().stream()
        .map(CreditCommercialPortfolioIntegrationTest::key)
        .toList();
  }

  /** The application's own board key: the loan ID, else the CRM Application ID. */
  private static String key(final Application application) {
    return application.board().key();
  }

  private static Application application(
      final CreditCommercialPortfolioData portfolio, final Long loanId) {
    return portfolio.applications().getPageItems().stream()
        .filter(item -> loanId.equals(item.references().loanId()))
        .findFirst()
        .orElseThrow();
  }

  private static Application application(
      final CreditCommercialPortfolioData portfolio, final String applicationId) {
    return portfolio.applications().getPageItems().stream()
        .filter(item -> applicationId.equals(item.applicationId()))
        .findFirst()
        .orElseThrow();
  }

  private static void client(
      final long id, final long officeId, final int status, final String name, final Long staff) {
    jdbc.update(
        "INSERT INTO m_client (id, office_id, status_enum, activation_date, display_name,"
            + " staff_id) VALUES (?, ?, ?, CASE WHEN ? = 300 THEN DATE '2026-01-01' END, ?, ?)",
        id,
        officeId,
        status,
        status,
        name,
        staff);
  }

  private static void loan(
      final long id,
      final long clientId,
      final long productId,
      final int status,
      final String approvedOn,
      final String disbursedOn,
      final Long officer) {
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code,"
            + " approvedon_date, disbursedon_date, loan_officer_id, account_no)"
            + " VALUES (?, ?, ?, ?, 'USD', CAST(? AS DATE), CAST(? AS DATE), ?, ?)",
        id,
        clientId,
        productId,
        status,
        approvedOn,
        disbursedOn,
        officer,
        String.format("%09d", id));
  }

  private static void prospect(
      final long id, final long clientId, final String status, final String createdOn) {
    jdbc.update(
        "INSERT INTO m_prospect_registration VALUES (?, ?, ?, CAST(? AS TIMESTAMP),"
            + " CAST(? AS TIMESTAMP))",
        id,
        clientId,
        status,
        createdOn,
        createdOn);
  }
}
