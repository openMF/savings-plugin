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
import java.util.Optional;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.DecisionType;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;

/** Internal read boundary for an approved enrollment projection adapter. */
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
   * The client and Application ID must identify the verified correlation. observedAt is the time
   * through which the source was confirmed current, independent of the last timeline action.
   */
  record Snapshot(
      ClientScope client,
      String applicationId,
      Long linkedMifosClientId,
      Instant observedAt,
      PipelineState state,
      Map<Stage, StageEvidence> stages,
      Integer kycLevel,
      String actionRequiredReason,
      List<HumanDecision> humanDecisions) {

    public Snapshot {
      stages = stages == null ? Map.of() : Map.copyOf(stages);
      humanDecisions = humanDecisions == null ? null : List.copyOf(humanDecisions);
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

  class UnavailableException extends RuntimeException {}
}
