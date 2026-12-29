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
import lombok.Builder;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.C0441;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.ClientScope;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.HumanDecision;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Retention;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.TimelineEvent;

/** Correlated snapshots in which every optional value starts as not supplied. */
final class EnrollmentSnapshotFixtures {

  static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
  static final ClientScope CLIENT_SCOPE = new ClientScope("tenant-a", 123L);
  static final String APPLICATION_ID = "SOL-26-04812";
  static final String ID_HASH = "7c1e5b0d93f24a6886d0c1f7be2a4d5390ab16ce7788d3f04b5c6e1da2f0a93f";

  private EnrollmentSnapshotFixtures() {}

  static SnapshotBuilder snapshot(PipelineState state) {
    return builder()
        .client(CLIENT_SCOPE)
        .applicationId(APPLICATION_ID)
        .idHash(ID_HASH)
        .observedAt(NOW)
        .state(state);
  }

  @Builder
  private static Snapshot create(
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
    return new Snapshot(
        client,
        applicationId,
        idHash,
        linkedMifosClientId,
        observedAt,
        state,
        stages,
        kycLevel,
        actionRequiredReason,
        humanDecisions,
        timeline,
        fileIndex,
        retention,
        c0441);
  }
}
