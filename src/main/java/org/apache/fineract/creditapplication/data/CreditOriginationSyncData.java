/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;

/**
 * Freshness of the Twenty CRM projection. status is AVAILABLE, MISSING (no verified correlation),
 * STALE (observed more than maxAgeSeconds ago, so it is not used) or UNAVAILABLE (no adapter or the
 * adapter failed). observedAt is the oldest observation time among the snapshots used.
 */
public record CreditOriginationSyncData(
    String source, String status, OffsetDateTime observedAt, int maxAgeSeconds, long staleCount) {}
