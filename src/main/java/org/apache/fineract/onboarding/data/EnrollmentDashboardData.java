/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record EnrollmentDashboardData(
    SourceStatus sourceStatus,
    String sourceObservedAt,
    Status status,
    Stage currentStage,
    String crmState,
    Long mifosClientId,
    boolean mifosClientActive,
    List<StageData> stages,
    List<DecisionData> humanDecisions) {

  public enum SourceStatus {
    AVAILABLE,
    MISSING,
    STALE,
    UNAVAILABLE
  }

  public enum Status {
    UNKNOWN,
    IN_PROGRESS,
    COMPLETED,
    LOST
  }

  public enum Stage {
    COMMERCIAL_REGISTRATION,
    BIOMETRICS_KYC,
    COMPLIANCE,
    ACTIVATION
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record StageData(
      Stage name,
      Status status,
      String enteredAt,
      String completedAt,
      String lastActionAt,
      String lastAction,
      String responsibleOfficer,
      String responsibleRole,
      List<String> pendingRequirements,
      String actionRequiredReason,
      Integer kycLevel,
      EnrollmentAgingData aging) {}

  public enum DecisionType {
    HUMAN_REVIEW,
    CREDIT_BUREAU_AUTHORIZATION,
    AML_DECISION,
    ONBOARDING_APPROVAL
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record DecisionData(
      DecisionType type, String decision, String responsibleUser, String decidedAt) {}

  public enum EventSource {
    TWENTY_CRM,
    MIFOS_X
  }

  public enum FileIndexStatus {
    COMPLETE,
    MISSING_ITEMS,
    UNKNOWN
  }

  public enum ExtensionReason {
    AUDIT,
    LITIGATION,
    PROCEEDING
  }
}
