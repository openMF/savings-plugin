/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.SourceStatus;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.AccountScope;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Reads the Opportunity of an account and accepts it only when its correlation is verified. */
@Component
@RequiredArgsConstructor
class AcquisitionProjectionService {

  private final ObjectProvider<AcquisitionProjectionReader> readers;

  Projection retrieve(final Long clientId, final Long accountId) {
    final var tenant = ThreadLocalContextUtil.getTenant();
    final var reader = readers.getIfAvailable();
    if (reader == null || tenant == null || StringUtils.isBlank(tenant.getTenantIdentifier())) {
      return Projection.without(SourceStatus.UNAVAILABLE);
    }
    final var scope = new AccountScope(tenant.getTenantIdentifier(), clientId, accountId);
    try {
      return assess(scope, reader.find(scope), Instant.now());
    } catch (EnrollmentProjectionReader.UnavailableException e) {
      return Projection.without(SourceStatus.UNAVAILABLE);
    }
  }

  static Projection assess(
      final AccountScope scope, final List<Snapshot> found, final Instant now) {
    final List<Snapshot> linked =
        found.stream().filter(snapshot -> linkedTo(scope, snapshot)).toList();
    if (linked.size() != 1) {
      return Projection.without(
          linked.isEmpty() ? SourceStatus.NOT_LINKED : SourceStatus.AMBIGUOUS);
    }
    final Snapshot snapshot = linked.getFirst();
    final Instant observedAt = snapshot.observedAt();
    if (observedAt == null || observedAt.isAfter(now)) {
      return Projection.without(SourceStatus.UNAVAILABLE);
    }
    // What a stale source says may no longer be true, so only the time it was last current is kept.
    return EnrollmentDashboardService.stale(observedAt, now)
        ? new Projection(SourceStatus.STALE, observedAt, null)
        : new Projection(SourceStatus.AVAILABLE, observedAt, snapshot);
  }

  private static boolean linkedTo(final AccountScope scope, final Snapshot snapshot) {
    return scope.equals(snapshot.account())
        && StringUtils.isNoneBlank(snapshot.applicationId(), snapshot.idHash())
        && scope.clientId().equals(snapshot.linkedMifosClientId())
        && scope.savingsAccountId().equals(snapshot.linkedSavingsAccountId());
  }

  /** snapshot is present only when the source is AVAILABLE. */
  record Projection(SourceStatus sourceStatus, Instant observedAt, Snapshot snapshot) {
    static Projection without(final SourceStatus sourceStatus) {
      return new Projection(sourceStatus, null, null);
    }
  }
}
