/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Aging;

/**
 * Aging from the most recent recorded relevant action, never from a registration, submission,
 * disbursement or stage-entry date. Days are calendar days from the action's UTC date to the tenant
 * business date, the convention of the WEB-1669 origination board; the proposed business-hour SLA
 * is not defined and is not applied.
 */
final class FinancialPanelAging {

  static final String NONE = "NONE";
  static final String YELLOW = "YELLOW";
  static final String ORANGE = "ORANGE";
  static final String RED = "RED";
  static final String UNKNOWN = "UNKNOWN";
  static final String NOT_APPLICABLE = "NOT_APPLICABLE";
  static final String BASIS = "LAST_RECORDED_ACTION";
  static final String UNIT = "CALENDAR_DAYS";
  static final int YELLOW_MAX_DAYS = 5;
  static final int INACTIVE_THRESHOLD_DAYS = 10;

  static final String NO_RECORDED_ACTION = "NO_RECORDED_ACTION";
  static final String FUTURE_ACTION = "ACTION_AFTER_BUSINESS_DATE";
  static final String NO_COLLECTION_ACTION = "NO_COLLECTION_ACTION_RECORDED";

  private FinancialPanelAging() {}

  /** The aging of a pending task whose latest recorded action is lastActionOn. */
  static Aging of(
      final OffsetDateTime lastActionOn, final LocalDate businessDate, final String missingReason) {
    if (lastActionOn == null) {
      return new Aging(null, UNKNOWN, BASIS, UNIT, missingReason);
    }
    final Long days = days(lastActionOn, businessDate);
    if (days == null) {
      return new Aging(null, UNKNOWN, BASIS, UNIT, FUTURE_ACTION);
    }
    return new Aging(days, trafficLight(days), BASIS, UNIT, null);
  }

  /** A task without a pending activity keeps its inactivity but is not aged. */
  static Aging notApplicable(final OffsetDateTime lastActionOn, final LocalDate businessDate) {
    return new Aging(days(lastActionOn, businessDate), NOT_APPLICABLE, BASIS, UNIT, null);
  }

  /** 0 days NONE (neutral), 1-5 YELLOW, 6-10 ORANGE, more than 10 RED. */
  static String trafficLight(final long days) {
    if (days <= 0) {
      return NONE;
    }
    if (days <= YELLOW_MAX_DAYS) {
      return YELLOW;
    }
    return days <= INACTIVE_THRESHOLD_DAYS ? ORANGE : RED;
  }

  /**
   * Calendar days between the UTC date of from and the business date; null if unknown or future.
   */
  static Long days(final OffsetDateTime from, final LocalDate businessDate) {
    if (from == null || businessDate == null) {
      return null;
    }
    final LocalDate date = from.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
    return date.isAfter(businessDate) ? null : ChronoUnit.DAYS.between(date, businessDate);
  }
}
