/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** The most cash an office's vault may be opened with in one currency (WEB-1747). */
public record VaultLimitData(
    Long officeId,
    String officeName,
    String currencyCode,
    BigDecimal limitAmount,
    Long updatedBy,
    OffsetDateTime updatedOnUtc) {}
