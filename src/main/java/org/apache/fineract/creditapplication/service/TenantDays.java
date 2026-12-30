/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;

/** Calendar days of the tenant, the ones its business date counts. */
public final class TenantDays {

  private TenantDays() {}

  /**
   * Calendar days from a recorded time to a date of the tenant; null when unknown or in the future.
   * An event in the evening in Mexico is already on the next day in UTC, so its date is the
   * tenant's. A time of exactly midnight UTC stands for a Fineract date without a time and keeps
   * that date.
   */
  public static Long between(final OffsetDateTime from, final LocalDate to) {
    if (from == null || to == null) {
      return null;
    }
    final OffsetDateTime utc = from.withOffsetSameInstant(ZoneOffset.UTC);
    final LocalDate date =
        utc.toLocalTime().equals(LocalTime.MIDNIGHT)
            ? utc.toLocalDate()
            : utc.atZoneSameInstant(zone()).toLocalDate();
    return date.isAfter(to) ? null : ChronoUnit.DAYS.between(date, to);
  }

  /** The instant a date of the tenant starts, comparable with UTC event times. */
  static OffsetDateTime startOf(final LocalDate date) {
    return date == null
        ? null
        : date.atStartOfDay(zone()).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
  }

  private static ZoneId zone() {
    final var tenant = ThreadLocalContextUtil.getTenant();
    return tenant == null || StringUtils.isBlank(tenant.getTimezoneId())
        ? ZoneOffset.UTC
        : ZoneId.of(tenant.getTimezoneId());
  }
}
