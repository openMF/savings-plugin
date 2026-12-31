/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TenantDaysTest {

  @AfterEach
  void clearTenant() {
    ThreadLocalContextUtil.reset();
  }

  @ParameterizedTest
  @CsvSource({
    // 19:00 in Mexico, already the next day in UTC.
    "America/Mexico_City, 2026-12-11T01:00:00Z, 2026-12-10, 0",
    "America/Mexico_City, 2026-12-11T01:00:00Z, 2026-12-20, 10",
    "America/Mexico_City, 2026-12-11T01:00:00Z, 2026-12-21, 11",
    // 00:05 in India, still the previous day in UTC.
    "Asia/Kolkata, 2026-12-30T18:35:00Z, 2026-12-31, 0",
    // A Fineract date without a time keeps its date everywhere.
    "America/Mexico_City, 2026-12-10T00:00:00Z, 2026-12-10, 0",
    "America/Mexico_City, 2026-12-10T00:00:00Z, 2026-12-20, 10",
    "Asia/Kolkata, 2026-12-10T00:00:00Z, 2026-12-20, 10"
  })
  void countsTheCalendarDaysOfTheTenant(
      final String zone, final OffsetDateTime from, final LocalDate to, final long days) {
    ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "T", zone, null));

    assertEquals(days, TenantDays.between(from, to));
  }

  @Test
  void anUnknownOrFutureTimeHasNoDays() {
    final OffsetDateTime time = OffsetDateTime.parse("2026-12-11T09:00:00Z");

    assertNull(TenantDays.between(null, LocalDate.of(2026, 12, 10)));
    assertNull(TenantDays.between(time, null));
    assertNull(TenantDays.between(time, LocalDate.of(2026, 12, 10)));
    assertEquals(1, TenantDays.between(time, LocalDate.of(2026, 12, 12)));
  }
}
