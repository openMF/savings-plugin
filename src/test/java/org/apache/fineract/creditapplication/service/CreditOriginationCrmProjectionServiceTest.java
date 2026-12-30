/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.service.CreditOriginationCrmFixtures.NOW;
import static org.apache.fineract.creditapplication.service.CreditOriginationCrmFixtures.TENANT;
import static org.apache.fineract.creditapplication.service.CreditOriginationCrmFixtures.prospect;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.DecisionType;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.OfferEvent;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.TenantScope;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CreditOriginationCrmProjectionServiceTest {

  private FineractPlatformTenant previousTenant;
  private CreditOriginationProjectionReader reader;

  @BeforeEach
  void bindTenant() {
    previousTenant = CreditOriginationCrmFixtures.bindTenant();
    reader = mock(CreditOriginationProjectionReader.class);
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void withoutAnAdapterOrTenantTheSourceIsUnavailableAndNothingIsRead() {
    assertEquals(
        "UNAVAILABLE",
        CreditOriginationCrmFixtures.service(null).forLoan(10L, 100L).sync().status());
    ThreadLocalContextUtil.setTenant(null);
    final CreditOriginationCrmProjectionService service =
        CreditOriginationCrmFixtures.service(reader);

    assertEquals("UNAVAILABLE", service.forApplication("SOL-1").sync().status());
    assertEquals("UNAVAILABLE", service.pipeline().sync().status());
    verifyNoInteractions(reader);
  }

  @Test
  void upstreamOutagesAreReportedAsUnavailable() {
    when(reader.findByApplicationId(TENANT, "SOL-1"))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());
    when(reader.findCreditPipeline(TENANT))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());
    final CreditOriginationCrmProjectionService service =
        CreditOriginationCrmFixtures.service(reader);

    final Lookup lookup = service.forApplication("SOL-1");
    assertEquals("UNAVAILABLE", lookup.sync().status());
    assertNull(lookup.projection());
    assertEquals(List.of(), service.pipeline().projections());
    assertEquals(60, lookup.sync().maxAgeSeconds());
    assertEquals("TWENTY_CRM", lookup.sync().source());
  }

  @ParameterizedTest
  @CsvSource({"0, AVAILABLE", "60, AVAILABLE", "61, STALE", "-1, MISSING"})
  void snapshotsMustBeObservedWithinTheOneMinuteSla(final long ageSeconds, final String status) {
    final Snapshot snapshot =
        prospect("SOL-1", PipelineStatus.NEW).observedAt(NOW.minusSeconds(ageSeconds)).build();

    assertEquals(
        status, CreditOriginationCrmProjectionService.assess(snapshot, TENANT, NOW, s -> true));
  }

  @Test
  void onlyVerifiedCreditCorrelationsInTheSameTenantAreUsed() {
    assertEquals(
        "MISSING",
        assess(prospect("SOL-1", PipelineStatus.NEW).tenant(new TenantScope("other")).build()));
    assertEquals("MISSING", assess(prospect("SOL-1", PipelineStatus.NEW).idHash(" ").build()));
    assertEquals("MISSING", assess(prospect(" ", PipelineStatus.NEW).build()));
    assertEquals(
        "MISSING", assess(prospect("SOL-1", PipelineStatus.NEW).kind(ProductKind.DEPOSIT).build()));
    assertEquals(
        "MISSING",
        assess(prospect("SOL-1", PipelineStatus.NEW).kind(ProductKind.INVESTMENT).build()));
    assertEquals("MISSING", assess(prospect("SOL-1", PipelineStatus.NEW).observedAt(null).build()));
    assertEquals("MISSING", assess(null));
  }

  @Test
  void loanLookupRequiresTheWrittenBackClientAndLoan() {
    final CreditOriginationCrmProjectionService service =
        CreditOriginationCrmFixtures.service(reader);
    when(reader.findByLoan(TENANT, 10L, 100L))
        .thenReturn(Optional.of(prospect("SOL-1", PipelineStatus.WON).linked(10L, 101L).build()))
        .thenReturn(Optional.of(prospect("SOL-1", PipelineStatus.WON).linked(11L, 100L).build()))
        .thenReturn(Optional.of(prospect("SOL-1", PipelineStatus.WON).linked(10L, 100L).build()))
        .thenReturn(
            Optional.of(
                prospect("SOL-1", PipelineStatus.WON)
                    .linked(10L, 100L)
                    .observedAt(NOW.minusSeconds(120))
                    .build()));

    assertEquals("MISSING", service.forLoan(10L, 100L).sync().status());
    assertEquals("MISSING", service.forLoan(10L, 100L).sync().status());
    final Lookup available = service.forLoan(10L, 100L);
    assertEquals("AVAILABLE", available.sync().status());
    assertEquals("SOL-1", available.projection().snapshot().applicationId());
    final Lookup stale = service.forLoan(10L, 100L);
    assertEquals("STALE", stale.sync().status());
    assertEquals(OffsetDateTime.parse("2026-01-20T11:58:00Z"), stale.sync().observedAt());
    assertNull(stale.projection());
  }

  @Test
  void applicationLookupNeverAcceptsADifferentApplication() {
    when(reader.findByApplicationId(TENANT, "SOL-1"))
        .thenReturn(Optional.of(prospect("SOL-2", PipelineStatus.NEW).build()));

    assertEquals(
        "MISSING",
        CreditOriginationCrmFixtures.service(reader).forApplication("SOL-1").sync().status());
  }

  @Test
  void pipelineKeepsFreshCreditSnapshotsAndCountsStaleOnes() {
    when(reader.findCreditPipeline(TENANT))
        .thenReturn(
            List.of(
                prospect("SOL-1", PipelineStatus.NEW).observedAt(NOW.minusSeconds(10)).build(),
                prospect("SOL-2", PipelineStatus.NEW).observedAt(NOW.minusSeconds(50)).build(),
                prospect("SOL-3", PipelineStatus.NEW).observedAt(NOW.minusSeconds(90)).build(),
                prospect("SOL-4", PipelineStatus.NEW).kind(ProductKind.DEPOSIT).build()));

    final Pipeline pipeline = CreditOriginationCrmFixtures.service(reader).pipeline();

    assertEquals(
        List.of("SOL-1", "SOL-2"),
        pipeline.projections().stream().map(p -> p.snapshot().applicationId()).toList());
    assertEquals("AVAILABLE", pipeline.sync().status());
    assertEquals(1, pipeline.sync().staleCount());
    assertEquals(OffsetDateTime.parse("2026-01-20T11:59:10Z"), pipeline.sync().observedAt());
  }

  @Test
  void prospectPipelineKeepsOnlyFreshDepositAndInvestmentSnapshots() {
    when(reader.findProspectPipeline(TENANT))
        .thenReturn(
            List.of(
                prospect("DEP-1", PipelineStatus.NEW).kind(ProductKind.DEPOSIT).build(),
                prospect("INV-1", PipelineStatus.NEW).kind(ProductKind.INVESTMENT).build(),
                prospect("CRD-1", PipelineStatus.NEW).build(),
                prospect("DEP-2", PipelineStatus.NEW)
                    .kind(ProductKind.DEPOSIT)
                    .observedAt(NOW.minusSeconds(61))
                    .build()));

    final Pipeline pipeline = CreditOriginationCrmFixtures.service(reader).prospectPipeline();

    assertEquals(
        List.of("DEP-1", "INV-1"),
        pipeline.projections().stream().map(p -> p.snapshot().applicationId()).toList());
    assertEquals("AVAILABLE", pipeline.sync().status());
    assertEquals(1, pipeline.sync().staleCount());
  }

  @Test
  void adaptersWithoutAProspectFeedReportItUnavailable() {
    assertEquals(
        "UNAVAILABLE",
        CreditOriginationCrmFixtures.service(CREDIT_ONLY_READER)
            .prospectPipeline()
            .sync()
            .status());
  }

  /** An adapter written before WEB-1671, implementing only the credit methods. */
  private static final CreditOriginationProjectionReader CREDIT_ONLY_READER =
      new CreditOriginationProjectionReader() {
        @Override
        public Optional<Snapshot> findByApplicationId(
            final TenantScope tenant, final String applicationId) {
          return Optional.empty();
        }

        @Override
        public Optional<Snapshot> findByLoan(
            final TenantScope tenant, final Long clientId, final Long loanId) {
          return Optional.empty();
        }

        @Override
        public List<Snapshot> findCreditPipeline(final TenantScope tenant) {
          return List.of();
        }
      };

  @Test
  void statusMapsToItsStageAndEarlierStagesAreCompleted() {
    final Instant at = Instant.parse("2026-01-10T09:00:00Z");
    final CrmProjection projection =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.BUREAU_CONSULTED)
                .lastAction(CreditOriginationStageCode.PARAMETRIC_SCORE, at)
                .build());

    assertTrue(projection.stages().get(CreditOriginationStageCode.ONBOARDING).completed());
    assertTrue(projection.stages().get(CreditOriginationStageCode.COMPLIANCE).completed());
    final var scoring = projection.stages().get(CreditOriginationStageCode.PARAMETRIC_SCORE);
    assertFalse(scoring.completed());
    assertEquals("BUREAU_CONSULTED", scoring.sourceStatus());
    assertEquals("TWENTY_CRM_TIMELINE", scoring.details().source());
    assertEquals("SOL-1", scoring.details().sourceReference());
    assertEquals("Carlos Ramirez", scoring.details().actorName());
    assertFalse(projection.stages().get(CreditOriginationStageCode.APPROVAL).completed());
    // Disbursement and recovery stay Fineract evidence.
    assertNull(projection.stages().get(CreditOriginationStageCode.DISBURSEMENT));
    assertNull(projection.stages().get(CreditOriginationStageCode.RECOVERY));
    assertEquals(at.atOffset(java.time.ZoneOffset.UTC), projection.lastActionOn());
  }

  @Test
  void verifiedCompletesComplianceAndWonAwaitsFineractDisbursement() {
    final CrmProjection verified =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.VERIFIED).build());
    assertTrue(verified.stages().get(CreditOriginationStageCode.COMPLIANCE).completed());
    assertFalse(verified.stages().get(CreditOriginationStageCode.PARAMETRIC_SCORE).completed());

    final CrmProjection won =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.WON).build());
    assertTrue(won.stages().get(CreditOriginationStageCode.LEGAL_INSTRUMENTATION).completed());
    assertFalse(won.stages().get(CreditOriginationStageCode.DISBURSEMENT).completed());
    assertEquals("WON", won.stages().get(CreditOriginationStageCode.DISBURSEMENT).sourceStatus());

    final CrmProjection unknown =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.UNKNOWN).build());
    assertTrue(unknown.stages().isEmpty());
  }

  @Test
  void lostEndsAtTheFirstStageWithoutACompletion() {
    final Instant at = Instant.parse("2026-01-03T00:00:00Z");
    final CrmProjection lost =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.LOST)
                .stages(
                    Map.of(
                        CreditOriginationStageCode.ONBOARDING,
                        new StageEvidence(at, at, at, "Captured", null)))
                .build());

    assertTrue(lost.stages().get(CreditOriginationStageCode.ONBOARDING).completed());
    assertEquals(
        OffsetDateTime.parse("2026-01-03T00:00:00Z"),
        lost.stages().get(CreditOriginationStageCode.ONBOARDING).completedOn());
    assertEquals("LOST", lost.stages().get(CreditOriginationStageCode.COMPLIANCE).sourceStatus());
  }

  @Test
  void enteringAStageIsNotAnActionOnTheApplication() {
    final Instant entered = Instant.parse("2026-01-10T09:00:00Z");
    final Instant action = Instant.parse("2026-01-08T09:00:00Z");
    final var stage = CreditOriginationStageCode.PARAMETRIC_SCORE;

    assertNull(lastActionOn(Map.of(stage, new StageEvidence(entered, null, null, null, null))));
    assertEquals(
        action.atOffset(java.time.ZoneOffset.UTC),
        lastActionOn(Map.of(stage, new StageEvidence(entered, null, action, "Call", null))));
  }

  private static java.time.OffsetDateTime lastActionOn(
      final Map<CreditOriginationStageCode, StageEvidence> stages) {
    return CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.SCORE_EVALUATION).stages(stages).build())
        .lastActionOn();
  }

  @Test
  void decisionsNeedTypeTimeAndUserAndAreNewestFirst() {
    final Instant first = Instant.parse("2026-01-08T16:20:00Z");
    final Instant second = Instant.parse("2026-01-09T10:00:00Z");
    final CrmProjection projection =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.HUMAN_REVIEW)
                .decisions(
                    java.util.Arrays.asList(
                        new HumanDecision(
                            DecisionType.CREDIT_BUREAU_AUTHORIZATION,
                            "AUTHORIZED",
                            "Maria Lopez",
                            first),
                        new HumanDecision(DecisionType.HUMAN_REVIEW, "APPROVED", " Ana ", second),
                        new HumanDecision(null, "X", "Someone", second),
                        new HumanDecision(DecisionType.AML_DECISION, "CLEAR", " ", second),
                        new HumanDecision(DecisionType.AML_DECISION, "CLEAR", "Bob", null)))
                .offer(new OfferEvent(second, "DEPOSIT", "offer-1", "Maria Lopez"))
                .build());

    assertEquals(
        List.of("HUMAN_REVIEW", "CREDIT_BUREAU_AUTHORIZATION"),
        projection.decisions().stream().map(d -> d.type()).toList());
    assertEquals("Ana", projection.decisions().getFirst().responsibleUser());
    assertEquals("TWENTY_CRM", projection.decisions().getFirst().source());
    assertEquals("offer-1", projection.offer().sourceReference());
    assertEquals("DEPOSIT", projection.offer().offerType());
    assertEquals(second.atOffset(java.time.ZoneOffset.UTC), projection.lastActionOn());
  }

  @Test
  void componentsCarryTheirMeasurementAndSkipUndatedEvidence() {
    final Instant at = Instant.parse("2026-01-08T16:35:00Z");
    final var components = new java.util.EnumMap<>(CreditOriginationCrmFixtures.perfectScore(at));
    components.put(
        org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.RUG,
        CreditOriginationCrmFixtures.component("PENDING", null, null));
    final CrmProjection projection =
        CreditOriginationCrmProjectionService.translate(
            prospect("SOL-1", PipelineStatus.BUREAU_CONSULTED).components(components).build());

    final var bureau =
        projection
            .components()
            .get(
                org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent
                    .CREDIT_BUREAU);
    assertEquals("COMPLETED", bureau.status());
    assertEquals("TWENTY_CRM", bureau.source());
    assertEquals(0, new java.math.BigDecimal("1").compareTo(bureau.measurement().measuredValue()));
    assertNull(
        projection
            .components()
            .get(org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.RUG));
    assertEquals(6, projection.components().size());
  }

  private static String assess(final Snapshot snapshot) {
    return CreditOriginationCrmProjectionService.assess(snapshot, TENANT, NOW, s -> true);
  }
}
