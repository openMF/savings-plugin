/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.util.List;

/**
 * The standard fund the cash allocation screen can fill a vault opening with: its total and its
 * denominations in catalog order (WEB-1747).
 */
public record CashAllocationStandardFundData(
    BigDecimal amount, List<CashAllocationHoldingData> denominations) {}
