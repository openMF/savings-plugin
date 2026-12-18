package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * {@code opening} is true when this allocation opens the destination for the day, false for a
 * top-up of a drawer that is already open (WEB-1747).
 *
 * <p>{@code vaultLimit} is set only on a vault opening: the limit the opening was checked against,
 * or null when the office and currency had no limit. {@code fundingSourceId} is the source a vault
 * opening is funded from, or null when it used the opening balances contra mapping.
 *
 * <p>{@code signatureRequired} tells whether the allocation needs a second signature, {@code
 * signatureRole} who gives it (CUSTODIAN or RECEIVER), and {@code cosigner} who signed, when the
 * preview was sent with a valid signature number.
 */
public record CashAllocationPreviewData(
    CashAllocationType operationType,
    LocalDate businessDate,
    Long officeId,
    String currencyCode,
    String source,
    String destination,
    BigDecimal cashInflow,
    BigDecimal cashOutflow,
    BigDecimal checksInflow,
    BigDecimal checksOutflow,
    BigDecimal vouchersInflow,
    BigDecimal vouchersOutflow,
    BigDecimal authoritativeTotal,
    List<CashAllocationDenominationData> denominations,
    boolean opening,
    BigDecimal vaultLimit,
    Long fundingSourceId,
    boolean signatureRequired,
    String signatureRole,
    CashAllocationSignerData cosigner) {}
