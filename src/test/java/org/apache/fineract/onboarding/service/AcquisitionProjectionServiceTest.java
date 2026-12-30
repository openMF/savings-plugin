/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.apache.fineract.onboarding.service.AcquisitionFixtures.NOW;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.SCOPE;
import static org.apache.fineract.onboarding.service.AcquisitionFixtures.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.SourceStatus;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.AccountScope;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class AcquisitionProjectionServiceTest {

  @Test
  void acceptsTheOnlyOpportunityLinkedToTheAccount() {
    final var projection = assess(opportunity().build());

    assertEquals(SourceStatus.AVAILABLE, projection.sourceStatus());
    assertNotNull(projection.snapshot());
  }

  @Test
  void anOpportunityOfAnotherTenantClientOrAccountIsNotLinked() {
    for (Snapshot foreign :
        List.of(
            opportunity().account(new AccountScope("tenant-b", 10L, 20L)).build(),
            opportunity().linkedMifosClientId(11L).build(),
            opportunity().linkedMifosClientId(null).build(),
            opportunity().linkedSavingsAccountId(21L).build(),
            // The latest Opportunity of the client is not assumed to belong to this account.
            opportunity().linkedSavingsAccountId(null).build(),
            opportunity().applicationId(" ").build(),
            opportunity().idHash(null).build())) {
      final var projection = assess(foreign);
      assertEquals(SourceStatus.NOT_LINKED, projection.sourceStatus());
      assertNull(projection.snapshot());
    }
    assertEquals(SourceStatus.NOT_LINKED, assess().sourceStatus());
  }

  @Test
  void severalOpportunitiesOfTheAccountAreAmbiguousRatherThanGuessed() {
    final var projection =
        assess(opportunity().build(), opportunity().applicationId("SOL-26-05032").build());

    assertEquals(SourceStatus.AMBIGUOUS, projection.sourceStatus());
    assertNull(projection.snapshot());
  }

  @Test
  void aProjectionOlderThanOneMinuteIsStaleAndKeepsOnlyItsTime() {
    final Instant minuteAgo = NOW.minusSeconds(60);
    assertEquals(
        SourceStatus.AVAILABLE, assess(opportunity().observedAt(minuteAgo).build()).sourceStatus());

    final var stale = assess(opportunity().observedAt(minuteAgo.minusMillis(1)).build());
    assertEquals(SourceStatus.STALE, stale.sourceStatus());
    assertEquals(minuteAgo.minusMillis(1), stale.observedAt());
    assertNull(stale.snapshot());

    assertEquals(
        SourceStatus.UNAVAILABLE, assess(opportunity().observedAt(null).build()).sourceStatus());
    assertEquals(
        SourceStatus.UNAVAILABLE,
        assess(opportunity().observedAt(NOW.plusSeconds(1)).build()).sourceStatus());
  }

  @Test
  void readsTheAccountOfTheAuthenticatedTenantAndReportsOutages() {
    @SuppressWarnings("unchecked")
    final ObjectProvider<AcquisitionProjectionReader> readers = mock(ObjectProvider.class);
    final var reader = mock(AcquisitionProjectionReader.class);
    final var tenant = mock(FineractPlatformTenant.class);
    final var previous = ThreadLocalContextUtil.getTenant();
    final var service = new AcquisitionProjectionService(readers);
    try {
      ThreadLocalContextUtil.setTenant(tenant);
      when(tenant.getTenantIdentifier()).thenReturn("tenant-a");
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(10L, 20L).sourceStatus());

      when(readers.getIfAvailable()).thenReturn(reader);
      ThreadLocalContextUtil.setTenant(null);
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(10L, 20L).sourceStatus());
      verifyNoInteractions(reader);

      ThreadLocalContextUtil.setTenant(tenant);
      when(reader.find(SCOPE))
          .thenReturn(List.of(opportunity().observedAt(Instant.now()).build()))
          .thenThrow(new EnrollmentProjectionReader.UnavailableException());
      assertEquals(SourceStatus.AVAILABLE, service.retrieve(10L, 20L).sourceStatus());
      assertEquals(SourceStatus.UNAVAILABLE, service.retrieve(10L, 20L).sourceStatus());
      verify(reader, org.mockito.Mockito.times(2)).find(SCOPE);
    } finally {
      ThreadLocalContextUtil.setTenant(previous);
    }
  }

  private static AcquisitionFixtures.SnapshotBuilder opportunity() {
    return snapshot(PipelineState.UNDER_VERIFICATION);
  }

  private static AcquisitionProjectionService.Projection assess(final Snapshot... found) {
    return AcquisitionProjectionService.assess(SCOPE, List.of(found), NOW);
  }
}
