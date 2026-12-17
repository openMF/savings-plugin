/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;

/**
 * The recorded deposit or investment offer made when commitments consume at least 30% of income.
 * Recording it is the orchestrator's job; Mifos only exposes it and never opens an account.
 */
public record CreditOriginationOfferEventData(
    OffsetDateTime occurredOn,
    String source,
    String sourceReference,
    String offerType,
    Long actorId,
    String actorName) {}
