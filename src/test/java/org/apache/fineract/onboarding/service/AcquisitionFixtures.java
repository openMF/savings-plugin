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
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.AccountScope;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.DocumentEvidence;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Retention;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.TimelineEvent;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;

/** Linked Opportunities in which every optional value starts as not supplied. */
final class AcquisitionFixtures {

  static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
  static final AccountScope SCOPE = new AccountScope("tenant-a", 10L, 20L);
  static final String ID_HASH = EnrollmentSnapshotFixtures.ID_HASH;

  private AcquisitionFixtures() {}

  static SnapshotBuilder snapshot(final PipelineState state) {
    return builder()
        .account(SCOPE)
        .applicationId("SOL-26-05031")
        .idHash(ID_HASH)
        .linkedMifosClientId(10L)
        .linkedSavingsAccountId(20L)
        .observedAt(NOW)
        .state(state);
  }

  @Builder
  private static Snapshot create(
      final AccountScope account,
      final String applicationId,
      final String idHash,
      final Long linkedMifosClientId,
      final Long linkedSavingsAccountId,
      final Instant observedAt,
      final PipelineState state,
      final Map<AcquisitionStageCode, StageEvidence> stages,
      final String actionRequiredReason,
      final List<DocumentEvidence> documents,
      final List<TimelineEvent> timeline,
      final List<FileIndexEntry> fileIndex,
      final Retention retention,
      final String originatingCreditApplicationId) {
    return new Snapshot(
        account,
        applicationId,
        idHash,
        linkedMifosClientId,
        linkedSavingsAccountId,
        observedAt,
        state,
        stages,
        actionRequiredReason,
        documents,
        timeline,
        fileIndex,
        retention,
        originatingCreditApplicationId);
  }
}
