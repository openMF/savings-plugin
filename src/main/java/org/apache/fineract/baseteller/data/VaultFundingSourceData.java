/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.time.OffsetDateTime;

/**
 * A source vault openings can be funded from, and the GL account such an opening credits
 * (WEB-1747).
 */
public record VaultFundingSourceData(
    Long id,
    String name,
    Long glAccountId,
    String glAccountName,
    String glCode,
    boolean active,
    Long createdBy,
    OffsetDateTime createdOnUtc,
    Long updatedBy,
    OffsetDateTime updatedOnUtc) {}
