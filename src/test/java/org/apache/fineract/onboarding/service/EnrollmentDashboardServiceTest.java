/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.apache.fineract.onboarding.service.EnrollmentDashboardService.aging;
import static org.apache.fineract.onboarding.service.EnrollmentDashboardService.assemble;
import static org.apache.fineract.onboarding.service.EnrollmentDashboardService.maskIdHash;
import static org.apache.fineract.onboarding.service.EnrollmentSnapshotFixtures.APPLICATION_ID;
import static org.apache.fineract.onboarding.service.EnrollmentSnapshotFixtures.CLIENT_SCOPE;
import static org.apache.fineract.onboarding.service.EnrollmentSnapshotFixtures.ID_HASH;
import static org.apache.fineract.onboarding.service.EnrollmentSnapshotFixtures.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.data.EnrollmentCaseData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Data;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.DecisionType;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.EventSource;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexSummaryData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.RetentionData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.RetentionStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.SourceStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.StageData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.TimelineEventData;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.C0441;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.ClientScope;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.HumanDecision;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Retention;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.TimelineEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

class EnrollmentDashboardServiceTest {

  private static final EnrollmentCaseData PENDING = client("clientStatusType.pending");
  private static final EnrollmentCaseData ACTIVE = client("clientStatusType.active");

  @ParameterizedTest
  @CsvSource({
    "NEW, COMMERCIAL_REGISTRATION",
    "DATA_COLLECTED, COMMERCIAL_REGISTRATION",
    "IDENTIFICATION_AND_TAX_DOCUMENTS, COMMERCIAL_REGISTRATION",
    "UNDER_VERIFICATION, BIOMETRICS_KYC",
    "ACTION_REQUIRED, BIOMETRICS_KYC",
    "VERIFIED, BIOMETRICS_KYC",
    "HUMAN_REVIEW, COMPLIANCE",
    "COMPLIANCE_REVIEW, COMPLIANCE",
    "WON, ACTIVATION"
  })
  void mapsSupportedStatesWithoutInferringEarlierStages(PipelineState crmState, Stage stage) {
    var dashboard = assemble(PENDING, CLIENT_SCOPE, snapshot(crmState, 123L, NOW), NOW);

    assertEquals(stage, dashboard.currentStage());
    assertEquals(crmState.name(), dashboard.crmState());
    assertEquals(Status.IN_PROGRESS, dashboard.status());
    assertEquals(
        List.of(Stage.values()), dashboard.stages().stream().map(StageData::name).toList());
    assertEquals(Status.IN_PROGRESS, stage(dashboard, stage).status());
    assertTrue(
        dashboard.stages().stream()
            .filter(s -> s.name() != stage)
            .allMatch(s -> s.status() == Status.UNKNOWN));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3})
  void preservesExplicitKycLevelAndActionRequiredDetails(int level) {
    var event = NOW.minus(5, ChronoUnit.DAYS);
    var entered = NOW.minus(6, ChronoUnit.DAYS);
    var evidence =
        new StageEvidence(
            entered,
            null,
            event,
            "Proof reviewed",
            "reviewer-1",
            "Compliance",
            List.of("Replacement identification proof"));
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.ACTION_REQUIRED)
            .stages(Map.of(Stage.BIOMETRICS_KYC, evidence))
            .kycLevel(level)
            .actionRequiredReason("Identification proof was rejected")
            .build();

    var result = stage(assemble(PENDING, CLIENT_SCOPE, snapshot, NOW), Stage.BIOMETRICS_KYC);

    assertEquals(level, result.kycLevel());
    assertEquals("Identification proof was rejected", result.actionRequiredReason());
    assertEquals(entered.toString(), result.enteredAt());
    assertEquals(event.toString(), result.lastActionAt());
    assertEquals("Proof reviewed", result.lastAction());
    assertEquals("reviewer-1", result.responsibleOfficer());
    assertEquals("Compliance", result.responsibleRole());
    assertEquals(List.of("Replacement identification proof"), result.pendingRequirements());
    assertEquals(5, result.aging().days());
    assertEquals("YELLOW", result.aging().trafficLight());
  }

  @Test
  void skipsUnsupportedKycLevelsAndReasonsOutsideActionRequired() {
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.VERIFIED)
            .kycLevel(7)
            .actionRequiredReason("Earlier reason")
            .build();

    var result = stage(assemble(PENDING, CLIENT_SCOPE, snapshot, NOW), Stage.BIOMETRICS_KYC);

    assertNull(result.kycLevel());
    assertNull(result.actionRequiredReason());
    assertNull(result.pendingRequirements());
    assertNull(result.aging().days());
  }

  @Test
  void returnsExplicitHistoricalCompletionAndHumanDecisionsNewestFirst() {
    var first = NOW.minusSeconds(60);
    var humanDecisions =
        List.of(
            new HumanDecision(DecisionType.HUMAN_REVIEW, "Reviewed", "reviewer-1", first),
            new HumanDecision(
                DecisionType.CREDIT_BUREAU_AUTHORIZATION, "Authorized", "reviewer-2", NOW),
            new HumanDecision(
                DecisionType.AML_DECISION, "Approved", "reviewer-3", first.plusSeconds(10)),
            new HumanDecision(
                DecisionType.ONBOARDING_APPROVAL, "Approved", "reviewer-4", first.plusSeconds(20)));
    var evidence = new StageEvidence(first, NOW, null, null, null, null, List.of());
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.COMPLIANCE_REVIEW)
            .stages(Map.of(Stage.COMMERCIAL_REGISTRATION, evidence))
            .humanDecisions(humanDecisions)
            .build();

    var dashboard = assemble(PENDING, CLIENT_SCOPE, snapshot, NOW);

    var completed = stage(dashboard, Stage.COMMERCIAL_REGISTRATION);
    assertEquals(Status.COMPLETED, completed.status());
    assertEquals(NOW.toString(), completed.completedAt());
    assertEquals(List.of(), completed.pendingRequirements());
    assertEquals("UNKNOWN", completed.aging().trafficLight());
    assertEquals(
        List.of(
            DecisionType.CREDIT_BUREAU_AUTHORIZATION,
            DecisionType.ONBOARDING_APPROVAL,
            DecisionType.AML_DECISION,
            DecisionType.HUMAN_REVIEW),
        dashboard.humanDecisions().stream()
            .map(EnrollmentDashboardData.DecisionData::type)
            .toList());
    assertEquals("reviewer-2", dashboard.humanDecisions().getFirst().responsibleUser());
    assertEquals(NOW.toString(), dashboard.humanDecisions().getFirst().decidedAt());
  }

  @ParameterizedTest
  @CsvSource({"0,NONE", "1,YELLOW", "5,YELLOW", "6,ORANGE", "10,ORANGE", "11,RED"})
  void agesByElapsedWholeDays(long days, String color) {
    var result = aging(NOW.minus(days, ChronoUnit.DAYS).minusSeconds(30), NOW);

    assertEquals(days, result.days().longValue());
    assertEquals(color, result.trafficLight());
    assertEquals("TWENTY_CRM_TIMELINE", result.source());
  }

  @Test
  void unknownAgingHasNoTimelineSource() {
    assertEquals("UNKNOWN", aging(null, NOW).trafficLight());
    assertNull(aging(null, NOW).source());
    assertNull(aging(NOW.plusSeconds(1), NOW).days());
  }

  @Test
  void wonRequiresMatchingLinkedIdAndACurrentlyActiveMifosClient() {
    var won = snapshot(PipelineState.WON, 123L, NOW);
    var activated = assemble(ACTIVE, CLIENT_SCOPE, won, NOW);
    var unconfirmed = assemble(PENDING, CLIENT_SCOPE, won, NOW);

    assertEquals(Status.COMPLETED, activated.status());
    assertEquals(Status.COMPLETED, stage(activated, Stage.ACTIVATION).status());
    assertEquals(123L, activated.mifosClientId());
    assertTrue(activated.mifosClientActive());
    assertEquals(Status.IN_PROGRESS, unconfirmed.status());
    assertFalse(unconfirmed.mifosClientActive());
    var conflictingId = assemble(ACTIVE, CLIENT_SCOPE, snapshot(PipelineState.WON, 456L, NOW), NOW);
    assertEquals(SourceStatus.MISSING, conflictingId.sourceStatus());
    assertEquals(Status.UNKNOWN, conflictingId.status());
    assertNull(conflictingId.crmState());
    assertEquals(
        Status.UNKNOWN,
        assemble(ACTIVE, CLIENT_SCOPE, snapshot(PipelineState.WON, null, NOW), NOW).status());
  }

  @ParameterizedTest
  @CsvSource({"LOST,LOST", "UNKNOWN,UNKNOWN"})
  void terminalLossAndUnsupportedStatesDoNotCompleteEnrollment(PipelineState state, Status status) {
    var dashboard = assemble(ACTIVE, CLIENT_SCOPE, snapshot(state, 123L, NOW), NOW);

    assertEquals(status, dashboard.status());
    assertNull(dashboard.currentStage());
    assertEquals(Status.UNKNOWN, stage(dashboard, Stage.ACTIVATION).status());
    assertTrue(dashboard.mifosClientActive());
  }

  @Test
  void rejectsUnmatchedCorrelationAndScopesEvenWhenClientIdsCollide() {
    assertEquals(SourceStatus.MISSING, assemble(ACTIVE, CLIENT_SCOPE, null, NOW).sourceStatus());

    for (var scope :
        List.of(new ClientScope("tenant-b", 123L), new ClientScope("tenant-a", 456L))) {
      var dashboard = assemble(ACTIVE, scope, snapshot(PipelineState.WON, 123L, NOW), NOW);
      assertEquals(SourceStatus.MISSING, dashboard.sourceStatus());
      assertNull(dashboard.crmState());
      assertNull(dashboard.humanDecisions());
    }

    var won = EnrollmentSnapshotFixtures.snapshot(PipelineState.WON).linkedMifosClientId(123L);
    for (String blank : new String[] {null, "", " "}) {
      for (var uncorrelated :
          List.of(
              won.applicationId(blank).idHash(ID_HASH).build(),
              won.applicationId(APPLICATION_ID).idHash(blank).build())) {
        var dashboard = assemble(ACTIVE, CLIENT_SCOPE, uncorrelated, NOW);
        assertEquals(SourceStatus.MISSING, dashboard.sourceStatus());
        assertNull(dashboard.applicationId());
      }
    }
  }

  @Test
  void serializesTheApplicationIdAndAShortenedIdHashButNoOtherCorrelationKey() {
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.WON)
            .linkedMifosClientId(123L)
            .humanDecisions(List.of())
            .build();
    var dashboard = assemble(ACTIVE, CLIENT_SCOPE, snapshot, NOW);
    var json = new ObjectMapper().writeValueAsString(ACTIVE.withEnrollmentDashboard(dashboard));

    assertTrue(json.contains("\"status\":\"COMPLETED\""));
    assertTrue(json.contains("\"humanDecisions\":[]"));
    assertTrue(json.contains("\"applicationId\":\"SOL-26-04812\""));
    assertTrue(json.contains("\"maskedIdHash\":\"7c1e…a93f\""));
    for (String internal :
        List.of(ID_HASH, "\"idHash\"", "tenant-a", "tenantIdentifier", "linkedMifosClientId")) {
      assertFalse(json.contains(internal), internal);
    }
  }

  @Test
  void neverShowsPartOfAnIdHashThatIsTooShortToMask() {
    assertEquals("0123…cdef", maskIdHash(" 0123456789abcdef0123456789abcdef "));
    for (String value :
        new String[] {
          null, " ", "7c1ea93f", "XEXX870713HDFXXX09", "0123456789abcdef0123456789abcde"
        }) {
      assertNull(maskIdHash(value), value);
    }
  }

  @Test
  void keepsValuesThatWereNotSuppliedApartFromConfirmedEmptyOnes() {
    var state = PipelineState.UNDER_VERIFICATION;
    var notSupplied =
        assemble(PENDING, CLIENT_SCOPE, EnrollmentSnapshotFixtures.snapshot(state).build(), NOW);
    assertNull(notSupplied.timeline());
    assertNull(notSupplied.retention());
    assertNull(notSupplied.c0441());
    assertEquals(
        new FileIndexSummaryData(FileIndexStatus.UNKNOWN, null, null, null),
        notSupplied.fileIndexSummary());

    var empty =
        EnrollmentSnapshotFixtures.snapshot(state).timeline(List.of()).fileIndex(List.of()).build();
    var confirmedEmpty = assemble(PENDING, CLIENT_SCOPE, empty, NOW);
    assertEquals(List.of(), confirmedEmpty.timeline());
    assertEquals(FileIndexStatus.UNKNOWN, confirmedEmpty.fileIndexSummary().status());
  }

  @Test
  void sortsTheTimelineNewestFirstAndDropsEventsWithoutATimestamp() {
    var older = NOW.minus(2, ChronoUnit.DAYS);
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.HUMAN_REVIEW)
            .timeline(
                List.of(
                    new TimelineEvent(
                        older,
                        Stage.BIOMETRICS_KYC,
                        "Verified",
                        "System",
                        false,
                        EventSource.TWENTY_CRM),
                    new TimelineEvent(null, Stage.COMPLIANCE, "Undated", null, false, null),
                    new TimelineEvent(
                        NOW,
                        Stage.COMPLIANCE,
                        "Documents validated",
                        "reviewer-1",
                        true,
                        EventSource.MIFOS_X)))
            .build();

    assertEquals(
        List.of(
            new TimelineEventData(
                NOW.toString(),
                Stage.COMPLIANCE,
                "Documents validated",
                "reviewer-1",
                true,
                EventSource.MIFOS_X),
            new TimelineEventData(
                older.toString(),
                Stage.BIOMETRICS_KYC,
                "Verified",
                "System",
                false,
                EventSource.TWENTY_CRM)),
        assemble(PENDING, CLIENT_SCOPE, snapshot, NOW).timeline());
  }

  @ParameterizedTest
  @CsvSource({
    // applicable, ceased, retain until, extended, reason -> status, retain until, extended, reason
    "true,,,,,NOT_STARTED,,,",
    "true,,,true,LITIGATION,NOT_STARTED,,true,LITIGATION",
    "true,2030-02-28,2040-02-28,false,,ACTIVE,2040-02-28,false,",
    "true,2030-02-28,2043-05-31,true,AUDIT,ACTIVE,2043-05-31,true,AUDIT",
    "true,2030-02-28,2040-02-28,false,AUDIT,ACTIVE,2040-02-28,false,",
    "true,2030-02-28,,false,,UNKNOWN,,false,",
    ",2030-02-28,2040-02-28,,,UNKNOWN,,,",
    "false,,,,,NOT_APPLICABLE,,,",
    "false,2030-02-28,2040-02-28,true,AUDIT,NOT_APPLICABLE,,,"
  })
  void showsRetentionAsSuppliedWithoutCalculatingDates(
      Boolean applicable,
      LocalDate ceasedOn,
      LocalDate retainUntil,
      Boolean extended,
      ExtensionReason reason,
      RetentionStatus status,
      String shownUntil,
      Boolean shownExtended,
      ExtensionReason shownReason) {
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.WON)
            .retention(new Retention(applicable, ceasedOn, retainUntil, extended, reason))
            .build();

    assertEquals(
        new RetentionData(status, shownUntil, shownExtended, shownReason),
        assemble(ACTIVE, CLIENT_SCOPE, snapshot, NOW).retention());
  }

  @ParameterizedTest
  @CsvSource({
    "true,true,COMPLETE",
    "true,false,INCOMPLETE",
    "true,,UNKNOWN",
    ",true,UNKNOWN",
    ",false,UNKNOWN",
    ",,UNKNOWN",
    "false,,NOT_APPLICABLE",
    "false,false,NOT_APPLICABLE"
  })
  void reportsTheC0441FlagOnlyWhenItsApplicabilityIsVerified(
      Boolean applicable, Boolean complete, C0441Status status) {
    var snapshot =
        EnrollmentSnapshotFixtures.snapshot(PipelineState.COMPLIANCE_REVIEW)
            .c0441(new C0441(applicable, complete))
            .build();

    assertEquals(new C0441Data(status), assemble(PENDING, CLIENT_SCOPE, snapshot, NOW).c0441());
  }

  @Test
  void staleOrUnverifiableObservationsDoNotLookCurrent() {
    var exactlyOneMinute = snapshot(PipelineState.WON, 123L, NOW.minusSeconds(60));
    assertEquals(
        SourceStatus.AVAILABLE,
        assemble(ACTIVE, CLIENT_SCOPE, exactlyOneMinute, NOW).sourceStatus());

    var stale = snapshot(PipelineState.WON, 123L, NOW.minusSeconds(60).minusNanos(1));
    var dashboard = assemble(ACTIVE, CLIENT_SCOPE, stale, NOW);
    assertEquals(SourceStatus.STALE, dashboard.sourceStatus());
    assertEquals(stale.observedAt().toString(), dashboard.sourceObservedAt());
    assertEquals(Status.UNKNOWN, dashboard.status());
    assertNull(dashboard.crmState());
    assertNoFileData(dashboard);

    assertNoFileData(assemble(ACTIVE, CLIENT_SCOPE, null, NOW));
    assertNoFileData(assemble(ACTIVE, CLIENT_SCOPE, snapshot(PipelineState.WON, 123L, null), NOW));
    assertEquals(
        SourceStatus.UNAVAILABLE,
        assemble(ACTIVE, CLIENT_SCOPE, snapshot(PipelineState.WON, 123L, null), NOW)
            .sourceStatus());
    assertEquals(
        SourceStatus.UNAVAILABLE,
        assemble(ACTIVE, CLIENT_SCOPE, snapshot(PipelineState.WON, 123L, NOW.plusSeconds(1)), NOW)
            .sourceStatus());
  }

  @Test
  void resolvesTenantFromTheAuthenticatedRequestAndReadsAgainOnEachCall() {
    @SuppressWarnings("unchecked")
    ObjectProvider<EnrollmentProjectionReader> providers = mock(ObjectProvider.class);
    var reader = mock(EnrollmentProjectionReader.class);
    var tenant = mock(FineractPlatformTenant.class);
    var previous = ThreadLocalContextUtil.getTenant();
    var service = new EnrollmentDashboardService(providers);

    try {
      ThreadLocalContextUtil.setTenant(null);
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(PENDING).sourceStatus());
      when(providers.getIfAvailable()).thenReturn(reader);
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(PENDING).sourceStatus());
      verifyNoInteractions(reader);

      when(tenant.getTenantIdentifier()).thenReturn("tenant-a");
      ThreadLocalContextUtil.setTenant(tenant);
      when(reader.find(CLIENT_SCOPE))
          .thenReturn(Optional.empty())
          .thenReturn(Optional.of(snapshot(PipelineState.UNDER_VERIFICATION, null, Instant.now())))
          .thenThrow(new EnrollmentProjectionReader.UnavailableException());
      assertEquals(SourceStatus.MISSING, service.retrieve(PENDING).sourceStatus());
      assertEquals(Stage.BIOMETRICS_KYC, service.retrieve(PENDING).currentStage());
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(PENDING).sourceStatus());

      var current = snapshot(PipelineState.UNDER_VERIFICATION, null, Instant.now());
      var stale = snapshot(PipelineState.UNDER_VERIFICATION, null, Instant.now().minusSeconds(120));
      reset(reader);
      when(reader.find(CLIENT_SCOPE))
          .thenReturn(Optional.of(current))
          .thenReturn(Optional.of(stale))
          .thenReturn(Optional.empty())
          .thenThrow(new EnrollmentProjectionReader.UnavailableException());
      assertEquals(Optional.of(current), service.currentSnapshot(123L));
      assertEquals(Optional.empty(), service.currentSnapshot(123L));
      assertEquals(Optional.empty(), service.currentSnapshot(123L));
      assertEquals(Optional.empty(), service.currentSnapshot(123L));
    } finally {
      ThreadLocalContextUtil.setTenant(previous);
    }
  }

  private static EnrollmentCaseData client(String lifecycle) {
    return new EnrollmentCaseData(123L, "Fixture", 1L, lifecycle, List.of(), null);
  }

  private static Snapshot snapshot(PipelineState state, Long mifosId, Instant observedAt) {
    return EnrollmentSnapshotFixtures.snapshot(state)
        .linkedMifosClientId(mifosId)
        .observedAt(observedAt)
        .timeline(List.of())
        .fileIndex(List.of())
        .retention(new Retention(true, null, null, false, null))
        .c0441(new C0441(false, null))
        .build();
  }

  private static void assertNoFileData(EnrollmentDashboardData dashboard) {
    assertNull(dashboard.applicationId());
    assertNull(dashboard.maskedIdHash());
    assertNull(dashboard.timeline());
    assertNull(dashboard.fileIndexSummary());
    assertNull(dashboard.retention());
    assertNull(dashboard.c0441());
  }

  private static StageData stage(EnrollmentDashboardData dashboard, Stage stage) {
    return dashboard.stages().stream()
        .filter(result -> result.name() == stage)
        .findFirst()
        .orElseThrow();
  }
}
