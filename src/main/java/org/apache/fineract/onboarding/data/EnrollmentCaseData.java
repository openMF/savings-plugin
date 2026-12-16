/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record EnrollmentCaseData(
    Long clientId,
    String clientName,
    Long officeId,
    String clientLifecycleStatus,
    List<EnrollmentStageData> enrollmentStages,
    KycEvidenceData kycEvidence,
    @JsonInclude(JsonInclude.Include.NON_NULL) EnrollmentDashboardData enrollmentDashboard) {

  public EnrollmentCaseData(
      Long clientId,
      String clientName,
      Long officeId,
      String clientLifecycleStatus,
      List<EnrollmentStageData> enrollmentStages,
      KycEvidenceData kycEvidence) {
    this(
        clientId, clientName, officeId, clientLifecycleStatus, enrollmentStages, kycEvidence, null);
  }

  public EnrollmentCaseData withEnrollmentDashboard(EnrollmentDashboardData dashboard) {
    return new EnrollmentCaseData(
        clientId,
        clientName,
        officeId,
        clientLifecycleStatus,
        enrollmentStages,
        kycEvidence,
        dashboard);
  }
}
