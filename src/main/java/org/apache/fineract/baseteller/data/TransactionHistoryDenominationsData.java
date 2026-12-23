package org.apache.fineract.baseteller.data;

import java.util.List;

public record TransactionHistoryDenominationsData(
    String historyId,
    boolean operationDenominationsSupported,
    List<TransactionHistoryDenominationLineData> operationDenominations,
    boolean changeDenominationsSupported,
    List<TransactionHistoryDenominationLineData> changeDenominations,
    List<TransactionHistoryDenominationLineData> receivedDenominations,
    List<TransactionHistoryDenominationLineData> deliveredDenominations,
    TransactionHistoryDenominationStatus denominationStatus,
    List<TransactionHistoryApplicableDenominationData> applicableDenominations) {
  public TransactionHistoryDenominationsData(
      String historyId,
      boolean operationDenominationsSupported,
      List<TransactionHistoryDenominationLineData> operationDenominations,
      boolean changeDenominationsSupported,
      List<TransactionHistoryDenominationLineData> changeDenominations,
      List<TransactionHistoryDenominationLineData> receivedDenominations,
      List<TransactionHistoryDenominationLineData> deliveredDenominations) {
    this(
        historyId,
        operationDenominationsSupported,
        operationDenominations,
        changeDenominationsSupported,
        changeDenominations,
        receivedDenominations,
        deliveredDenominations,
        null,
        List.of());
  }

  public TransactionHistoryDenominationsData(
      String historyId,
      boolean operationDenominationsSupported,
      List<TransactionHistoryDenominationLineData> operationDenominations,
      boolean changeDenominationsSupported,
      List<TransactionHistoryDenominationLineData> changeDenominations) {
    this(
        historyId,
        operationDenominationsSupported,
        operationDenominations,
        changeDenominationsSupported,
        changeDenominations,
        List.of(),
        List.of());
  }

  public TransactionHistoryDenominationsData with(
      TransactionHistoryDenominationStatus status,
      List<TransactionHistoryApplicableDenominationData> applicable) {
    return new TransactionHistoryDenominationsData(
        historyId,
        operationDenominationsSupported,
        operationDenominations,
        changeDenominationsSupported,
        changeDenominations,
        receivedDenominations,
        deliveredDenominations,
        status,
        applicable);
  }
}
