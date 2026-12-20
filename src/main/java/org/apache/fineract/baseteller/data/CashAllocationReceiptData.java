package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * {@code opening} is true when this allocation opened the destination for the day, false for a
 * top-up of a drawer that was already open (WEB-1747).
 *
 * <p>{@code vaultLimit} is set only on a vault opening: the limit the opening was checked against,
 * or null when the office and currency had no limit. {@code fundingSourceId} is the source a vault
 * opening is funded from, or null when it used the opening balances contra mapping; {@code
 * fundingGlAccountId} is the account the opening credited from it, and {@code source} its name.
 * {@code signatures} lists who signed: the initiator, then the second signer when there was one.
 */
public record CashAllocationReceiptData(
    Long id,
    String reference,
    CashAllocationType operationType,
    CashManagementStatus status,
    LocalDate businessDate,
    Long officeId,
    String officeName,
    Long initiatedBy,
    String initiatedByUsername,
    Long sourceCashierId,
    String source,
    Long destinationCashierId,
    String destination,
    String currencyCode,
    BigDecimal totalAmount,
    BigDecimal sourceBalanceBefore,
    BigDecimal sourceBalanceAfter,
    BigDecimal destinationBalanceBefore,
    BigDecimal destinationBalanceAfter,
    Long sourceCashierTransactionId,
    Long destinationCashierTransactionId,
    String accountingTransactionId,
    String note,
    OffsetDateTime createdOn,
    OffsetDateTime completedOn,
    List<CashAllocationDenominationData> denominations,
    boolean opening,
    BigDecimal vaultLimit,
    Long fundingSourceId,
    Long fundingGlAccountId,
    List<CashAllocationSignerData> signatures) {}
