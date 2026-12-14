package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.util.List;

/**
 * One account in the customer position. {@code accountType}, {@code depositEligible} and {@code
 * depositRestrictions} were added by WEB-1566: only active, unblocked savings deposit accounts are
 * teller deposit targets; fixed and recurring deposits and loans are shown for information.
 */
public record BaseTellerAccountSummaryData(
    Long accountId,
    String accountNo,
    Long productId,
    String productName,
    String currencyCode,
    String status,
    BigDecimal balance,
    String accountType,
    Boolean depositEligible,
    List<String> depositRestrictions) {}
