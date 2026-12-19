package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * {@code fundingSourceId} is optional and only for a vault opening: the source its cash comes from
 * (WEB-1747). Without one the opening credits the opening balances contra mapping, as before.
 * {@code signatureNumber} is the second person's signature of this exact request; it is required
 * when dual control is enabled. {@code signatureRequestId} is the alternative: a signature request
 * the second person approved from their own session.
 */
public record CashAllocationRequest(
    String idempotencyKey,
    CashAllocationType operationType,
    Long officeId,
    Long sourceCashierId,
    Long destinationCashierId,
    LocalDate businessDate,
    String currencyCode,
    BigDecimal amount,
    List<BaseTellerDenominationData> denominations,
    String note,
    Long fundingSourceId,
    String signatureNumber,
    Long signatureRequestId) {}
