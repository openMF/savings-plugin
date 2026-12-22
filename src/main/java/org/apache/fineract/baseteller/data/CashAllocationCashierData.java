package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * An active cashier in the cash allocation context.
 *
 * <p>Day fields are null when the context has no selected currency. {@code suppliedAmount} is null
 * when the drawer received no allocation today. {@code holdings} is returned only for head-cashier
 * sources and is null when their denomination composition is unknown; null never means zero. {@code
 * previousUnclosedBusinessDate} is the oldest closing that blocks a new opening.
 */
public record CashAllocationCashierData(
    Long cashierId,
    Long tellerId,
    String tellerName,
    Long staffId,
    String cashierName,
    boolean headCashierSource,
    BigDecimal currentBalance,
    CashAllocationDayStatus dayStatus,
    BigDecimal suppliedAmount,
    List<CashAllocationHoldingData> holdings,
    LocalDate previousUnclosedBusinessDate) {}
