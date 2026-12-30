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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationAgingData;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.ApplicationContext;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.Origin;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class CreditOriginationBoardAssemblerTest {

  private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 1, 20);

  @Test
  void returnsAllNineStagesInBusinessOrderForANewApplication() {
    final CreditOriginationBoardData board = assemble(null, Map.of(), new EventHistory());

    assertEquals(9, board.stages().size());
    assertEquals(
        java.util.Arrays.stream(CreditOriginationStageCode.values()).map(Enum::name).toList(),
        board.stages().stream().map(stage -> stage.code()).toList());
    assertEquals("ONBOARDING", board.currentStage());
    assertEquals("CURRENT", board.stages().getFirst().status());
    assertEquals(8, board.stages().stream().filter(s -> "PENDING".equals(s.status())).count());
    assertEquals("UNKNOWN", board.currentStageAging().status());
  }

  @Test
  void partialWorkflowHasOneCurrentAndPreservesNonlinearCompletion() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        new EnumMap<>(CreditOriginationStageCode.class);
    evidence.put(CreditOriginationStageCode.ONBOARDING, completed("2026-01-01T00:00:00Z"));
    evidence.put(CreditOriginationStageCode.COMPLIANCE, completed("2026-01-02T00:00:00Z"));
    evidence.put(CreditOriginationStageCode.CREDIT_ANALYSIS, completed("2026-01-04T00:00:00Z"));

    final CreditOriginationBoardData board = assemble(null, evidence, new EventHistory());

    assertEquals("PARAMETRIC_SCORE", board.currentStage());
    assertEquals("CURRENT", board.stages().get(2).status());
    assertEquals("COMPLETED", board.stages().get(4).status());
    assertEquals(1, board.stages().stream().filter(s -> "CURRENT".equals(s.status())).count());
    // A phase completed ahead of its prerequisites has no established entry moment.
    assertNull(board.stages().get(4).enteredOn());
    assertEquals(OffsetDateTime.parse("2026-01-02T00:00:00Z"), board.stages().get(2).enteredOn());
  }

  @Test
  void rejectedStageIsPreservedAndStopsProgressionWithoutACurrentMarker() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.CREDIT_ANALYSIS);
    evidence.put(
        CreditOriginationStageCode.APPROVAL, new StageEvidence(false, null, "REJECTED", null));

    final CreditOriginationBoardData board = assemble(null, evidence, new EventHistory());

    assertEquals("REJECTED", board.stages().get(5).status());
    assertEquals("APPROVAL", board.currentStage());
    assertEquals(0, board.stages().stream().filter(s -> "CURRENT".equals(s.status())).count());
    assertEquals("NOT_APPLICABLE", board.currentStageAging().status());
  }

  @Test
  void fullyCompletedWorkflowHasNoCurrentAndKeepsCompletionTimestamps() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.RECOVERY);

    final CreditOriginationBoardData board = assemble(null, evidence, new EventHistory());

    assertNull(board.currentStage());
    assertNull(board.currentStageAging());
    assertEquals(9, board.stages().stream().filter(s -> "COMPLETED".equals(s.status())).count());
    assertEquals(
        OffsetDateTime.parse("2026-01-01T00:00:00Z"), board.stages().getFirst().completedOn());
  }

  @ParameterizedTest
  @CsvSource({
    "2026-01-20T08:00:00Z, 0, ON_TIME, NONE",
    "2026-01-19T23:59:59Z, 1, ON_TIME, YELLOW",
    "2026-01-15T00:00:00Z, 5, ON_TIME, YELLOW",
    "2026-01-14T23:59:59Z, 6, STALLED, ORANGE",
    "2026-01-10T00:00:00Z, 10, STALLED, ORANGE",
    "2026-01-09T23:59:59Z, 11, STALLED, RED"
  })
  void agingFollowsTheTrafficLightSinceTheLastRecordedAction(
      final String completedOn, final long days, final String status, final String light) {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.ONBOARDING);
    evidence.put(CreditOriginationStageCode.COMPLIANCE, completed(completedOn));

    final CreditOriginationAgingData aging =
        assemble(null, evidence, new EventHistory()).currentStageAging();

    assertEquals("PARAMETRIC_SCORE", aging.stage());
    assertEquals(days, aging.daysSinceLastAction());
    assertEquals(OffsetDateTime.parse(completedOn), aging.lastActionOn());
    assertEquals(status, aging.status());
    assertEquals(light, aging.trafficLight());
    assertEquals(days, aging.daysInStage());
    assertEquals("PRIOR_STAGE_COMPLETION", aging.enteredOnSource());
    assertEquals(5, aging.thresholdDays());
    assertEquals(10, aging.inactiveThresholdDays());
    assertEquals("CALENDAR_DAYS", aging.unit());
  }

  @Test
  void aRecentActionKeepsAnOldStageOnTime() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.COMPLIANCE);
    final EventHistory history = new EventHistory();
    history.accept(event("PARAMETRIC_SCORE", "SYNTAGE", "IN_PROGRESS", "2026-01-18T10:05:00Z"));

    final CreditOriginationAgingData aging = assemble(null, evidence, history).currentStageAging();

    // Entered 19 days ago, but the last recorded action was two days ago.
    assertEquals(19L, aging.daysInStage());
    assertEquals(2L, aging.daysSinceLastAction());
    assertEquals("YELLOW", aging.trafficLight());
    assertEquals("ON_TIME", aging.status());
    assertEquals("m_credit_origination_stage_event", aging.lastActionSource());
  }

  @Test
  void loanSubmissionAndCrmTimelineCountAsActions() {
    final ApplicationContext submitted =
        new ApplicationContext(
            11L,
            22L,
            null,
            null,
            1L,
            2L,
            null,
            null,
            null,
            null,
            null,
            null,
            OffsetDateTime.parse("2026-01-17T00:00:00Z"),
            Origin.UNKNOWN);
    final CreditOriginationAgingData fromSubmission =
        CreditOriginationBoardAssembler.assemble(
                submitted, Map.of(), new EventHistory(), BUSINESS_DATE)
            .currentStageAging();
    assertEquals(3L, fromSubmission.daysSinceLastAction());
    assertEquals("m_loan.submittedon_date", fromSubmission.lastActionSource());

    final CrmProjection crm =
        CreditOriginationCrmProjectionService.translate(
            CreditOriginationCrmFixtures.prospect("SOL-1", PipelineStatus.DATA_CAPTURED)
                .lastAction(
                    CreditOriginationStageCode.ONBOARDING, Instant.parse("2026-01-19T09:00:00Z"))
                .build());
    final CreditOriginationAgingData fromCrm =
        CreditOriginationBoardAssembler.assemble(
                submitted,
                CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
                new EventHistory(),
                crm,
                null,
                BUSINESS_DATE)
            .currentStageAging();
    assertEquals(1L, fromCrm.daysSinceLastAction());
    assertEquals("TWENTY_CRM_TIMELINE", fromCrm.lastActionSource());
  }

  @Test
  void aFutureLastActionIsUnknownRatherThanOnTime() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.ONBOARDING);
    evidence.put(CreditOriginationStageCode.COMPLIANCE, completed("2026-01-22T00:00:00Z"));

    final CreditOriginationAgingData aging =
        assemble(null, evidence, new EventHistory()).currentStageAging();

    assertEquals("UNKNOWN", aging.status());
    assertEquals("UNKNOWN", aging.trafficLight());
    assertNull(aging.daysSinceLastAction());
  }

  @Test
  void missingOrFutureEntryEvidenceStaysUnknownInsteadOfOnTime() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> withoutTimestamp =
        new EnumMap<>(CreditOriginationStageCode.class);
    withoutTimestamp.put(
        CreditOriginationStageCode.ONBOARDING, new StageEvidence(true, null, "COMPLETED", null));
    final CreditOriginationAgingData missing =
        assemble(null, withoutTimestamp, new EventHistory()).currentStageAging();

    final CreditOriginationAgingData future =
        assemble(OffsetDateTime.parse("2026-02-01T00:00:00Z"), Map.of(), new EventHistory())
            .currentStageAging();

    assertEquals("UNKNOWN", missing.status());
    assertNull(missing.enteredOn());
    assertNull(missing.daysInStage());
    assertEquals("UNKNOWN", future.status());
    assertNull(future.daysInStage());
  }

  @Test
  void onboardingIsEnteredAtTheEarliestRegistrationEvidence() {
    final EventHistory history = new EventHistory();
    history.accept(event("ONBOARDING", null, "IN_PROGRESS", "2026-01-11T09:00:00Z"));
    history.accept(event("ONBOARDING", null, "IN_PROGRESS", "2026-01-09T09:00:00Z"));

    final CreditOriginationAgingData aging =
        assemble(OffsetDateTime.parse("2026-01-10T00:00:00Z"), Map.of(), history)
            .currentStageAging();

    assertEquals(OffsetDateTime.parse("2026-01-09T09:00:00Z"), aging.enteredOn());
    assertEquals("m_credit_origination_stage_event", aging.enteredOnSource());
    assertEquals(11L, aging.daysInStage());
  }

  @Test
  void repeatedEventsKeepTheEntryAndAReopenedPhaseIsReEntered() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        completedThrough(CreditOriginationStageCode.COMPLIANCE);
    final EventHistory repeated = new EventHistory();
    // Newest first, as the SQL orders them.
    repeated.accept(event("PARAMETRIC_SCORE", null, "IN_PROGRESS", "2026-01-15T00:00:00Z"));
    repeated.accept(event("PARAMETRIC_SCORE", null, "IN_PROGRESS", "2026-01-12T00:00:00Z"));
    final EventHistory reopened = new EventHistory();
    reopened.accept(event("PARAMETRIC_SCORE", null, "IN_PROGRESS", "2026-01-16T00:00:00Z"));
    reopened.accept(event("PARAMETRIC_SCORE", null, "IN_PROGRESS", "2026-01-14T00:00:00Z"));
    reopened.accept(event("PARAMETRIC_SCORE", null, "COMPLETED", "2026-01-05T00:00:00Z"));

    final CreditOriginationAgingData repeatedAging =
        assemble(null, withLatest(evidence, repeated), repeated).currentStageAging();
    final CreditOriginationAgingData reopenedAging =
        assemble(null, withLatest(evidence, reopened), reopened).currentStageAging();

    assertEquals(OffsetDateTime.parse("2026-01-01T00:00:00Z"), repeatedAging.enteredOn());
    assertEquals(19L, repeatedAging.daysInStage());
    assertEquals(OffsetDateTime.parse("2026-01-14T00:00:00Z"), reopenedAging.enteredOn());
    assertEquals("STAGE_REOPENED", reopenedAging.enteredOnSource());
    assertEquals(6L, reopenedAging.daysInStage());
  }

  @Test
  void recoveryIsServicingAndNeverClassifiedAsStalled() {
    final CreditOriginationAgingData aging =
        assemble(
                null, completedThrough(CreditOriginationStageCode.DISBURSEMENT), new EventHistory())
            .currentStageAging();

    assertEquals("RECOVERY", aging.stage());
    assertEquals(19L, aging.daysInStage());
    assertEquals("NOT_APPLICABLE", aging.status());
  }

  @Test
  void scoringPhaseListsAllComponentsAndOnlyMandatoryOnesArePending() {
    final EventHistory history = new EventHistory();
    history.accept(scored("SAT", "2026-01-03T00:00:00Z", opinion("POSITIVE")));
    history.accept(event("PARAMETRIC_SCORE", "CREDIT_BUREAU", "FAILED", "2026-01-03T00:00:00Z"));
    history.accept(scored("CREDIT_BUREAU", "2026-01-02T00:00:00Z", value("1")));
    // Component evidence never leaks into stage-level evidence.
    history.accept(event("ONBOARDING", "SAT", "COMPLETED", "2026-01-02T00:00:00Z"));

    final CreditOriginationStageData scoring =
        assemble(null, Map.of(), history, CreditCustomerProfile.NATURAL_PERSON).stages().get(2);

    assertNull(history.latest(CreditOriginationStageCode.PARAMETRIC_SCORE));
    assertNull(history.latest(CreditOriginationStageCode.ONBOARDING));
    assertEquals(
        List.of("IDENTITY", "BANK_STATEMENTS", "CREDIT_BUREAU", "PAYMENT_CAPACITY", "SYNTAGE"),
        scoring.pendingRequirements());
    assertEquals(
        List.of(
            "IDENTITY",
            "BANK_STATEMENTS",
            "LEGAL_DOCUMENTATION",
            "CREDIT_BUREAU",
            "PAYMENT_CAPACITY",
            "SYNTAGE",
            "SAT",
            "RUG",
            "RPC"),
        scoring.scoreComponents().stream().map(c -> c.code()).toList());
    assertEquals(
        List.of(
            "UNAVAILABLE",
            "UNAVAILABLE",
            "UNAVAILABLE",
            "FAILED",
            "UNAVAILABLE",
            "UNAVAILABLE",
            "COMPLETED",
            "UNAVAILABLE",
            "UNAVAILABLE"),
        scoring.scoreComponents().stream().map(c -> c.status()).toList());
    assertEquals(
        List.of(true, true, false, true, true, true, true, false, false),
        scoring.scoreComponents().stream().map(c -> c.required()).toList());
    assertEquals(
        List.of(
            "PENDING",
            "PENDING",
            "NOT_APPLICABLE",
            "FAILED",
            "PENDING",
            "PENDING",
            "COMPLETED",
            "PENDING",
            "PENDING"),
        scoring.scoreComponents().stream().map(c -> c.evaluation()).toList());
    final CreditOriginationScoreComponentData sat = scoring.scoreComponents().get(6);
    assertEquals("sat-ref", sat.evidenceReference());
    assertEquals("POSITIVE", sat.resultCode());
    assertEquals(5, sat.maxPoints());
    assertEquals("BLOCK", sat.kind());
    // Points stay hidden while mandatory filters are unsatisfied.
    assertNull(sat.points());
    assertNull(assemble(null, Map.of(), history).stages().get(3).scoreComponents());
  }

  @Test
  void aFinalizedScoreIsExposedWithItsOutcomeButStageCompletionStaysExplicit() {
    final CreditOriginationBoardData board =
        assemble(
            null,
            completedThrough(CreditOriginationStageCode.COMPLIANCE),
            perfectHistory(),
            CreditCustomerProfile.NATURAL_PERSON);

    final var score = board.parametricScore();
    assertEquals("FINALIZED", score.state());
    assertEquals(Integer.valueOf(100), score.finalScore());
    assertEquals("PRE_APPROVED", score.outcome());
    assertEquals(4, score.evaluatedBlocks());
    assertEquals(2, score.requiredFilters());
    assertEquals("NATURAL_PERSON", score.customerProfile());
    assertEquals(List.of(), score.pendingRequirements());
    // A pre-approved score does not complete the phase, approve or disburse anything.
    assertEquals("CURRENT", board.stages().get(2).status());
    assertEquals("PARAMETRIC_SCORE", board.currentStage());
    assertEquals(
        List.of(40, 40, 15, 5),
        board.stages().get(2).scoreComponents().stream()
            .filter(c -> "BLOCK".equals(c.kind()))
            .map(CreditOriginationScoreComponentData::points)
            .toList());
  }

  @Test
  void pausedPaymentCapacityPausesTheScoringStageAndExposesTheOffer() {
    final EventHistory history = new EventHistory();
    history.accept(
        new EventRow(
            "PARAMETRIC_SCORE",
            null,
            "PAUSED",
            OffsetDateTime.parse("2026-01-19T00:00:00Z"),
            OffsetDateTime.parse("2026-01-19T00:00:00Z"),
            5L,
            "reviewer",
            "ORCHESTRATOR",
            "offer-7",
            null));
    history.accept(
        scored(
            "PAYMENT_CAPACITY",
            "2026-01-18T00:00:00Z",
            new Measurement(
                null,
                null,
                new BigDecimal("37"),
                new BigDecimal("1000"),
                new BigDecimal("300"),
                null)));

    final CreditOriginationBoardData board =
        assemble(
            null,
            completedThrough(CreditOriginationStageCode.COMPLIANCE),
            history,
            CreditCustomerProfile.NATURAL_PERSON);

    assertEquals("PAUSED", board.stages().get(2).status());
    assertTrue(board.parametricScore().progressionPaused());
    assertEquals("PAUSED", board.parametricScore().state());
    assertEquals(
        "COMMITMENTS_AT_OR_ABOVE_30_PERCENT_OF_INCOME", board.parametricScore().pauseReason());
    assertEquals("offer-7", board.parametricScore().depositOfferEvent().sourceReference());
    assertEquals("reviewer", board.parametricScore().depositOfferEvent().actorName());
    // A pause is not an inactive outcome: the application keeps aging.
    assertEquals("ON_TIME", board.currentStageAging().status());
  }

  @Test
  void crmOverlayIsAuthoritativeUntilLegalInstrumentation() {
    final EnumMap<CreditOriginationStageCode, StageEvidence> fineract =
        completedThrough(CreditOriginationStageCode.DISBURSEMENT);
    final CrmProjection crm =
        CreditOriginationCrmProjectionService.translate(
            CreditOriginationCrmFixtures.prospect("SOL-9", PipelineStatus.WON).build());

    final Map<CreditOriginationStageCode, StageEvidence> merged =
        CreditOriginationBoardAssembler.withCrmStages(fineract, crm);

    // Fineract's confirmed disbursement wins over a CRM WON awaiting confirmation.
    assertTrue(merged.get(CreditOriginationStageCode.DISBURSEMENT).completed());
    assertEquals(
        "TWENTY_CRM_TIMELINE", merged.get(CreditOriginationStageCode.APPROVAL).details().source());

    final Map<CreditOriginationStageCode, StageEvidence> pending =
        CreditOriginationBoardAssembler.withCrmStages(
            completedThrough(CreditOriginationStageCode.ONBOARDING), crm);
    assertFalse(pending.get(CreditOriginationStageCode.DISBURSEMENT).completed());
    assertEquals("WON", pending.get(CreditOriginationStageCode.DISBURSEMENT).sourceStatus());
  }

  @Test
  void lostCrmProspectsAreInactive() {
    final CrmProjection crm =
        CreditOriginationCrmProjectionService.translate(
            CreditOriginationCrmFixtures.prospect("SOL-9", PipelineStatus.LOST).build());

    final CreditOriginationBoardData board =
        CreditOriginationBoardAssembler.assemble(
            context(null, null),
            CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
            new EventHistory(),
            crm,
            null,
            BUSINESS_DATE);

    assertEquals("ONBOARDING", board.currentStage());
    assertEquals("LOST", board.stages().getFirst().status());
    assertEquals("NOT_APPLICABLE", board.currentStageAging().status());
    assertEquals(List.of(), board.humanDecisions());
    assertEquals("Carlos Ramirez", board.responsibleParty());
  }

  @Test
  void boardSerializesWithStableCodesAndAllStages() throws Exception {
    final CreditOriginationBoardData board = assemble(null, Map.of(), new EventHistory());
    final ObjectMapper mapper = new ObjectMapper();

    final JsonNode json = mapper.readTree(mapper.writeValueAsString(board));

    assertEquals(11L, json.get("creditApplicationId").asLong());
    assertEquals("ONBOARDING", json.get("currentStage").asText());
    assertEquals(9, json.get("stages").size());
    assertEquals("RECOVERY", json.get("stages").get(8).get("code").asText());
    assertEquals(9, json.get("stages").get(2).get("scoreComponents").size());
    assertEquals("FILTERS_PENDING", json.get("parametricScore").get("state").asText());
    assertEquals("UNKNOWN", json.get("currentStageAging").get("status").asText());
    assertEquals("Ana Officer", json.get("responsibleStaffName").asText());
  }

  private static CreditOriginationBoardData assemble(
      final OffsetDateTime prospectCreatedOn,
      final Map<CreditOriginationStageCode, StageEvidence> evidence,
      final EventHistory history) {
    return CreditOriginationBoardAssembler.assemble(
        new ApplicationContext(11L, 22L, 33L, prospectCreatedOn, 1L, 2L, 7L, "Ana Officer"),
        evidence,
        history,
        BUSINESS_DATE);
  }

  private static CreditOriginationBoardData assemble(
      final OffsetDateTime prospectCreatedOn,
      final Map<CreditOriginationStageCode, StageEvidence> evidence,
      final EventHistory history,
      final CreditCustomerProfile profile) {
    return CreditOriginationBoardAssembler.assemble(
        context(prospectCreatedOn, profile), evidence, history, BUSINESS_DATE);
  }

  private static ApplicationContext context(
      final OffsetDateTime prospectCreatedOn, final CreditCustomerProfile profile) {
    return new ApplicationContext(
        11L,
        22L,
        33L,
        prospectCreatedOn,
        1L,
        2L,
        null,
        null,
        "SOL-11",
        "Juan Perez",
        profile,
        profile,
        null,
        Origin.UNKNOWN);
  }

  /** Acceptance scenario 1 evidence, newest first. */
  private static EventHistory perfectHistory() {
    final EventHistory history = new EventHistory();
    final String at = "2026-01-18T00:00:00Z";
    history.accept(scored("IDENTITY", at, Measurement.EMPTY));
    history.accept(scored("BANK_STATEMENTS", at, value("3")));
    history.accept(scored("CREDIT_BUREAU", at, value("1")));
    history.accept(
        scored(
            "PAYMENT_CAPACITY",
            at,
            new Measurement(
                null,
                null,
                new BigDecimal("37"),
                new BigDecimal("1000"),
                new BigDecimal("200"),
                null)));
    history.accept(scored("SYNTAGE", at, value("10")));
    history.accept(scored("SAT", at, opinion("POSITIVE")));
    return history;
  }

  private static EventRow scored(
      final String component, final String occurredOn, final Measurement measurement) {
    final OffsetDateTime occurred = OffsetDateTime.parse(occurredOn);
    return new EventRow(
        "PARAMETRIC_SCORE",
        component,
        "COMPLETED",
        occurred,
        occurred,
        5L,
        "reviewer",
        "SCORING_ENGINE",
        component.toLowerCase(java.util.Locale.ROOT) + "-ref",
        null,
        measurement,
        null);
  }

  private static Measurement value(final String value) {
    return new Measurement(new BigDecimal(value), null, null, null, null, null);
  }

  private static Measurement opinion(final String opinion) {
    return new Measurement(null, opinion, null, null, null, null);
  }

  private static Map<CreditOriginationStageCode, StageEvidence> withLatest(
      final EnumMap<CreditOriginationStageCode, StageEvidence> evidence,
      final EventHistory history) {
    final EnumMap<CreditOriginationStageCode, StageEvidence> copy = new EnumMap<>(evidence);
    copy.put(
        CreditOriginationStageCode.PARAMETRIC_SCORE,
        history.latest(CreditOriginationStageCode.PARAMETRIC_SCORE));
    return copy;
  }

  private static EventRow event(
      final String stage, final String component, final String status, final String occurredOn) {
    final OffsetDateTime occurred = OffsetDateTime.parse(occurredOn);
    return new EventRow(
        stage,
        component,
        status,
        occurred,
        occurred,
        5L,
        "reviewer",
        "SCORING_ENGINE",
        component == null ? null : component.toLowerCase(java.util.Locale.ROOT) + "-ref",
        null);
  }

  private static EnumMap<CreditOriginationStageCode, StageEvidence> completedThrough(
      final CreditOriginationStageCode last) {
    final EnumMap<CreditOriginationStageCode, StageEvidence> evidence =
        new EnumMap<>(CreditOriginationStageCode.class);
    for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
      if (code.ordinal() > last.ordinal()) {
        break;
      }
      evidence.put(code, completed("2026-01-01T00:00:00Z"));
    }
    return evidence;
  }

  private static StageEvidence completed(final String dateTime) {
    return new StageEvidence(true, OffsetDateTime.parse(dateTime), "COMPLETED", null);
  }
}
