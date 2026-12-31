/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ApplicationSync;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.PendingItem;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ReportingPeriod;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.StageState;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Entry;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Source;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.BureauConsultation;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.C0441Evidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ComponentEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.OfferEvent;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.junit.jupiter.api.Test;

class CreditCommercialPortfolioProjectorTest {

  private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 1, 20);
  private static final ReportingPeriod JANUARY =
      new ReportingPeriod(LocalDate.of(2026, 1, 1), BUSINESS_DATE);
  private static final Instant NOW = CreditOriginationCrmFixtures.NOW;

  @Test
  void eightStagesReuseTheOriginationPhasesWithoutRecovery() {
    assertEquals(8, CreditCommercialPortfolioStage.COUNT);
    assertEquals(
        Arrays.stream(CreditOriginationStageCode.values())
            .filter(code -> code != CreditOriginationStageCode.RECOVERY)
            .toList(),
        Arrays.stream(CreditCommercialPortfolioStage.values())
            .map(CreditCommercialPortfolioStage::origination)
            .toList());
    assertNull(CreditCommercialPortfolioStage.of(CreditOriginationStageCode.RECOVERY));
    assertEquals(
        List.of(1, 2, 3, 4, 5, 6, 7, 8),
        Arrays.stream(CreditCommercialPortfolioStage.values())
            .map(CreditCommercialPortfolioStage::order)
            .toList());
    assertThrows(
        IllegalArgumentException.class, () -> CreditCommercialPortfolioStage.parse("RECOVERY"));
    assertEquals(
        CreditCommercialPortfolioStage.APPROVAL,
        CreditCommercialPortfolioStage.parse(" approval "));
    assertNull(CreditCommercialPortfolioStage.parse(" "));
  }

  @Test
  void stagesCarryTheirTwentyStatusesAndResponsibleDepartments() {
    final Map<CreditCommercialPortfolioStage, List<String>> statuses =
        new EnumMap<>(CreditCommercialPortfolioStage.class);
    final Map<CreditCommercialPortfolioStage, String> departments =
        new EnumMap<>(CreditCommercialPortfolioStage.class);
    for (CreditCommercialPortfolioStage stage : CreditCommercialPortfolioStage.values()) {
      statuses.put(stage, stage.sourceStatuses());
      departments.put(stage, stage.department());
    }

    assertEquals(
        List.of("NEW", "DATA_CAPTURED", "IDENTIFICATION_AND_TAX_DOCUMENTS"),
        statuses.get(CreditCommercialPortfolioStage.ONBOARDING));
    assertEquals(
        List.of("UNDER_VERIFICATION", "VERIFIED"),
        statuses.get(CreditCommercialPortfolioStage.COMPLIANCE));
    assertEquals(
        List.of("BUREAU_CONSULTED", "SCORE_EVALUATION"),
        statuses.get(CreditCommercialPortfolioStage.PARAMETRIC_SCORE));
    assertEquals(
        List.of("ACTION_REQUIRED"), statuses.get(CreditCommercialPortfolioStage.FILE_INTEGRATION));
    assertEquals(
        List.of("HUMAN_REVIEW", "COMPLIANCE_REVIEW"),
        statuses.get(CreditCommercialPortfolioStage.CREDIT_ANALYSIS));
    assertEquals(
        List.of("COMMITTEE_DECISION"), statuses.get(CreditCommercialPortfolioStage.APPROVAL));
    assertEquals(
        List.of("PROPOSAL", "CONFIRMATION"),
        statuses.get(CreditCommercialPortfolioStage.LEGAL_INSTRUMENTATION));
    assertEquals(List.of("WON"), statuses.get(CreditCommercialPortfolioStage.DISBURSEMENT));

    assertEquals(
        List.of(
            "COMMERCIAL_EXECUTIVE",
            "COMPLIANCE",
            "CREDIT_ORIGINATION",
            "COMMERCIAL_EXECUTIVE",
            "CREDIT_AML",
            "COMMITTEE",
            "LEGAL",
            "OPERATIONS"),
        List.copyOf(departments.values()));
    assertEquals(
        "CREDIT", CreditCommercialPortfolioStage.CREDIT_ANALYSIS.department("HUMAN_REVIEW"));
    assertEquals(
        "AML", CreditCommercialPortfolioStage.CREDIT_ANALYSIS.department("COMPLIANCE_REVIEW"));
    assertEquals("CREDIT_AML", CreditCommercialPortfolioStage.CREDIT_ANALYSIS.department(null));
    assertEquals("LEGAL", CreditCommercialPortfolioStage.LEGAL_INSTRUMENTATION.department("X"));
  }

  /** Acceptance 1: each Twenty status appears in its corresponding board stage. */
  @Test
  void everyTwentyStatusLandsInItsCommercialStage() {
    final Map<PipelineStatus, String> expected = new EnumMap<>(PipelineStatus.class);
    expected.put(PipelineStatus.NEW, "ONBOARDING");
    expected.put(PipelineStatus.DATA_CAPTURED, "ONBOARDING");
    expected.put(PipelineStatus.IDENTIFICATION_AND_TAX_DOCUMENTS, "ONBOARDING");
    expected.put(PipelineStatus.UNDER_VERIFICATION, "COMPLIANCE");
    expected.put(PipelineStatus.VERIFIED, "PARAMETRIC_SCORE");
    expected.put(PipelineStatus.BUREAU_CONSULTED, "PARAMETRIC_SCORE");
    expected.put(PipelineStatus.SCORE_EVALUATION, "PARAMETRIC_SCORE");
    expected.put(PipelineStatus.ACTION_REQUIRED, "FILE_INTEGRATION");
    expected.put(PipelineStatus.HUMAN_REVIEW, "CREDIT_ANALYSIS");
    expected.put(PipelineStatus.COMPLIANCE_REVIEW, "CREDIT_ANALYSIS");
    expected.put(PipelineStatus.COMMITTEE_DECISION, "APPROVAL");
    expected.put(PipelineStatus.PROPOSAL, "LEGAL_INSTRUMENTATION");
    expected.put(PipelineStatus.CONFIRMATION, "LEGAL_INSTRUMENTATION");
    expected.put(PipelineStatus.WON, "DISBURSEMENT");

    expected.forEach(
        (status, stage) -> {
          final Application application =
              project(CreditOriginationCrmFixtures.prospect("SOL-" + status, status).build())
                  .application();
          assertEquals(stage, application.currentStage(), status.name());
          assertEquals(
              CreditCommercialPortfolioStage.valueOf(stage).order(),
              application.currentStageOrder(),
              status.name());
          assertEquals(status.name(), application.crmStatus());
          assertEquals(
              application.currentStageOrder() - 1, application.progress().completedStages());
        });
    // A CRM WON is not a disbursement until Fineract confirms it.
    final Entry won =
        project(CreditOriginationCrmFixtures.prospect("W", PipelineStatus.WON).build());
    assertFalse(won.completed());
    assertEquals("CURRENT", won.application().stageStatus());
    assertEquals("OPERATIONS", won.application().responsibleDepartment());
    assertEquals(
        "AML",
        project(
                CreditOriginationCrmFixtures.prospect("A", PipelineStatus.COMPLIANCE_REVIEW)
                    .build())
            .application()
            .responsibleDepartment());
  }

  @Test
  void lostApplicationsLeaveThePortfolio() {
    assertNull(project(CreditOriginationCrmFixtures.prospect("L", PipelineStatus.LOST).build()));
  }

  /** Acceptance 2: seven days without action is orange. */
  @Test
  void sevenInactiveDaysAreOrange() {
    final Application application =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-7", PipelineStatus.UNDER_VERIFICATION)
                    .lastAction(
                        CreditOriginationStageCode.COMPLIANCE, NOW.minus(Duration.ofDays(7)))
                    .build())
            .application();

    assertEquals(7L, application.aging().daysSinceLastAction());
    assertEquals("ORANGE", application.aging().trafficLight());
    assertEquals("STALLED", application.aging().status());
    assertEquals("TWENTY_CRM_TIMELINE", application.aging().lastActionSource());
  }

  @Test
  void agingBoundariesFollowTheLastRecordedAction() {
    final Map<Integer, String> expected =
        Map.of(
            0, "NONE", 1, "YELLOW", 5, "YELLOW", 6, "ORANGE", 10, "ORANGE", 11, "RED", 40, "RED");
    expected.forEach(
        (days, light) -> {
          final Application application =
              project(
                      CreditOriginationCrmFixtures.prospect("SOL-" + days, PipelineStatus.NEW)
                          .lastAction(
                              CreditOriginationStageCode.ONBOARDING,
                              NOW.minus(Duration.ofDays(days)))
                          .build())
                  .application();
          assertEquals(light, application.aging().trafficLight(), days + " days");
          assertEquals((long) days, application.aging().daysSinceLastAction());
        });
    final Application none =
        project(CreditOriginationCrmFixtures.prospect("SOL-X", PipelineStatus.NEW).build())
            .application();
    assertEquals("UNKNOWN", none.aging().trafficLight());
    assertNull(none.aging().daysSinceLastAction());
  }

  @Test
  void crmProspectReferencesItsOwnBoardAndNoInferredMifosIds() {
    final Application application =
        project(CreditOriginationCrmFixtures.prospect("SOL-26-1", PipelineStatus.NEW).build())
            .application();

    assertEquals("SOL-26-1", application.applicationId());
    // Too short to be masked without showing most of it, so it is left out.
    assertNull(application.application().maskedIdHash());
    assertNull(application.references().clientId());
    assertNull(application.references().loanId());
    assertNull(application.references().prospectId());
    assertEquals("CRM_PROSPECT", application.board().type());
    assertEquals("SOL-26-1", application.board().key());
    assertEquals(
        "/v2/credit-applications/prospects/SOL-26-1/origination-board", application.board().path());
    assertEquals("Carlos Ramirez", application.crmResponsibleOfficer());
    assertNull(application.executive());
    assertEquals("AVAILABLE", application.crmSync().status());
    assertEquals(8, application.progress().totalStages());
    assertEquals(
        List.of(
            "ONBOARDING",
            "COMPLIANCE",
            "PARAMETRIC_SCORE",
            "FILE_INTEGRATION",
            "CREDIT_ANALYSIS",
            "APPROVAL",
            "LEGAL_INSTRUMENTATION",
            "DISBURSEMENT"),
        application.progress().stages().stream().map(StageState::code).toList());
  }

  @Test
  void pendingItemsAreTheRecordedReasonAndTheScoringRequirements() {
    final Application fileIntegration =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-F", PipelineStatus.ACTION_REQUIRED)
                    .lastAction(
                        CreditOriginationStageCode.FILE_INTEGRATION, NOW.minus(Duration.ofDays(2)))
                    .build())
            .application();
    final PendingItem reason = fileIntegration.pendingItems().getFirst();
    assertEquals(1, fileIntegration.pendingItems().size());
    assertEquals("FILE_INTEGRATION", reason.stage());
    assertEquals("ACTION_REQUIRED", reason.code());
    assertEquals("Timeline action", reason.reason());
    assertEquals("TWENTY_CRM_TIMELINE", reason.source());
    assertEquals("Carlos Ramirez", fileIntegration.responsibleUser());

    final Application scoring =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-S", PipelineStatus.BUREAU_CONSULTED)
                    .build())
            .application();
    assertEquals(
        List.of(
            "IDENTITY", "BANK_STATEMENTS", "CREDIT_BUREAU", "PAYMENT_CAPACITY", "SYNTAGE", "SAT"),
        scoring.pendingItems().stream().map(PendingItem::code).toList());
    assertEquals("UNAVAILABLE", scoring.pendingItems().getFirst().status());
    assertEquals("FILTERS_PENDING", scoring.score().state());
    assertNull(scoring.score().finalScore());
  }

  @Test
  void pausedApplicationsShowTheRecordedOfferWithoutActingOnIt() {
    final Instant at = NOW.minus(Duration.ofDays(3));
    final Map<CreditOriginationScoreComponent, ComponentEvidence> evidence =
        new EnumMap<>(CreditOriginationCrmFixtures.perfectScore(at));
    evidence.put(
        CreditOriginationScoreComponent.PAYMENT_CAPACITY,
        CreditOriginationCrmFixtures.capacity(at, "37", "1000", "300"));
    final Entry entry =
        project(
            CreditOriginationCrmFixtures.prospect("SOL-P", PipelineStatus.SCORE_EVALUATION)
                .components(evidence)
                .offer(new OfferEvent(at, "TERM_DEPOSIT", "offer-1", "Ana Officer"))
                .build());

    assertTrue(entry.paused());
    assertEquals("PAUSED", entry.application().stageStatus());
    assertTrue(entry.application().score().progressionPaused());
    assertEquals(
        CreditParametricScoreEvaluator.PAUSE_REASON, entry.application().score().pauseReason());
    assertNotNull(entry.application().score().depositOfferEvent());
    assertEquals("TERM_DEPOSIT", entry.application().score().depositOfferEvent().offerType());
    assertEquals("offer-1", entry.application().score().depositOfferEvent().sourceReference());
  }

  @Test
  void finalizedScoreOutcomeIsReusedNotRecalculated() {
    final Instant at = NOW.minus(Duration.ofDays(1));
    final Entry entry =
        project(
            CreditOriginationCrmFixtures.prospect("SOL-100", PipelineStatus.SCORE_EVALUATION)
                .components(CreditOriginationCrmFixtures.perfectScore(at))
                .build());

    assertEquals(100, entry.application().score().finalScore());
    assertEquals("PRE_APPROVED", entry.application().score().outcome());
    assertEquals("PRE_APPROVED", entry.scoreOutcome());
  }

  @Test
  void fineractDisbursementCompletesAndOnlyCountsInsideThePeriod() {
    final Instant entered = Instant.parse("2026-01-02T10:00:00Z");
    final Snapshot snapshot =
        CreditOriginationCrmFixtures.prospect("SOL-D", PipelineStatus.WON)
            .lastAction(CreditOriginationStageCode.ONBOARDING, entered)
            .build();

    final Entry inside = project(snapshot, LocalDate.of(2026, 1, 11));
    assertTrue(inside.completed());
    assertEquals("DISBURSEMENT", inside.application().currentStage());
    assertEquals("COMPLETED", inside.application().stageStatus());
    assertEquals("NOT_APPLICABLE", inside.application().aging().trafficLight());
    assertEquals(9L, inside.cycleDays());
    assertEquals(9L, inside.application().aging().daysInOrigination());
    assertEquals(9, inside.reached());
    assertTrue(inside.application().pendingItems().isEmpty());

    assertNull(project(snapshot, LocalDate.of(2025, 12, 31)));
    assertNull(project(snapshot, BUSINESS_DATE.plusDays(1)));
  }

  @Test
  void actionRequiredIsRecordedOnlyWhenTheTimelineShowsIt() {
    assertTrue(
        project(CreditOriginationCrmFixtures.prospect("A", PipelineStatus.ACTION_REQUIRED).build())
            .actionRequired());
    assertFalse(
        project(CreditOriginationCrmFixtures.prospect("B", PipelineStatus.HUMAN_REVIEW).build())
            .actionRequired());
    assertTrue(
        project(
                CreditOriginationCrmFixtures.prospect("C", PipelineStatus.HUMAN_REVIEW)
                    .lastAction(
                        CreditOriginationStageCode.FILE_INTEGRATION, NOW.minus(Duration.ofDays(4)))
                    .build())
            .actionRequired());
  }

  @Test
  void originationStartPrefersTheCrmOnboardingEntry() {
    final Instant entered = NOW.minus(Duration.ofDays(12));
    final Application application =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-O", PipelineStatus.UNDER_VERIFICATION)
                    .lastAction(CreditOriginationStageCode.ONBOARDING, entered)
                    .build())
            .application();

    assertEquals(12L, application.aging().daysInOrigination());
    assertEquals(entered, application.aging().originationStartedOn().toInstant());
  }

  @Test
  void theRawIdHashNeverLeavesTheProjection() {
    final String idHash = "3f9c5b0d93f24a6886d0c1f7be2a4d5390ab16ce7788d3f04b5c6e1da2f0b521";
    final Application application =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-H", PipelineStatus.NEW)
                    .idHash(idHash)
                    .build())
            .application();

    assertEquals("3f9c\u2026b521", application.application().maskedIdHash());
    assertFalse(application.toString().contains(idHash));
  }

  @Test
  void aRowLeavesOutWhoAuthorizedTheBureauQueryAndItsReference() {
    final Instant submittedAt = NOW.minus(Duration.ofDays(5));
    final Application application =
        project(
                CreditOriginationCrmFixtures.prospect("SOL-R", PipelineStatus.SCORE_EVALUATION)
                    .application(
                        new ApplicationEvidence(
                            CreditApplicationType.RENEWAL,
                            submittedAt,
                            CreditClass.COMMERCIAL,
                            true,
                            new CreditOriginationProjectionReader.PreviousLoan(null, "CR-1"),
                            new BureauConsultation(
                                submittedAt.plusSeconds(60),
                                "SOL-R",
                                "bureau-ref-1",
                                "Maria Lopez",
                                submittedAt.plusSeconds(30)),
                            List.of(),
                            null,
                            null))
                    .build())
            .application();

    final var rule = application.regulatory().updatedBureau();
    assertEquals(UpdatedBureauStatus.SATISFIED, rule.status());
    assertEquals(submittedAt.plusSeconds(60), rule.consultedOn().toInstant());
    assertNull(rule.blocks());
    assertNull(application.regulatory().microcredit());
    assertFalse(application.toString().contains("Maria Lopez"));
    assertFalse(application.toString().contains("bureau-ref-1"));
    assertEquals("RENEWAL", application.application().type());
  }

  /** The recorded disbursement decides, on the exact day the rule starts. */
  @Test
  void c0441StartsOnTheFirstDayOf2028() {
    assertEquals("BEFORE_EFFECTIVE_DATE", legalEntityDisbursedOn(LocalDate.of(2027, 12, 31)));
    assertNull(legalEntityDisbursedOn(LocalDate.of(2028, 1, 1)));
  }

  private static String legalEntityDisbursedOn(final LocalDate disbursedOn) {
    final CrmProjection crm =
        CreditOriginationCrmProjectionService.translate(
            CreditOriginationCrmFixtures.prospect("SOL-28", PipelineStatus.WON)
                .profile(CreditCustomerProfile.LEGAL_ENTITY)
                .application(
                    new ApplicationEvidence(
                        CreditApplicationType.RENEWAL,
                        null,
                        CreditClass.COMMERCIAL,
                        false,
                        null,
                        null,
                        null,
                        null,
                        new C0441Evidence(null, true)))
                .build());
    return CreditCommercialPortfolioProjector.project(
            board(crm),
            source(crm, disbursedOn, null),
            new ReportingPeriod(LocalDate.of(2027, 12, 1), LocalDate.of(2028, 1, 31)),
            LocalDate.of(2028, 1, 31))
        .application()
        .regulatory()
        .c0441()
        .reason();
  }

  static Entry project(final Snapshot snapshot) {
    return project(snapshot, null);
  }

  static Entry project(final Snapshot snapshot, final LocalDate disbursedOn) {
    final CrmProjection crm = CreditOriginationCrmProjectionService.translate(snapshot);
    return CreditCommercialPortfolioProjector.project(
        board(crm), source(crm, disbursedOn, null), JANUARY, BUSINESS_DATE);
  }

  static CreditOriginationBoardData board(final CrmProjection crm) {
    return CreditOriginationBoardAssembler.assemble(
        CreditOriginationStageDerivation.prospectContext(crm, crm.snapshot().officeId(), null),
        CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
        new EventHistory(),
        crm,
        null,
        BUSINESS_DATE);
  }

  private static LoanLifecycle loan(final LocalDate disbursedOn) {
    return new LoanLifecycle(
        1L,
        2L,
        1L,
        1L,
        LoanStatus.ACTIVE,
        "MXN",
        null,
        null,
        null,
        disbursedOn,
        null,
        null,
        null,
        ClientStatus.ACTIVE,
        null,
        null,
        null,
        null,
        null,
        false,
        null);
  }

  static Source source(
      final CrmProjection crm, final LocalDate disbursedOn, final Executive executive) {
    return new Source(
        disbursedOn == null ? null : loan(disbursedOn),
        null,
        null,
        "Head Office",
        "Simple credit",
        executive,
        crm,
        new ApplicationSync("AVAILABLE", null));
  }
}
