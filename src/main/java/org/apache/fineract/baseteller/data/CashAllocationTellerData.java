package org.apache.fineract.baseteller.data;

/** An active teller (cash register) with no cashier assigned for the business date. */
public record CashAllocationTellerData(Long tellerId, String tellerName) {}
