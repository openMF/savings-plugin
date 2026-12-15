/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.core.service.tenant.TenantDetailsService;
import org.apache.fineract.office.service.OfficeOperationalService;
import org.junit.jupiter.api.Test;

class OfficeReopeningSchedulerTest {

  @Test
  void invokesReopeningWithEachTenantsDayAndClearsTenantContext() {
    var tenants = mock(TenantDetailsService.class);
    var operations = mock(OfficeOperationalService.class);
    var first = mock(FineractPlatformTenant.class);
    var second = mock(FineractPlatformTenant.class);
    when(first.getTimezoneId()).thenReturn("UTC");
    when(second.getTimezoneId()).thenReturn("UTC");
    when(tenants.findAllTenants()).thenReturn(List.of(first, second));
    var scanned = new ArrayList<FineractPlatformTenant>();
    var reopened = new ArrayList<Long>();
    var days = new ArrayList<LocalDate>();
    when(operations.officesDueToReopen(any()))
        .thenAnswer(
            invocation -> {
              scanned.add(ThreadLocalContextUtil.getTenant());
              days.add(invocation.getArgument(0));
              return List.of(scanned.size() == 1 ? 23L : 45L);
            });
    doAnswer(
            invocation -> {
              int index = reopened.size();
              assertSame(scanned.get(index), ThreadLocalContextUtil.getTenant());
              assertEquals(days.get(index), invocation.getArgument(1));
              reopened.add(invocation.getArgument(0));
              return null;
            })
        .when(operations)
        .reopenIfDue(anyLong(), any());

    LocalDate before = LocalDate.now(ZoneOffset.UTC);
    new OfficeReopeningScheduler(tenants, operations).reopenScheduledOffices();
    LocalDate after = LocalDate.now(ZoneOffset.UTC);
    assertEquals(List.of(first, second), scanned);
    assertEquals(List.of(23L, 45L), reopened);
    days.forEach(day -> assertTrue(!day.isBefore(before) && !day.isAfter(after)));
    assertNull(ThreadLocalContextUtil.getTenant());
  }
}
