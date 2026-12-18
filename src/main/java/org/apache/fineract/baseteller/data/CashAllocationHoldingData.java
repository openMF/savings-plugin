package org.apache.fineract.baseteller.data;

/** Pieces of one denomination physically held, as recorded by completed cash operations. */
public record CashAllocationHoldingData(String denominationId, long quantity) {}
