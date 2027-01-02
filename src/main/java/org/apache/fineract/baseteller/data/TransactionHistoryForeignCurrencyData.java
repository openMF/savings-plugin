package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;

/**
 * Both currencies of a foreign currency trade. They are separate amounts with opposite directions
 * ({@code INFLOW} or {@code OUTFLOW} of the drawer) and must never be added together.
 */
public record TransactionHistoryForeignCurrencyData(
    String operation,
    String baseCurrency,
    BigDecimal baseAmount,
    String baseDirection,
    String quoteCurrency,
    BigDecimal quoteAmount,
    String quoteDirection,
    BigDecimal appliedRate,
    String reference) {}
