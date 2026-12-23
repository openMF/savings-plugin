package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;

/** A catalog denomination that was available when the transaction took place. */
public record TransactionHistoryApplicableDenominationData(
    String currencyCode,
    String denominationId,
    BigDecimal denominationValue,
    String denominationType) {}
