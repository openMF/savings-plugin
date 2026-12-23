package org.apache.fineract.baseteller.data;

/** How much of a transaction's physical cash its recorded denominations explain. */
public enum TransactionHistoryDenominationStatus {
  /** The recorded lines add up to the stored cash amount: any other denomination was not used. */
  COMPLETE,
  /** Lines were recorded, but they do not add up to the stored cash amount. */
  PARTIAL,
  /** Physical cash moved, but no denomination was recorded. */
  NOT_RECORDED,
  /** The transaction moved no physical cash. */
  NOT_APPLICABLE
}
