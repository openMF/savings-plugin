/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * The bill and coin mix an office's vault is usually opened with in one currency (WEB-1747).
 *
 * <p>{@code usable} is false when a denomination of the fund is no longer active in the catalog;
 * {@code amount} is then null and the cash allocation screen does not offer the fund.
 */
public record VaultStandardFundData(
    Long officeId,
    String officeName,
    String currencyCode,
    BigDecimal amount,
    List<CashAllocationHoldingData> denominations,
    boolean usable,
    Long updatedBy,
    OffsetDateTime updatedOnUtc) {}
