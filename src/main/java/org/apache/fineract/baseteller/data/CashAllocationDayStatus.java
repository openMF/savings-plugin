package org.apache.fineract.baseteller.data;

/** Where a cashier's drawer stands for the business date and currency of a cash allocation. */
public enum CashAllocationDayStatus {
  /** No completed allocation has opened the drawer yet; the next one opens it. */
  NOT_SUPPLIED,
  /** A completed allocation opened the drawer; further allocations today are top-ups. */
  SUPPLIED,
  /** The drawer is reconciled; nothing can be allocated to or from it today. */
  CLOSED
}
