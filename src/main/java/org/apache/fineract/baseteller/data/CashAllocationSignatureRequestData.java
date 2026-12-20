/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * A request for the second signature of a cash allocation (WEB-1747), as the initiator and the
 * chosen signer see it. {@code status} is PENDING, APPROVED, REJECTED, CANCELLED, USED or EXPIRED.
 * The signer reviews the allocation from these fields before approving it.
 */
public record CashAllocationSignatureRequestData(
    Long id,
    String status,
    CashAllocationType operationType,
    Long officeId,
    String officeName,
    LocalDate businessDate,
    String currencyCode,
    BigDecimal amount,
    Long sourceCashierId,
    Long destinationCashierId,
    String note,
    Long fundingSourceId,
    String fundingSourceName,
    List<CashAllocationHoldingData> denominations,
    Long initiatorId,
    String initiatorName,
    Long signerId,
    String signerName,
    String signerRole,
    OffsetDateTime createdOnUtc,
    OffsetDateTime expiresOnUtc,
    OffsetDateTime decidedOnUtc) {}
