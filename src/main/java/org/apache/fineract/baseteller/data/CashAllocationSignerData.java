/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.time.OffsetDateTime;

/**
 * One signature on a cash allocation (WEB-1747). {@code role} is CUSTODIAN for both custodians of a
 * vault opening, DELIVERER for the person handing over drawer cash and RECEIVER for the receiving
 * cashier.
 */
public record CashAllocationSignerData(
    String role, Long userId, String displayName, OffsetDateTime signedOnUtc) {}
