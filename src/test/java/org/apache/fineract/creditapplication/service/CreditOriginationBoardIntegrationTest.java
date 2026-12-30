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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentEventCommand;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageEventCommand;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.BureauConsultation;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.DecisionType;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class CreditOriginationBoardIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final OffsetDateTime EVIDENCE_ON = OffsetDateTime.parse("2026-01-04T10:00:00Z");
  private static final OffsetDateTime COMPLETED_ON = OffsetDateTime.parse("2026-01-05T10:00:00Z");

  private static DriverManagerDataSource dataSource;
  private static JdbcTemplate jdbc;
  private CreditOriginationBoardReadPlatformService boardService;
  private CreditOriginationStageEventService eventService;
  private CreditOriginationProjectionReader reader;
  private FineractPlatformTenant previousTenant;

  @BeforeAll
  static void createSchema() {
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    CreditOriginationTestSchema.create(jdbc);
  }

  @BeforeEach
  void setUp() {
    CreditOriginationTestSchema.truncate(jdbc);
    CreditOriginationTestSchema.businessDate(LocalDate.of(2026, 1, 20));
    jdbc.update("INSERT INTO m_office VALUES (1, '.1.'), (2, '.2.')");
    jdbc.update("INSERT INTO m_appuser VALUES (5, 'reviewer')");
    jdbc.update("INSERT INTO m_staff VALUES (7, 'Ana Officer')");
    jdbc.update("INSERT INTO m_client VALUES (10, 1, NULL, 300, DATE '2026-01-01', 'Acme', 1)");
    jdbc.update("INSERT INTO m_client VALUES (20, 2, NULL, 300, DATE '2026-01-01', 'Hidden')");
    jdbc.update(
        "INSERT INTO m_loan VALUES (100, 10, 1, 100, 'USD', NULL, NULL, NULL, NULL, NULL, 7)");
    jdbc.update(
        "INSERT INTO m_loan VALUES (200, 20, 1, 100, 'USD', NULL, NULL, NULL, NULL, NULL, NULL)");
    jdbc.update(
        "INSERT INTO m_prospect_registration VALUES"
            + " (30, 10, 'PENDING', TIMESTAMP '2026-01-01 00:00:00',"
            + " TIMESTAMP '2026-01-01 00:00:00')");

    final PlatformSecurityContext context = CreditOriginationTestSchema.userIn(".1.");
    final NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
    previousTenant = CreditOriginationCrmFixtures.bindTenant();
    reader = mock(CreditOriginationProjectionReader.class);
    when(reader.findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 100L))
        .thenReturn(Optional.empty());
    boardService =
        new CreditOriginationBoardReadPlatformServiceImpl(
            named,
            context,
            CreditOriginationCrmFixtures.service(reader),
            new EnrollmentFileAccessLog(jdbc));
    eventService = new CreditOriginationStageEventServiceImpl(named, context);
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void newApplicationStartsAtOnboardingAndNeverLeaksAnotherOffice() {
    final CreditOriginationBoardData board = boardService.retrieve(100L);

    assertEquals(9, board.stages().size());
    assertEquals(
        Arrays.stream(CreditOriginationStageCode.values()).map(Enum::name).toList(),
        board.stages().stream().map(CreditOriginationStageData::code).toList());
    assertEquals("ONBOARDING", board.currentStage());
    assertEquals("CURRENT", board.stages().getFirst().status());
    assertEquals(30L, board.prospectId());
    assertEquals(1L, board.officeId());
    assertEquals(7L, board.responsibleStaffId());
    assertEquals("Ana Officer", board.responsibleStaffName());
    // The prospect registration on 2026-01-01 is the last recorded action.
    assertEquals("STALLED", board.currentStageAging().status());
    assertEquals("RED", board.currentStageAging().trafficLight());
    assertEquals(19L, board.currentStageAging().daysSinceLastAction());
    assertEquals(19L, board.currentStageAging().daysInStage());
    assertEquals("Acme", board.customerName());
    assertNull(board.customerProfile());
    assertEquals("MISSING", board.crmSync().status());
    assertNull(board.humanDecisions());
    final CreditOriginationStageData scoring = board.stages().get(2);
    assertEquals(
        List.of(
            "IDENTITY", "BANK_STATEMENTS", "CREDIT_BUREAU", "PAYMENT_CAPACITY", "SYNTAGE", "SAT"),
        scoring.pendingRequirements());
    assertEquals("NATURAL_PERSON", board.parametricScore().scoringProfile());
    assertTrue(scoring.scoreComponents().stream().allMatch(c -> "UNAVAILABLE".equals(c.status())));
    assertNull(scoring.completedOn());
    assertThrows(LoanNotFoundException.class, () -> boardService.retrieve(200L));
    assertThrows(LoanNotFoundException.class, () -> boardService.retrieve(999L));
  }

  @Test
  void automaticAndExplicitEvidenceBuildsTheCompleteLifecycle() {
    jdbc.update(
        "UPDATE m_prospect_registration SET registration_status = 'COMPLETED',"
            + " last_modified_on_utc = TIMESTAMP '2026-01-02 09:00:00' WHERE id = 30");
    jdbc.update(
        "INSERT INTO m_client_kyc_verification VALUES"
            + " (40, 10, 'Approved', 1767348000000, TIMESTAMP '2026-01-02 10:00:00',"
            + " TIMESTAMP '2026-01-02 10:00:00')");
    jdbc.update("INSERT INTO m_client_kyc_decision VALUES (41, 40, 'Approved')");
    publishMandatoryEvidence();
    record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1");
    record(CreditOriginationStageCode.FILE_INTEGRATION, "file-1");
    record(CreditOriginationStageCode.CREDIT_ANALYSIS, "analysis-1");

    CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("APPROVAL", board.currentStage());
    assertEquals(5, completedCount(board));
    assertEquals(List.of(), board.stages().get(2).pendingRequirements());
    assertEquals(COMPLETED_ON, board.currentStageAging().enteredOn());
    assertEquals(15L, board.currentStageAging().daysInStage());

    jdbc.update(
        "UPDATE m_loan SET loan_status_id = 200, approvedon_date = DATE '2026-01-06',"
            + " approvedon_userid = 5 WHERE id = 100");
    record(CreditOriginationStageCode.LEGAL_INSTRUMENTATION, "legal-1");
    board = boardService.retrieve(100L);
    assertEquals("DISBURSEMENT", board.currentStage());

    jdbc.update(
        "UPDATE m_loan SET loan_status_id = 300, disbursedon_date = DATE '2026-01-08',"
            + " disbursedon_userid = 5 WHERE id = 100");
    jdbc.update(
        "INSERT INTO m_loan_transaction VALUES" + " (50, 100, 2, DATE '2026-02-01', 25.00, false)");
    board = boardService.retrieve(100L);
    assertEquals("RECOVERY", board.currentStage());
    assertEquals("CURRENT", board.stages().get(8).status());
    assertEquals(50L, board.stages().get(8).details().transactionId());
    assertEquals("NOT_APPLICABLE", board.currentStageAging().status());

    jdbc.update(
        "UPDATE m_loan SET loan_status_id = 600, closedon_date = DATE '2026-03-01'"
            + " WHERE id = 100");
    board = boardService.retrieve(100L);
    assertNull(board.currentStage());
    assertEquals(9, completedCount(board));
    assertEquals(OffsetDateTime.parse("2026-03-01T00:00:00Z"), board.stages().get(8).completedOn());
  }

  @Test
  void complianceReadsTheTimestampColumnsOfAKycVerification() {
    jdbc.update(
        "UPDATE m_prospect_registration SET registration_status = 'COMPLETED',"
            + " last_modified_on_utc = TIMESTAMP '2026-01-02 09:00:00' WHERE id = 30");
    // No provider timestamp: the verification's own last modification is the compliance evidence.
    jdbc.update(
        "INSERT INTO m_client_kyc_verification VALUES"
            + " (40, 10, 'In Review', NULL, TIMESTAMP '2026-01-02 10:00:00',"
            + " TIMESTAMP '2026-01-03 11:30:00')");

    CreditOriginationBoardData board = boardService.retrieve(100L);
    CreditOriginationStageData compliance = board.stages().get(1);
    assertEquals("COMPLIANCE", board.currentStage());
    assertEquals("CURRENT", compliance.status());
    assertEquals("In Review", compliance.details().sourceStatus());
    assertEquals(OffsetDateTime.parse("2026-01-03T11:30:00Z"), compliance.lastUpdatedOn());

    jdbc.update("INSERT INTO m_client_kyc_decision VALUES (41, 40, 'Approved')");
    board = boardService.retrieve(100L);
    compliance = board.stages().get(1);
    assertEquals("COMPLETED", compliance.status());
    assertEquals(OffsetDateTime.parse("2026-01-03T11:30:00Z"), compliance.completedOn());
    assertEquals("PARAMETRIC_SCORE", board.currentStage());
  }

  @Test
  void explicitEventsAreIdempotentAndRejectClientLoanMismatch() {
    assertTrue(record(CreditOriginationStageCode.COMPLIANCE, "same-key"));
    assertFalse(record(CreditOriginationStageCode.COMPLIANCE, "same-key"));
    assertEquals(1, eventCount());

    final CreditOriginationStageEventCommand mismatched =
        command(CreditOriginationStageCode.COMPLIANCE, "bad", 20L, COMPLETED_ON);
    assertThrows(RuntimeException.class, () -> eventService.recordStageEvent(mismatched));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            eventService.recordScoreComponentEvent(
                component(CreditOriginationScoreComponent.SAT, "COMPLETED", "sat-x", 20L)));
  }

  @Test
  void latestTerminalEventIsPreservedWithoutDuplicateCurrentStages() {
    jdbc.update(
        "UPDATE m_prospect_registration SET registration_status = 'COMPLETED' WHERE id = 30");
    record(CreditOriginationStageCode.COMPLIANCE, "compliance-1");
    publishMandatoryEvidence();
    record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1");
    final CreditOriginationStageEventCommand blocked =
        new CreditOriginationStageEventCommand(
            100L,
            10L,
            CreditOriginationStageCode.FILE_INTEGRATION,
            "BLOCKED",
            COMPLETED_ON,
            5L,
            "DOCUMENT_SERVICE",
            "missing-id",
            "blocked-1",
            "Identity document is missing");
    assertTrue(eventService.recordStageEvent(blocked));

    final CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("BLOCKED", board.stages().get(3).status());
    assertEquals("FILE_INTEGRATION", board.currentStage());
    assertEquals("Identity document is missing", board.stages().get(3).details().reason());
    assertEquals(0, board.stages().stream().filter(s -> "CURRENT".equals(s.status())).count());
  }

  @ParameterizedTest
  @EnumSource(
      value = CreditOriginationScoreComponent.class,
      names = {
        "IDENTITY",
        "BANK_STATEMENTS",
        "CREDIT_BUREAU",
        "PAYMENT_CAPACITY",
        "SYNTAGE",
        "SAT"
      })
  void eachMandatoryComponentIsRequiredToCompleteScoring(
      final CreditOriginationScoreComponent missing) {
    for (CreditOriginationScoreComponent component : CreditOriginationScoreComponent.values()) {
      if (component != missing
          && component != CreditOriginationScoreComponent.LEGAL_DOCUMENTATION) {
        assertTrue(eventService.recordScoreComponentEvent(perfect(component, component.name())));
      }
    }

    final GeneralPlatformDomainRuleException error =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));

    assertEquals(
        "error.msg.credit.origination.parametric.score.requirements.missing",
        error.getGlobalisationMessageCode());
    assertEquals(List.of(missing.name()), Arrays.asList(error.getDefaultUserMessageArgs()));
    assertEquals(0, stageEventCount());
  }

  @Test
  void optionalRegistriesNeverBlockScoringCompletion() {
    publishMandatoryEvidence();
    publish(CreditOriginationScoreComponent.RUG, "FAILED", "rug-1");

    assertTrue(record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));

    final CreditOriginationStageData scoring = boardService.retrieve(100L).stages().get(2);
    assertEquals("COMPLETED", scoring.status());
    assertEquals(COMPLETED_ON, scoring.completedOn());
    assertEquals(
        List.of(
            "COMPLETED",
            "COMPLETED",
            "UNAVAILABLE",
            "COMPLETED",
            "COMPLETED",
            "COMPLETED",
            "COMPLETED",
            "FAILED",
            "UNAVAILABLE"),
        scoring.scoreComponents().stream().map(c -> c.status()).toList());
  }

  @Test
  void acceptance1PerfectEvidenceScores100PreApprovedWithoutApprovingTheLoan() {
    publishMandatoryEvidence();

    final CreditOriginationBoardData board = boardService.retrieve(100L);

    assertEquals("FINALIZED", board.parametricScore().state());
    assertEquals(Integer.valueOf(100), board.parametricScore().finalScore());
    assertEquals("PRE_APPROVED", board.parametricScore().outcome());
    assertEquals(
        0,
        new BigDecimal("37")
            .compareTo(board.stages().get(2).scoreComponents().get(4).measuredValue()));
    // Read-only: the Fineract loan stays submitted and pending approval.
    assertEquals(
        100,
        jdbc.queryForObject("SELECT loan_status_id FROM m_loan WHERE id = 100", Integer.class));
    assertNull(
        jdbc.queryForObject("SELECT approvedon_date FROM m_loan WHERE id = 100", LocalDate.class));
  }

  @Test
  void acceptance2TwoMonthsOfStatementsWithholdTheScoreAndBlockCompletion() {
    publishMandatoryEvidence();
    assertTrue(
        eventService.recordScoreComponentEvent(
            measured(
                CreditOriginationScoreComponent.BANK_STATEMENTS,
                "statements-2",
                EVIDENCE_ON.plusHours(1),
                new BigDecimal("2"),
                null,
                null)));

    final CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("FILTERS_PENDING", board.parametricScore().state());
    assertNull(board.parametricScore().accumulatedPoints());
    assertNull(board.parametricScore().finalScore());
    final var statements = board.stages().get(2).scoreComponents().get(1);
    assertEquals("PENDING", statements.evaluation());
    assertEquals(Integer.valueOf(3), statements.requiredValue());
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
  }

  @Test
  void acceptance4CommitmentsAtThirtyPercentPauseAndRecordTheOffer() {
    publishMandatoryEvidence();
    assertTrue(
        eventService.recordScoreComponentEvent(
            measured(
                CreditOriginationScoreComponent.PAYMENT_CAPACITY,
                "capacity-paused",
                EVIDENCE_ON.plusHours(1),
                null,
                null,
                new BigDecimal[] {
                  new BigDecimal("37"), new BigDecimal("1000"), new BigDecimal("300")
                })));
    final GeneralPlatformDomainRuleException paused =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
    assertEquals(
        "error.msg.credit.origination.parametric.score.paused",
        paused.getGlobalisationMessageCode());

    assertTrue(
        eventService.recordStageEvent(
            new CreditOriginationStageEventCommand(
                100L,
                10L,
                CreditOriginationStageCode.PARAMETRIC_SCORE,
                "PAUSED",
                COMPLETED_ON,
                5L,
                "ORCHESTRATOR",
                "deposit-offer-1",
                "pause-1",
                "Deposit offer sent")));

    final CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("PAUSED", board.parametricScore().state());
    assertEquals("PAUSED", board.stages().get(2).status());
    assertEquals("deposit-offer-1", board.parametricScore().depositOfferEvent().sourceReference());
    assertEquals("reviewer", board.parametricScore().depositOfferEvent().actorName());
  }

  @Test
  void reportedPointsThatContradictThePolicyAreRejected() {
    final GeneralPlatformDomainRuleException mismatch =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () ->
                eventService.recordScoreComponentEvent(
                    new CreditOriginationScoreComponentEventCommand(
                        100L,
                        10L,
                        CreditOriginationScoreComponent.SYNTAGE,
                        "COMPLETED",
                        EVIDENCE_ON,
                        5L,
                        "ORCHESTRATOR",
                        "syntage-x",
                        "syntage-x",
                        null,
                        new BigDecimal("8"),
                        null,
                        null,
                        null,
                        null,
                        15)));
    assertEquals(
        "error.msg.credit.origination.score.component.measurement.invalid",
        mismatch.getGlobalisationMessageCode());
    assertEquals(0, eventCount());
  }

  @Test
  void legalEntitiesNeedSixMonthsAndTheirLegalDocumentation() {
    jdbc.update("UPDATE m_client SET legal_form_enum = 2 WHERE id = 10");
    publishMandatoryEvidence();
    assertEquals(
        List.of("BANK_STATEMENTS", "LEGAL_DOCUMENTATION"),
        boardService.retrieve(100L).parametricScore().pendingRequirements());

    assertTrue(
        eventService.recordScoreComponentEvent(
            measured(
                CreditOriginationScoreComponent.BANK_STATEMENTS,
                "statements-6",
                EVIDENCE_ON,
                new BigDecimal("6"),
                null,
                null)));
    assertTrue(
        eventService.recordScoreComponentEvent(
            perfect(CreditOriginationScoreComponent.LEGAL_DOCUMENTATION, "legal-docs")));

    final CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("LEGAL_ENTITY", board.customerProfile());
    assertEquals("FINALIZED", board.parametricScore().state());
    assertTrue(record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
  }

  @Test
  void aCorrelatedCrmProjectionDrivesTheFunnelAndHumanDecisions() {
    final Instant actionAt = Instant.parse("2026-01-18T10:05:00Z");
    when(reader.findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 100L))
        .thenReturn(
            Optional.of(
                CreditOriginationCrmFixtures.prospect("SOL-26-04847", PipelineStatus.HUMAN_REVIEW)
                    .linked(10L, 100L)
                    .profile(
                        org.apache.fineract.creditapplication.data.CreditCustomerProfile
                            .SOLE_PROPRIETORSHIP)
                    .lastAction(CreditOriginationStageCode.CREDIT_ANALYSIS, actionAt)
                    .components(CreditOriginationCrmFixtures.perfectScore(actionAt))
                    .decisions(
                        List.of(
                            new HumanDecision(
                                DecisionType.CREDIT_BUREAU_AUTHORIZATION,
                                "AUTHORIZED",
                                "Maria Lopez",
                                Instant.parse("2026-01-08T16:20:00Z"))))
                    .build()));

    final CreditOriginationBoardData board = boardService.retrieve(100L);

    assertEquals("AVAILABLE", board.crmSync().status());
    assertEquals("SOL-26-04847", board.applicationId());
    assertEquals("SOLE_PROPRIETORSHIP", board.customerProfile());
    assertEquals("CREDIT_ANALYSIS", board.currentStage());
    assertEquals("HUMAN_REVIEW", board.stages().get(4).details().sourceStatus());
    assertEquals("FINALIZED", board.parametricScore().state());
    assertEquals("PRE_APPROVED", board.parametricScore().outcome());
    assertEquals("Maria Lopez", board.humanDecisions().getFirst().responsibleUser());
    assertEquals("TWENTY_CRM_TIMELINE", board.currentStageAging().lastActionSource());
    assertEquals(2L, board.currentStageAging().daysSinceLastAction());
    // Fineract stays authoritative for the loan: nothing is approved or disbursed.
    assertEquals("PENDING", board.stages().get(7).status());
  }

  @Test
  void crmProspectsWithoutALoanAreScopedByOfficeAndNeverKeyedAsLoans() {
    final Instant actionAt = Instant.parse("2026-01-09T10:00:00Z");
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-1"))
        .thenReturn(
            Optional.of(
                CreditOriginationCrmFixtures.prospect("SOL-1", PipelineStatus.BUREAU_CONSULTED)
                    .office(1L)
                    .lastAction(CreditOriginationStageCode.PARAMETRIC_SCORE, actionAt)
                    .build()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-2"))
        .thenReturn(
            Optional.of(
                CreditOriginationCrmFixtures.prospect("SOL-2", PipelineStatus.NEW)
                    .office(2L)
                    .build()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-3"))
        .thenReturn(
            Optional.of(
                CreditOriginationCrmFixtures.prospect("SOL-3", PipelineStatus.WON)
                    .linked(10L, 100L)
                    .build()));
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "100"))
        .thenReturn(Optional.empty());

    final CreditOriginationBoardData prospect = boardService.retrieveProspect("SOL-1");
    assertNull(prospect.creditApplicationId());
    assertNull(prospect.loanId());
    assertEquals("SOL-1", prospect.applicationId());
    assertEquals(1L, prospect.officeId());
    assertEquals("PARAMETRIC_SCORE", prospect.currentStage());
    assertEquals("RED", prospect.currentStageAging().trafficLight());
    assertEquals(11L, prospect.currentStageAging().daysSinceLastAction());
    assertEquals("Carlos Ramirez", prospect.responsibleParty());

    // Office 2 is outside the user's hierarchy: indistinguishable from a missing prospect.
    assertThrows(
        CreditOriginationProspectNotFoundException.class,
        () -> boardService.retrieveProspect("SOL-2"));
    // A written-back prospect resolves to its Fineract loan board.
    assertEquals(100L, boardService.retrieveProspect("SOL-3").creditApplicationId());
    // A loan id is never accepted as a CRM Application ID.
    assertThrows(
        CreditOriginationProspectNotFoundException.class,
        () -> boardService.retrieveProspect("100"));
    assertThrows(
        GeneralPlatformDomainRuleException.class, () -> boardService.retrieveProspect(" "));
  }

  @Test
  void aTopUpLoanNeedsAnAuthorizedBureauQueryOfItsOwnToCompleteTheScore() {
    jdbc.update(
        "UPDATE m_loan SET is_topup = TRUE, submittedon_date = DATE '2026-01-04' WHERE id = 100");
    publishMandatoryEvidence();

    // The query is recent enough, but nobody recorded who authorized it.
    CreditOriginationBoardData board = boardService.retrieve(100L);
    assertEquals("RENEWAL", board.application().type());
    assertEquals(
        UpdatedBureauStatus.MISSING_AUTHORIZATION, board.regulatory().updatedBureau().status());
    assertEquals("PROPOSAL", board.regulatory().updatedBureau().blocks());
    assertNull(board.parametricScore().finalScore());
    assertEquals(60, board.parametricScore().provisionalPoints());
    final GeneralPlatformDomainRuleException missing =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
    assertEquals(
        List.of("UPDATED_BUREAU", "CREDIT_BUREAU"),
        Arrays.asList(missing.getDefaultUserMessageArgs()));

    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> eventService.recordScoreComponentEvent(bureau("bureau-2", "Maria Lopez", null)));
    assertTrue(
        eventService.recordScoreComponentEvent(
            bureau("bureau-2", "Maria Lopez", EVIDENCE_ON.plusMinutes(1))));

    board = boardService.retrieve(100L);
    final var rule = board.regulatory().updatedBureau();
    assertEquals(UpdatedBureauStatus.SATISFIED, rule.status());
    assertEquals("Maria Lopez", rule.authorizedBy());
    assertEquals(EVIDENCE_ON.plusMinutes(1), rule.authorizedOn());
    assertNull(rule.blocks());
    assertEquals(100, board.parametricScore().finalScore());
    assertTrue(record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));

    // The same evidence is obsolete for an application submitted after it.
    jdbc.update("UPDATE m_loan SET submittedon_date = DATE '2026-01-05' WHERE id = 100");
    board = boardService.retrieve(100L);
    assertEquals(
        UpdatedBureauStatus.MISSING_CONSULTATION, board.regulatory().updatedBureau().status());
    assertNull(board.parametricScore().finalScore());
  }

  private static CreditOriginationScoreComponentEventCommand bureau(
      final String key, final String authorizedBy, final OffsetDateTime authorizedOn) {
    return new CreditOriginationScoreComponentEventCommand(
        100L,
        10L,
        CreditOriginationScoreComponent.CREDIT_BUREAU,
        "COMPLETED",
        EVIDENCE_ON.plusMinutes(5),
        5L,
        "SCORING_INTEGRATION",
        key,
        key,
        null,
        BigDecimal.ONE,
        null,
        null,
        null,
        null,
        null,
        authorizedBy,
        authorizedOn);
  }

  @Test
  void aCrmRenewalWithTheBureauQueryOfThePreviousCreditCannotReachTheProposal() {
    final Instant actionAt = Instant.parse("2026-01-18T10:05:00Z");
    final Instant submittedAt = Instant.parse("2026-01-15T09:00:00Z");
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-R"))
        .thenReturn(
            Optional.of(renewal(actionAt, submittedAt, Instant.parse("2025-06-01T00:00:00Z"))));

    CreditOriginationBoardData board = boardService.retrieveProspect("SOL-R");

    var rule = board.regulatory().updatedBureau();
    assertEquals(UpdatedBureauStatus.MISSING_CONSULTATION, rule.status());
    assertEquals("CONSULTED_BEFORE_APPLICATION", rule.reason());
    assertEquals(OffsetDateTime.parse("2025-06-01T00:00:00Z"), rule.consultedOn());
    assertEquals(OffsetDateTime.parse("2026-01-15T09:00:00Z"), rule.applicationSubmittedOn());
    assertEquals("Carlos Ramirez", rule.responsibleOfficer());
    assertEquals("PROPOSAL", rule.blocks());
    assertNull(board.parametricScore().finalScore());
    assertNull(board.parametricScore().accumulatedPoints());
    assertEquals(60, board.parametricScore().provisionalPoints());
    assertEquals(
        List.of(100, 90, 70, 60),
        board.parametricScore().projection().scenarios().stream().map(s -> s.points()).toList());
    assertTrue(board.parametricScore().projection().provisional());
    assertEquals("UPDATED_BUREAU", board.stages().get(2).pendingRequirements().getFirst());

    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-R"))
        .thenReturn(
            Optional.of(renewal(actionAt, submittedAt, Instant.parse("2026-01-16T00:00:00Z"))));
    board = boardService.retrieveProspect("SOL-R");
    rule = board.regulatory().updatedBureau();
    assertEquals(UpdatedBureauStatus.SATISFIED, rule.status());
    assertNull(rule.blocks());
    assertEquals(100, board.parametricScore().finalScore());
  }

  private static CreditOriginationProjectionReader.Snapshot renewal(
      final Instant actionAt, final Instant submittedAt, final Instant consultedAt) {
    return CreditOriginationCrmFixtures.prospect("SOL-R", PipelineStatus.SCORE_EVALUATION)
        .lastAction(CreditOriginationStageCode.PARAMETRIC_SCORE, actionAt)
        .components(CreditOriginationCrmFixtures.perfectScore(actionAt))
        .application(
            new ApplicationEvidence(
                CreditApplicationType.RENEWAL,
                submittedAt,
                null,
                null,
                null,
                new BureauConsultation(consultedAt, "SOL-R", "cb-1", "Maria Lopez", consultedAt),
                null,
                null,
                null))
        .build();
  }

  @Test
  void prospectBoardsNeedAnAvailableCrmProjection() {
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, "SOL-1"))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());

    assertThrows(
        PlatformServiceUnavailableException.class, () -> boardService.retrieveProspect("SOL-1"));
  }

  @Test
  void failedOrLaterDatedEvidenceDoesNotSatisfyTheGate() {
    publishMandatoryEvidence();
    eventService.recordScoreComponentEvent(
        componentAt(
            CreditOriginationScoreComponent.SAT, "FAILED", "sat-2", EVIDENCE_ON.plusHours(1)));

    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));

    eventService.recordScoreComponentEvent(
        measured(
            CreditOriginationScoreComponent.SAT,
            "sat-3",
            COMPLETED_ON.plusDays(1),
            null,
            "POSITIVE",
            null));
    // Evidence dated after the completion it would have to support is ignored.
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-2"));
    assertEquals(0, stageEventCount());
  }

  @Test
  void duplicateAndOutOfOrderCompletionsAreRejected() {
    final GeneralPlatformDomainRuleException early =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () -> record(CreditOriginationStageCode.FILE_INTEGRATION, "file-early"));
    assertEquals(
        "error.msg.credit.origination.parametric.score.not.completed",
        early.getGlobalisationMessageCode());
    assertTrue(
        eventService.recordStageEvent(
            new CreditOriginationStageEventCommand(
                100L,
                10L,
                CreditOriginationStageCode.FILE_INTEGRATION,
                "IN_PROGRESS",
                COMPLETED_ON,
                5L,
                "DOCUMENT_SERVICE",
                null,
                "file-progress",
                null)));

    publishMandatoryEvidence();
    assertTrue(record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
    assertFalse(record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1"));
    final GeneralPlatformDomainRuleException duplicate =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-2"));
    assertEquals(
        "error.msg.credit.origination.parametric.score.already.completed",
        duplicate.getGlobalisationMessageCode());
    assertTrue(record(CreditOriginationStageCode.FILE_INTEGRATION, "file-1"));
  }

  @Test
  void concurrentEvidenceAndCompletionAreSerializedPerApplication() throws Exception {
    for (CreditOriginationScoreComponent component :
        List.of(
            CreditOriginationScoreComponent.IDENTITY,
            CreditOriginationScoreComponent.BANK_STATEMENTS,
            CreditOriginationScoreComponent.CREDIT_BUREAU,
            CreditOriginationScoreComponent.PAYMENT_CAPACITY,
            CreditOriginationScoreComponent.SAT)) {
      assertTrue(eventService.recordScoreComponentEvent(perfect(component, component.name())));
    }
    final TransactionTemplate transactions =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    final CountDownLatch evidenceWritten = new CountDownLatch(1);
    final CountDownLatch releaseEvidence = new CountDownLatch(1);
    final ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      final Future<Boolean> evidence =
          executor.submit(
              () ->
                  transactions.execute(
                      status -> {
                        final boolean recorded =
                            eventService.recordScoreComponentEvent(
                                perfect(CreditOriginationScoreComponent.SYNTAGE, "syntage-1"));
                        evidenceWritten.countDown();
                        await(releaseEvidence);
                        return recorded;
                      }));
      assertTrue(evidenceWritten.await(10, TimeUnit.SECONDS));
      final Future<Boolean> completion =
          executor.submit(
              () ->
                  transactions.execute(
                      status -> record(CreditOriginationStageCode.PARAMETRIC_SCORE, "score-1")));

      // The completion waits on the application lock instead of reading half-written evidence.
      assertThrows(TimeoutException.class, () -> completion.get(500, TimeUnit.MILLISECONDS));
      releaseEvidence.countDown();

      assertTrue(evidence.get(10, TimeUnit.SECONDS));
      assertTrue(completion.get(10, TimeUnit.SECONDS));
      assertEquals("COMPLETED", boardService.retrieve(100L).stages().get(2).status());
    } finally {
      releaseEvidence.countDown();
      executor.shutdownNow();
    }
  }

  /** Natural-person evidence of acceptance scenario 1: every filter and block, 100 points. */
  private void publishMandatoryEvidence() {
    for (CreditOriginationScoreComponent component :
        List.of(
            CreditOriginationScoreComponent.IDENTITY,
            CreditOriginationScoreComponent.BANK_STATEMENTS,
            CreditOriginationScoreComponent.CREDIT_BUREAU,
            CreditOriginationScoreComponent.PAYMENT_CAPACITY,
            CreditOriginationScoreComponent.SYNTAGE,
            CreditOriginationScoreComponent.SAT)) {
      assertTrue(
          eventService.recordScoreComponentEvent(
              perfect(component, component.name().toLowerCase(java.util.Locale.ROOT) + "-1")));
    }
  }

  /** COMPLETED evidence of acceptance scenario 1 for one component. */
  private static CreditOriginationScoreComponentEventCommand perfect(
      final CreditOriginationScoreComponent component, final String key) {
    return switch (component) {
      case BANK_STATEMENTS ->
          measured(component, key, EVIDENCE_ON, new BigDecimal("3"), null, null);
      case CREDIT_BUREAU -> measured(component, key, EVIDENCE_ON, BigDecimal.ONE, null, null);
      case SYNTAGE -> measured(component, key, EVIDENCE_ON, BigDecimal.TEN, null, null);
      case SAT -> measured(component, key, EVIDENCE_ON, null, "POSITIVE", null);
      case PAYMENT_CAPACITY ->
          measured(
              component,
              key,
              EVIDENCE_ON,
              null,
              null,
              new BigDecimal[] {
                new BigDecimal("37"), new BigDecimal("1000"), new BigDecimal("200")
              });
      default -> component(component, "COMPLETED", key, 10L);
    };
  }

  private static CreditOriginationScoreComponentEventCommand measured(
      final CreditOriginationScoreComponent component,
      final String key,
      final OffsetDateTime occurredOn,
      final BigDecimal value,
      final String resultCode,
      final BigDecimal[] capacity) {
    return new CreditOriginationScoreComponentEventCommand(
        100L,
        10L,
        component,
        "COMPLETED",
        occurredOn,
        5L,
        "SCORING_INTEGRATION",
        key,
        key,
        null,
        value,
        resultCode,
        capacity == null ? null : capacity[0],
        capacity == null ? null : capacity[1],
        capacity == null ? null : capacity[2],
        null);
  }

  private void publish(
      final CreditOriginationScoreComponent component, final String status, final String key) {
    assertTrue(eventService.recordScoreComponentEvent(component(component, status, key, 10L)));
  }

  private boolean record(final CreditOriginationStageCode stage, final String key) {
    return eventService.recordStageEvent(command(stage, key, 10L, COMPLETED_ON));
  }

  private static CreditOriginationStageEventCommand command(
      final CreditOriginationStageCode stage,
      final String key,
      final Long clientId,
      final OffsetDateTime occurredOn) {
    return new CreditOriginationStageEventCommand(
        100L,
        clientId,
        stage,
        "COMPLETED",
        occurredOn,
        5L,
        "TEST_WORKFLOW",
        stage.name(),
        key,
        null);
  }

  private static CreditOriginationScoreComponentEventCommand component(
      final CreditOriginationScoreComponent component,
      final String status,
      final String key,
      final Long clientId) {
    return new CreditOriginationScoreComponentEventCommand(
        100L, clientId, component, status, EVIDENCE_ON, 5L, "SCORING_INTEGRATION", key, key, null);
  }

  private static CreditOriginationScoreComponentEventCommand componentAt(
      final CreditOriginationScoreComponent component,
      final String status,
      final String key,
      final OffsetDateTime occurredOn) {
    return new CreditOriginationScoreComponentEventCommand(
        100L, 10L, component, status, occurredOn, 5L, "SCORING_INTEGRATION", key, key, null);
  }

  private static void await(final CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static int eventCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM m_credit_origination_stage_event", Integer.class);
  }

  private static int stageEventCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM m_credit_origination_stage_event WHERE component_code IS NULL",
        Integer.class);
  }

  private long completedCount(final CreditOriginationBoardData board) {
    return board.stages().stream().filter(s -> "COMPLETED".equals(s.status())).count();
  }
}
