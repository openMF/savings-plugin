/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.apache.fineract.onboarding.service.AcquisitionFixtures.NOW;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.account;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.activeAccount;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.evidence;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.lastAction;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.mandatoryDocuments;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.pendingAccount;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.snapshot;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.transaction;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.transactions;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.validated;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.EventType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.JourneyStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.RequirementStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.Source;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.SourceStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.StageData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.StageStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TransactionType;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.service.AcquisitionDashboardAssembler.Account;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.DocumentEvidence;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Retention;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.TimelineEvent;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.VerificationStatus;
import org.apache.fineract.onboarding.service.AcquisitionProjectionService.Projection;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transactions;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class AcquisitionDashboardAssemblerTest {

  private static final ZoneId MEXICO = ZoneId.of("America/Mexico_City");
  private static final DocumentEvidence OLD_PROOF_OF_ADDRESS =
      new DocumentEvidence(
          DocumentType.PROOF_OF_ADDRESS,
          VerificationStatus.ACTION_REQUIRED,
          null,
          "Proof of address is 5 months old; the maximum is 3");

  /** The CRM evidence of the three stages of a Won Opportunity, as in the second mockup. */
  private static final Map<AcquisitionStageCode, StageEvidence> CRM_STAGES =
      Map.of(
          AcquisitionStageCode.ONBOARDING,
          evidence("2026-12-01T15:30:00Z", "2026-12-02T18:10:00Z"),
          AcquisitionStageCode.COMPLIANCE,
          evidence("2026-12-02T18:11:00Z", "2026-12-04T23:25:00Z"),
          AcquisitionStageCode.APPROVAL,
          evidence("2026-12-04T23:26:00Z", "2026-12-08T16:02:00Z"),
          AcquisitionStageCode.ACTIVATION,
          evidence("2026-12-08T16:02:00Z", null));

  @Test
  void individualIsVerifiedWithTheThreeMandatoryDocumentsAndWithoutBankStatements() {
    final var dashboard =
        assemble(snapshot(PipelineState.VERIFIED).documents(mandatoryDocuments()).build());

    assertEquals(StageStatus.COMPLETED, status(dashboard, AcquisitionStageCode.COMPLIANCE));
    assertEquals(
        RequirementStatus.OPTIONAL, requirement(dashboard, DocumentType.BANK_STATEMENTS).status());
    assertEquals(false, requirement(dashboard, DocumentType.BANK_STATEMENTS).required());
    assertEquals(AcquisitionStageCode.APPROVAL, dashboard.currentStage());
    assertEquals(StageStatus.CURRENT, status(dashboard, AcquisitionStageCode.APPROVAL));
    assertNull(stage(dashboard, AcquisitionStageCode.COMPLIANCE).completedAt());
  }

  @Test
  void expiredProofOfAddressRequiresActionWithItsRecordedReason() {
    final var dashboard =
        assemble(
            snapshot(PipelineState.ACTION_REQUIRED)
                .actionRequiredReason("Proof of address is 5 months old; the maximum is 3")
                .documents(
                    with(
                        validated(DocumentType.IDENTIFICATION, DocumentType.TAX_CERTIFICATE),
                        OLD_PROOF_OF_ADDRESS))
                .build());

    final var compliance = stage(dashboard, AcquisitionStageCode.COMPLIANCE);
    assertEquals(StageStatus.ACTION_REQUIRED, compliance.status());
    assertEquals(
        "Proof of address is 5 months old; the maximum is 3", compliance.actionRequiredReason());
    final var proof = requirement(dashboard, DocumentType.PROOF_OF_ADDRESS);
    assertEquals(RequirementStatus.ACTION_REQUIRED, proof.status());
    assertEquals("Proof of address is 5 months old; the maximum is 3", proof.reason());
    assertEquals(StageStatus.PENDING, status(dashboard, AcquisitionStageCode.APPROVAL));
    assertEquals(StageStatus.PENDING, status(dashboard, AcquisitionStageCode.DEPOSIT));
  }

  @Test
  void legalEntityIsNotVerifiedUntilItsBankStatementsAreValidated() {
    final var entity =
        account(SavingsAccountStatusType.SUBMITTED_AND_PENDING_APPROVAL, null, LegalForm.ENTITY);
    final var withoutStatements =
        assemble(
            snapshot(PipelineState.VERIFIED).documents(mandatoryDocuments()).build(),
            entity,
            Transactions.NONE);

    assertEquals(StageStatus.CURRENT, status(withoutStatements, AcquisitionStageCode.COMPLIANCE));
    assertEquals(AcquisitionStageCode.COMPLIANCE, withoutStatements.currentStage());
    assertEquals(
        RequirementStatus.PENDING_VALIDATION,
        requirement(withoutStatements, DocumentType.BANK_STATEMENTS).status());

    // Not even a later CRM state makes up for the missing validation.
    final var inReview =
        assemble(
            snapshot(PipelineState.HUMAN_REVIEW)
                .stages(CRM_STAGES)
                .documents(mandatoryDocuments())
                .build(),
            entity,
            Transactions.NONE);
    assertEquals(StageStatus.UNAVAILABLE, status(inReview, AcquisitionStageCode.COMPLIANCE));

    final var complete =
        assemble(
            snapshot(PipelineState.VERIFIED)
                .documents(
                    with(mandatoryDocuments(), validated(DocumentType.BANK_STATEMENTS).getFirst()))
                .build(),
            entity,
            Transactions.NONE);
    assertEquals(StageStatus.COMPLETED, status(complete, AcquisitionStageCode.COMPLIANCE));
  }

  @Test
  void unknownLegalFormOrMissingOrContradictoryDocumentsNeverVerifyTheFile() {
    final var unknownForm =
        assemble(
            snapshot(PipelineState.VERIFIED).documents(mandatoryDocuments()).build(),
            account(SavingsAccountStatusType.APPROVED, null, null),
            Transactions.NONE);
    assertEquals(StageStatus.CURRENT, status(unknownForm, AcquisitionStageCode.COMPLIANCE));
    assertNull(requirement(unknownForm, DocumentType.BANK_STATEMENTS).required());
    assertEquals(
        RequirementStatus.UNAVAILABLE,
        requirement(unknownForm, DocumentType.BANK_STATEMENTS).status());

    final var notSupplied = assemble(snapshot(PipelineState.VERIFIED).build());
    assertEquals(StageStatus.CURRENT, status(notSupplied, AcquisitionStageCode.COMPLIANCE));
    assertTrue(
        notSupplied.requirements().stream()
            .allMatch(r -> r.status() == RequirementStatus.UNAVAILABLE));

    final var contradictory =
        assemble(
            snapshot(PipelineState.VERIFIED)
                .documents(with(mandatoryDocuments(), OLD_PROOF_OF_ADDRESS))
                .build());
    assertEquals(StageStatus.CURRENT, status(contradictory, AcquisitionStageCode.COMPLIANCE));
  }

  @Test
  void documentsAreNotYetRequiredDuringTheRegistration() {
    final var dashboard =
        assemble(snapshot(PipelineState.DATA_CAPTURED).documents(List.of()).build());

    assertEquals(
        RequirementStatus.NOT_YET_REQUIRED,
        requirement(dashboard, DocumentType.IDENTIFICATION).status());
    assertEquals(StageStatus.CURRENT, status(dashboard, AcquisitionStageCode.ONBOARDING));
    assertEquals(StageStatus.PENDING, status(dashboard, AcquisitionStageCode.COMPLIANCE));
  }

  @Test
  void nativeApprovalOfTheAccountIsNotTheInternalControlApproval() {
    final var approved = account(SavingsAccountStatusType.APPROVED, null, LegalForm.PERSON);

    assertEquals(
        StageStatus.CURRENT,
        status(
            assemble(
                snapshot(PipelineState.HUMAN_REVIEW).stages(CRM_STAGES).build(),
                approved,
                Transactions.NONE),
            AcquisitionStageCode.APPROVAL));
    assertEquals(
        StageStatus.UNAVAILABLE,
        status(
            assemble(snapshot(PipelineState.WON).build(), approved, Transactions.NONE),
            AcquisitionStageCode.APPROVAL));
  }

  @Test
  void activationNeedsBothTheWonOpportunityAndTheActiveAccount() {
    final var won = won().build();

    final var notActivated = assemble(won, pendingAccount(), Transactions.NONE);
    assertEquals(StageStatus.CURRENT, status(notActivated, AcquisitionStageCode.ACTIVATION));
    assertEquals(AcquisitionStageCode.ACTIVATION, notActivated.currentStage());
    assertNull(stage(notActivated, AcquisitionStageCode.ACTIVATION).completedAt());

    final var notWon =
        assemble(
            snapshot(PipelineState.CONFIRMATION).stages(CRM_STAGES).build(),
            activeAccount(),
            Transactions.NONE);
    assertEquals(StageStatus.PENDING, status(notWon, AcquisitionStageCode.ACTIVATION));

    final var completed = assemble(won, activeAccount(), Transactions.NONE);
    final var activation = stage(completed, AcquisitionStageCode.ACTIVATION);
    assertEquals(StageStatus.COMPLETED, activation.status());
    // Mifos X records only the date, so no time is made up and the duration is in days.
    assertEquals("2026-12-08", activation.completedAt());
    assertEquals("2026-12-08T16:02:00Z", activation.enteredAt());
    assertNull(activation.durationMinutes());
    assertEquals(0, activation.durationDays());
    assertEquals("000000047", activation.sourceReference());
    assertEquals(AcquisitionStageCode.DEPOSIT, completed.currentStage());
  }

  @Test
  void completedJourneyShowsTheTransactionsTimesAndDurations() {
    final var dashboard =
        assemble(
            won().build(),
            activeAccount(),
            transactions(
                transaction(50, TransactionType.DEPOSIT, "2026-12-10", "2026-12-10T17:42:00Z"),
                transaction(51, TransactionType.WITHDRAWAL, "2026-12-14", "2026-12-14T22:05:00Z")));

    assertEquals(JourneyStatus.COMPLETED, dashboard.status());
    assertNull(dashboard.currentStage());
    assertEquals(
        1_600L, stage(dashboard, AcquisitionStageCode.ONBOARDING).durationMinutes().longValue());
    final var deposit = stage(dashboard, AcquisitionStageCode.DEPOSIT);
    assertEquals("2026-12-10T17:42:00Z", deposit.completedAt());
    assertEquals("2026-12-08", deposit.enteredAt());
    assertEquals(2, deposit.durationDays());
    assertEquals("M. Ortiz", deposit.responsibleOfficer());
    assertEquals("50", deposit.sourceReference());
    final var withdrawal = stage(dashboard, AcquisitionStageCode.WITHDRAWAL);
    assertEquals(6_023L, withdrawal.durationMinutes().longValue());
    assertEquals(9, dashboard.operations().daysFromOnboardingToFirstDeposit());
    assertEquals("20000.000000", dashboard.operations().totalDeposits());
    assertTrue(dashboard.stages().stream().allMatch(stage -> stage.aging() == null));
  }

  @Test
  void backdatedTransactionKeepsItsDateInsteadOfTheTimeItWasRecorded() {
    final var dashboard =
        assemble(
            won().build(),
            activeAccount(),
            transactions(
                transaction(50, TransactionType.DEPOSIT, "2026-12-10", "2026-12-12T17:42:00Z"),
                null));

    assertEquals("2026-12-10", stage(dashboard, AcquisitionStageCode.DEPOSIT).completedAt());
    assertEquals("2026-12-12T17:42:00Z", dashboard.operations().firstDeposit().recordedAt());
    assertEquals("2026-12-10", dashboard.operations().firstDeposit().occurredAt());
  }

  @Test
  void closedAccountKeepsItsMilestonesAndShowsItsPresentStatus() {
    final var dashboard =
        assemble(
            won().build(),
            account(SavingsAccountStatusType.CLOSED, "2026-12-08", LegalForm.PERSON),
            transactions(
                transaction(50, TransactionType.DEPOSIT, "2026-12-10", "2026-12-10T17:42:00Z"),
                null));

    assertEquals("CLOSED", dashboard.account().status());
    assertEquals(StageStatus.COMPLETED, status(dashboard, AcquisitionStageCode.ACTIVATION));
    assertEquals(StageStatus.COMPLETED, status(dashboard, AcquisitionStageCode.DEPOSIT));
    assertEquals(StageStatus.BLOCKED, status(dashboard, AcquisitionStageCode.WITHDRAWAL));
  }

  @Test
  void rejectedAccountBlocksTheStagesOfMifos() {
    final var dashboard =
        assemble(
            won().build(),
            account(SavingsAccountStatusType.REJECTED, null, LegalForm.PERSON),
            Transactions.NONE);

    assertEquals(StageStatus.BLOCKED, status(dashboard, AcquisitionStageCode.ACTIVATION));
    assertEquals(StageStatus.BLOCKED, status(dashboard, AcquisitionStageCode.DEPOSIT));
  }

  @ParameterizedTest
  @EnumSource(value = SourceStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "AVAILABLE")
  void withoutCrmTheCrmStagesAreUnavailableAndTheAccountIsStillShown(final SourceStatus source) {
    final var dashboard =
        AcquisitionDashboardAssembler.assemble(
            new Projection(source, null, null),
            activeAccount(),
            transactions(
                transaction(50, TransactionType.DEPOSIT, "2026-12-10", "2026-12-10T17:42:00Z"),
                null),
            MEXICO,
            NOW);

    assertEquals(source, dashboard.sourceStatus());
    assertEquals(JourneyStatus.UNKNOWN, dashboard.status());
    assertNull(dashboard.currentStage());
    assertNull(dashboard.applicationId());
    assertNull(dashboard.fileIndexSummary());
    assertNull(dashboard.operations().daysFromOnboardingToFirstDeposit());
    assertEquals(
        List.of(
            StageStatus.UNAVAILABLE,
            StageStatus.UNAVAILABLE,
            StageStatus.UNAVAILABLE,
            StageStatus.UNAVAILABLE,
            StageStatus.COMPLETED,
            StageStatus.PENDING),
        dashboard.stages().stream().map(StageData::status).toList());
    assertEquals("2026-12-08", dashboard.account().activatedOn());
    assertEquals(
        List.of(EventType.FIRST_DEPOSIT, EventType.ACCOUNT_ACTIVATED),
        dashboard.timeline().stream().map(event -> event.type()).toList());
  }

  @Test
  void lostOpportunityKeepsWhatWasCompletedAndCancelsTheRest() {
    final var dashboard =
        assemble(
            snapshot(PipelineState.LOST)
                .stages(
                    Map.of(
                        AcquisitionStageCode.ONBOARDING,
                        evidence("2026-12-01T15:30:00Z", "2026-12-02T18:10:00Z")))
                .build());

    assertEquals(JourneyStatus.LOST, dashboard.status());
    assertNull(dashboard.currentStage());
    assertEquals(StageStatus.COMPLETED, status(dashboard, AcquisitionStageCode.ONBOARDING));
    assertEquals(StageStatus.CANCELLED, status(dashboard, AcquisitionStageCode.COMPLIANCE));
    assertEquals(StageStatus.CANCELLED, status(dashboard, AcquisitionStageCode.DEPOSIT));
  }

  @Test
  void unmappedCrmStateIsUnknownAndReturningToAStageVoidsItsCompletion() {
    final var unknown = assemble(snapshot(PipelineState.UNKNOWN).build());
    assertEquals(JourneyStatus.UNKNOWN, unknown.status());
    assertEquals(StageStatus.UNAVAILABLE, status(unknown, AcquisitionStageCode.ONBOARDING));

    final var returned =
        assemble(
            snapshot(PipelineState.UNDER_VERIFICATION)
                .stages(CRM_STAGES)
                .documents(mandatoryDocuments())
                .build());
    assertEquals(StageStatus.COMPLETED, status(returned, AcquisitionStageCode.ONBOARDING));
    assertEquals(StageStatus.CURRENT, status(returned, AcquisitionStageCode.COMPLIANCE));
    assertEquals(StageStatus.PENDING, status(returned, AcquisitionStageCode.APPROVAL));
    assertNull(stage(returned, AcquisitionStageCode.COMPLIANCE).completedAt());
  }

  @ParameterizedTest
  @CsvSource({
    "0,NONE",
    "1,YELLOW",
    "5,YELLOW",
    "6,ORANGE",
    "10,ORANGE",
    "11,RED",
  })
  void inactivityCountsCalendarDaysSinceTheLastAction(final int days, final String light) {
    final var dashboard =
        assemble(
            snapshot(PipelineState.UNDER_VERIFICATION)
                .stages(
                    Map.of(
                        AcquisitionStageCode.COMPLIANCE,
                        lastAction(NOW.minus(Duration.ofDays(days)))))
                .build());

    final var aging = stage(dashboard, AcquisitionStageCode.COMPLIANCE).aging();
    assertEquals(days, aging.days());
    assertEquals(light, aging.trafficLight());
  }

  @Test
  void inactivityUsesTheCalendarOfTheTenant() {
    // 23:50 of the day before in Mexico City, but the same day in UTC.
    final var dashboard =
        assemble(
            snapshot(PipelineState.UNDER_VERIFICATION)
                .stages(
                    Map.of(
                        AcquisitionStageCode.COMPLIANCE,
                        lastAction(Instant.parse("2026-12-16T05:50:00Z"))))
                .build());

    assertEquals(1, stage(dashboard, AcquisitionStageCode.COMPLIANCE).aging().days());
  }

  @Test
  void inactivityWithoutAKnownLastActionIsUnavailableAndNotZeroDays() {
    for (Instant at : new Instant[] {null, NOW.plusSeconds(60)}) {
      final var dashboard =
          assemble(
              snapshot(PipelineState.UNDER_VERIFICATION)
                  .stages(Map.of(AcquisitionStageCode.COMPLIANCE, lastAction(at)))
                  .build());
      final var aging = stage(dashboard, AcquisitionStageCode.COMPLIANCE).aging();
      assertNull(aging.days());
      assertEquals("UNKNOWN", aging.trafficLight());
    }
  }

  @Test
  void theStartOfAStageIsNotTakenForItsLastAction() {
    final var dashboard =
        assemble(
            snapshot(PipelineState.UNDER_VERIFICATION)
                .stages(
                    Map.of(
                        AcquisitionStageCode.ONBOARDING,
                        evidence("2026-11-30T16:20:00Z", "2026-12-01T19:15:00Z"),
                        AcquisitionStageCode.COMPLIANCE,
                        evidence("2026-12-01T19:16:00Z", null)))
                .build());

    final var compliance = stage(dashboard, AcquisitionStageCode.COMPLIANCE);
    assertEquals("2026-12-01T19:16:00Z", compliance.enteredAt());
    assertNull(compliance.lastActionAt());
    assertNull(compliance.aging().days());
    assertEquals("UNKNOWN", compliance.aging().trafficLight());
  }

  @Test
  void waitingForTheFirstDepositCountsFromTheActivationButAnOperatingAccountIsNeverOverdue() {
    final var waiting = assemble(won().build(), activeAccount(), Transactions.NONE);
    final var aging = stage(waiting, AcquisitionStageCode.DEPOSIT).aging();
    assertEquals(8, aging.days());
    assertEquals("ORANGE", aging.trafficLight());
    assertEquals("MIFOS_X", aging.source());

    final var operating =
        assemble(
            won().build(),
            account(SavingsAccountStatusType.ACTIVE, "2026-10-01", LegalForm.PERSON),
            transactions(
                transaction(50, TransactionType.DEPOSIT, "2026-10-02", "2026-10-02T17:42:00Z"),
                null));
    assertEquals(AcquisitionStageCode.WITHDRAWAL, operating.currentStage());
    assertNull(stage(operating, AcquisitionStageCode.WITHDRAWAL).aging());
    assertEquals(
        "2026-10-02T17:42:00Z", stage(operating, AcquisitionStageCode.WITHDRAWAL).lastActionAt());
  }

  @Test
  void verifiedFileWaitingForItsReviewCountsFromItsLastRecordedAction() {
    final var dashboard =
        assemble(
            snapshot(PipelineState.VERIFIED)
                .documents(mandatoryDocuments())
                .stages(
                    Map.of(
                        AcquisitionStageCode.COMPLIANCE,
                        evidence("2026-12-02T18:11:00Z", "2026-12-14T18:00:00Z")))
                .build());

    final var approval = stage(dashboard, AcquisitionStageCode.APPROVAL);
    assertEquals("2026-12-14T18:00:00Z", approval.lastActionAt());
    assertEquals(2, approval.aging().days());
  }

  @Test
  void timelineMergesBothSourcesNewestFirstWithoutDuplicatesOrInventedTimes() {
    final var review =
        new TimelineEvent(
            Instant.parse("2026-12-05T19:40:00Z"),
            AcquisitionStageCode.APPROVAL,
            EventType.HUMAN_REVIEW,
            null,
            "R. Salas",
            "Internal control",
            true,
            null);
    final List<TimelineEvent> events = new ArrayList<>(List.of(review, review));
    events.add(crmEvent("2026-12-08T16:02:00Z", AcquisitionStageCode.ACTIVATION, EventType.WON));
    events.add(crmEvent(null, AcquisitionStageCode.ONBOARDING, EventType.DATA_CAPTURED));
    // The copies that the CRM keeps of the events of Mifos X.
    events.add(
        crmEvent(
            "2026-12-08T16:04:00Z", AcquisitionStageCode.ACTIVATION, EventType.ACCOUNT_ACTIVATED));
    events.add(
        crmEvent("2026-12-10T17:42:00Z", AcquisitionStageCode.DEPOSIT, EventType.FIRST_DEPOSIT));

    final var timeline =
        assemble(
                won().timeline(events).build(),
                activeAccount(),
                transactions(
                    transaction(50, TransactionType.DEPOSIT, "2026-12-08", "2026-12-08T17:42:00Z"),
                    transaction(
                        51, TransactionType.WITHDRAWAL, "2026-12-14", "2026-12-14T22:05:00Z")))
            .timeline();

    assertEquals(
        List.of(
            EventType.WITHDRAWAL,
            EventType.FIRST_DEPOSIT,
            EventType.ACCOUNT_ACTIVATED,
            EventType.WON,
            EventType.HUMAN_REVIEW,
            EventType.DATA_CAPTURED),
        timeline.stream().map(event -> event.type()).toList());
    assertEquals("2026-12-08", timeline.get(2).occurredAt());
    assertEquals(Source.MIFOS_X, timeline.get(2).source());
    assertEquals("R. Salas", timeline.get(4).actor());
    assertTrue(timeline.get(4).humanDecision());
    assertNull(timeline.get(5).occurredAt());
    assertEquals(51L, timeline.getFirst().transactionId());
  }

  @Test
  void creditReferenceAndRetentionAreShownOnlyWhenRecorded() {
    final var recorded =
        assemble(
            snapshot(PipelineState.NEW)
                .originatingCreditApplicationId("SOL-26-03980")
                .retention(new Retention(5, "MX-DEP-05"))
                .build());
    assertEquals("SOL-26-03980", recorded.originatingCreditApplicationId());
    assertEquals(5, recorded.retention().periodYears());
    // The credit application passes nothing on to the new Opportunity.
    assertFalse(
        recorded.stages().stream().anyMatch(stage -> stage.status() == StageStatus.COMPLETED));

    final var missing = assemble(snapshot(PipelineState.NEW).build());
    assertNull(missing.originatingCreditApplicationId());
    assertNull(missing.retention().periodYears());
  }

  @Test
  void personalIdentifiersInFreeTextAndTheIdHashAreMasked() {
    final var dashboard =
        assemble(
            snapshot(PipelineState.ACTION_REQUIRED)
                .actionRequiredReason("CURP IATR870713MDFBRS09 does not match")
                .stages(
                    Map.of(
                        AcquisitionStageCode.COMPLIANCE,
                        new StageEvidence(
                            null,
                            null,
                            NOW,
                            "Checked IATR870713AB1",
                            null,
                            null,
                            List.of("New tax certificate of IATR870713AB1"))))
                .build());

    assertEquals("7c1e…a93f", dashboard.maskedIdHash());
    assertFalse(dashboard.toString().contains("870713"));
    assertEquals(
        "CURP … does not match",
        stage(dashboard, AcquisitionStageCode.COMPLIANCE).actionRequiredReason());
  }

  private static AcquisitionFixtures.SnapshotBuilder won() {
    return snapshot(PipelineState.WON).stages(CRM_STAGES).documents(mandatoryDocuments());
  }

  private static TimelineEvent crmEvent(
      final String at, final AcquisitionStageCode stage, final EventType type) {
    return new TimelineEvent(
        AcquisitionFixtures.instant(at), stage, type, null, "Orchestrator", null, false, null);
  }

  private static AcquisitionDashboardData assemble(final Snapshot snapshot) {
    return assemble(snapshot, pendingAccount(), Transactions.NONE);
  }

  private static AcquisitionDashboardData assemble(
      final Snapshot snapshot, final Account account, final Transactions transactions) {
    return AcquisitionDashboardAssembler.assemble(
        new Projection(SourceStatus.AVAILABLE, NOW, snapshot), account, transactions, MEXICO, NOW);
  }

  private static StageData stage(
      final AcquisitionDashboardData dashboard, final AcquisitionStageCode code) {
    return dashboard.stages().get(code.ordinal());
  }

  private static StageStatus status(
      final AcquisitionDashboardData dashboard, final AcquisitionStageCode code) {
    return stage(dashboard, code).status();
  }

  private static AcquisitionDashboardData.RequirementData requirement(
      final AcquisitionDashboardData dashboard, final DocumentType document) {
    return dashboard.requirements().stream()
        .filter(requirement -> requirement.document() == document)
        .findFirst()
        .orElseThrow();
  }
}
