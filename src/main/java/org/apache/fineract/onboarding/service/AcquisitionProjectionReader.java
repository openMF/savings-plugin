/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.EventType;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;

/**
 * Internal read boundary for an approved adapter of the Twenty CRM deposit and investment funnel.
 * Mifos ships no implementation: without one the dashboard reports the CRM source as UNAVAILABLE
 * and keeps working from the account alone.
 *
 * <p>Adapters only read. They supply approved display values, and never a CURP, the RFC of a
 * natural person, a date of birth, a document or its URL, or a bank statement. External IDs
 * identify a document in its system and must not contain any of those either.
 *
 * <p>In {@link Snapshot}, null means that the source did not supply a value; an empty list means
 * that the source confirmed that there are none.
 */
public interface AcquisitionProjectionReader {

  /**
   * Every Opportunity recorded for exactly this account, correlated by its Application ID and the
   * verified idHash of the client. Never the latest Opportunity of the client, and never a choice
   * between several: more than one is reported as ambiguous. Upstream outages are translated to
   * {@link EnrollmentProjectionReader.UnavailableException}.
   */
  List<Snapshot> find(AccountScope account);

  record AccountScope(String tenantIdentifier, Long clientId, Long savingsAccountId) {}

  /** The funnel states of the specification. Any other upstream state must be mapped to UNKNOWN. */
  enum PipelineState {
    NEW(AcquisitionStageCode.ONBOARDING),
    DATA_CAPTURED(AcquisitionStageCode.ONBOARDING),
    IDENTIFICATION_AND_TAX_DOCUMENTS(AcquisitionStageCode.ONBOARDING),
    UNDER_VERIFICATION(AcquisitionStageCode.COMPLIANCE),
    ACTION_REQUIRED(AcquisitionStageCode.COMPLIANCE),
    VERIFIED(AcquisitionStageCode.COMPLIANCE),
    COMPLIANCE_REVIEW(AcquisitionStageCode.COMPLIANCE),
    HUMAN_REVIEW(AcquisitionStageCode.APPROVAL),
    PROPOSAL(AcquisitionStageCode.APPROVAL),
    CONFIRMATION(AcquisitionStageCode.APPROVAL),
    WON(AcquisitionStageCode.ACTIVATION),
    LOST(null),
    UNKNOWN(null);

    private final AcquisitionStageCode stage;

    PipelineState(final AcquisitionStageCode stage) {
      this.stage = stage;
    }

    AcquisitionStageCode stage() {
      return stage;
    }
  }

  /**
   * One Opportunity. Both linked IDs are required, also before Won: an Opportunity without them is
   * not shown on any account. observedAt is the time through which the source was confirmed
   * current. Snapshots older than one minute are STALE; as the dashboard also refreshes only every
   * 30 seconds, a transition is visible within one minute (SLA A3) only if the adapter reflects it
   * in less than 30 seconds. originatingCreditApplicationId is set only when the source records
   * that the customer accepted this offer after that credit application stopped.
   */
  record Snapshot(
      AccountScope account,
      String applicationId,
      String idHash,
      Long linkedMifosClientId,
      Long linkedSavingsAccountId,
      Instant observedAt,
      PipelineState state,
      Map<AcquisitionStageCode, StageEvidence> stages,
      String actionRequiredReason,
      List<DocumentEvidence> documents,
      List<TimelineEvent> timeline,
      List<FileIndexEntry> fileIndex,
      Retention retention,
      String originatingCreditApplicationId) {

    public Snapshot {
      stages = stages == null ? Map.of() : Map.copyOf(stages);
      documents = documents == null ? null : List.copyOf(documents);
      timeline = timeline == null ? List.of() : List.copyOf(timeline);
      fileIndex = fileIndex == null ? null : List.copyOf(fileIndex);
    }
  }

  enum VerificationStatus {
    PENDING_VALIDATION,
    VALIDATED,
    ACTION_REQUIRED
  }

  /** The result of the verification workflow, never inferred from the document being present. */
  record DocumentEvidence(
      DocumentType document, VerificationStatus status, Instant validatedAt, String reason) {}

  /** For a human decision, actor is the person who took it. */
  record TimelineEvent(
      Instant occurredAt,
      AcquisitionStageCode stage,
      EventType type,
      DocumentType document,
      String actor,
      String department,
      boolean humanDecision,
      String reason) {}

  record FileIndexEntry(
      DocumentType document, FileSystem system, String externalId, String custodian) {}

  /** The retention period approved for deposit files. */
  record Retention(Integer periodYears, String policyReference) {}
}
