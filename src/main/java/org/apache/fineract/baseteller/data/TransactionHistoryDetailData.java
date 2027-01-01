package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

public record TransactionHistoryDetailData(
    String historyId,
    OffsetDateTime transactionDate,
    TransactionHistoryClientData client,
    String operation,
    String concept,
    String reference,
    TransactionHistoryTellerData teller,
    String status,
    String currencyCode,
    Integer decimalPlaces,
    BigDecimal cashReceived,
    BigDecimal checksReceived,
    BigDecimal change,
    BigDecimal adjustment,
    BigDecimal total,
    TransactionHistoryCancellationData cancellation,
    boolean receiptSupported,
    TransactionHistoryForeignCurrencyData foreignCurrency) {
  public TransactionHistoryDetailData(
      String historyId,
      OffsetDateTime transactionDate,
      TransactionHistoryClientData client,
      String operation,
      String concept,
      String reference,
      TransactionHistoryTellerData teller,
      String status,
      String currencyCode,
      Integer decimalPlaces,
      BigDecimal cashReceived,
      BigDecimal checksReceived,
      BigDecimal change,
      BigDecimal adjustment,
      BigDecimal total,
      TransactionHistoryCancellationData cancellation,
      boolean receiptSupported) {
    this(
        historyId,
        transactionDate,
        client,
        operation,
        concept,
        reference,
        teller,
        status,
        currencyCode,
        decimalPlaces,
        cashReceived,
        checksReceived,
        change,
        adjustment,
        total,
        cancellation,
        receiptSupported,
        null);
  }
}
