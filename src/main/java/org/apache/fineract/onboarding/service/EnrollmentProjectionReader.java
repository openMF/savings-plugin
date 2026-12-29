/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.DecisionType;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.EventSource;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;

/**
 * Internal read boundary for an approved enrollment projection adapter. Mifos ships no
 * implementation: without one the dashboard reports the CRM source as UNAVAILABLE.
 *
 * <p>Every text returned here is shown to the users of the dashboard as supplied. Adapters may
 * supply only approved display values, with document types and event titles from a controlled
 * catalog. They never supply a CURP, the RFC of a natural person, a date of birth, a document or
 * its URL, a bank statement, or the names or gender of shareholders, board members or executives.
 *
 * <p>In {@link Snapshot}, null means that the source did not supply a value; an empty list means
 * that the source confirmed that there are none.
 */
public interface EnrollmentProjectionReader {

  /**
   * Looks up the tenant's client using the approved Application ID and idHash correlation. Return
   * empty if no match can be verified. Implementations supply only approved dashboard display
   * values and translate upstream outages to UnavailableException.
   */
  Optional<Snapshot> find(ClientScope client);

  record ClientScope(String tenantIdentifier, Long clientId) {}

  enum PipelineState {
    NEW(Stage.COMMERCIAL_REGISTRATION),
    DATA_COLLECTED(Stage.COMMERCIAL_REGISTRATION),
    IDENTIFICATION_AND_TAX_DOCUMENTS(Stage.COMMERCIAL_REGISTRATION),
    UNDER_VERIFICATION(Stage.BIOMETRICS_KYC),
    ACTION_REQUIRED(Stage.BIOMETRICS_KYC),
    VERIFIED(Stage.BIOMETRICS_KYC),
    HUMAN_REVIEW(Stage.COMPLIANCE),
    COMPLIANCE_REVIEW(Stage.COMPLIANCE),
    WON(Stage.ACTIVATION),
    LOST(null),
    UNKNOWN(null);

    private final Stage stage;

    PipelineState(Stage stage) {
      this.stage = stage;
    }

    Stage stage() {
      return stage;
    }
  }

  /**
   * The client, Application ID and idHash must identify the verified correlation. The idHash is a
   * digest and is only ever shown masked. observedAt is the time through which the source was
   * confirmed current, independent of the last timeline action. Snapshots older than one minute are
   * STALE; as the dashboard also refreshes only every 30 seconds, a transition is visible within
   * one minute (SLA A3) only if the adapter reflects it in less than 30 seconds.
   */
  record Snapshot(
      ClientScope client,
      String applicationId,
      String idHash,
      Long linkedMifosClientId,
      Instant observedAt,
      PipelineState state,
      Map<Stage, StageEvidence> stages,
      Integer kycLevel,
      String actionRequiredReason,
      List<HumanDecision> humanDecisions,
      List<TimelineEvent> timeline,
      List<FileIndexEntry> fileIndex,
      Retention retention,
      C0441 c0441) {

    public Snapshot {
      stages = stages == null ? Map.of() : Map.copyOf(stages);
      humanDecisions = humanDecisions == null ? null : List.copyOf(humanDecisions);
      timeline = timeline == null ? null : List.copyOf(timeline);
      fileIndex = fileIndex == null ? null : List.copyOf(fileIndex);
    }
  }

  /** All three times come from explicit enrollment timeline events for this stage. */
  record StageEvidence(
      Instant enteredAt,
      Instant completedAt,
      Instant lastActionAt,
      String lastAction,
      String responsibleOfficer,
      String responsibleRole,
      List<String> pendingRequirements) {

    public StageEvidence {
      pendingRequirements = pendingRequirements == null ? null : List.copyOf(pendingRequirements);
    }
  }

  record HumanDecision(
      DecisionType type, String decision, String responsibleUser, Instant decidedAt) {}

  record TimelineEvent(
      Instant occurredAt,
      Stage stage,
      String title,
      String actor,
      boolean humanDecision,
      EventSource source) {}

  /**
   * One document that the file of this Opportunity needs, whether or not it is indexed already.
   * requiredFrom is the first stage that needs it; a document without one is needed from the start.
   */
  record FileIndexEntry(
      String documentType,
      Stage requiredFrom,
      FileSystem system,
      String externalId,
      String custodian) {}

  /**
   * Retention of the credit file as decided by the orchestrator. obligationsCeasedOn is null while
   * the obligations are in force; retainUntil already includes any extension.
   */
  record Retention(
      Boolean applicable,
      LocalDate obligationsCeasedOn,
      LocalDate retainUntil,
      Boolean extended,
      ExtensionReason extensionReason) {}

  /** The flag of the C-0441 report only; its figures stay in the client's data table. */
  record C0441(Boolean applicable, Boolean dataComplete) {}

  class UnavailableException extends RuntimeException {}
}
