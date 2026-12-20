/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * Aging of the current stage. Since v1.3 it is measured from the last recorded action (UTC date of
 * the latest stage event, score evidence, Fineract lifecycle date or Twenty CRM timeline action) to
 * the tenant business date. trafficLight is NONE (same day), YELLOW (1-5 days), ORANGE (6-10 days),
 * RED (more than 10 days), UNKNOWN or NOT_APPLICABLE. Status is ON_TIME, STALLED (more than
 * thresholdDays, i.e. orange or red), UNKNOWN (no or future action evidence) or NOT_APPLICABLE
 * (servicing or inactive applications). enteredOn and daysInStage still report the stage entry.
 */
public record CreditOriginationAgingData(
    String stage,
    OffsetDateTime enteredOn,
    String enteredOnSource,
    LocalDate businessDate,
    Long daysInStage,
    String status,
    int thresholdDays,
    String unit,
    OffsetDateTime lastActionOn,
    String lastActionSource,
    Long daysSinceLastAction,
    String trafficLight,
    int inactiveThresholdDays) {}
