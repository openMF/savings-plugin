package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Authoritative context for the cash allocation screen.
 *
 * <p>{@code vaultOpenedToday} and {@code vaultHoldings} are null when no currency is selected.
 * {@code vaultHoldings} is also null when the recorded composition does not reconcile with the
 * vault balance; null never means zero. {@code vaultLimit} is the most the vault may be opened with
 * for the office and currency, or null when no currency is selected or no limit is set. {@code
 * standardFund} is the mix the opening count can be filled with, null when none is set or it is no
 * longer usable. {@code fundingSources} are the active sources an opening can be funded from.
 * {@code signatureRequired} tells whether dual control is enabled; {@code custodians} are the users
 * who can sign a vault opening of the office as its second custodian.
 */
public record CashAllocationContextData(
    LocalDate businessDate,
    Long officeId,
    String officeName,
    String currencyCode,
    BigDecimal vaultBalance,
    List<CashAllocationCurrencyData> currencies,
    List<CashAllocationCashierData> cashiers,
    Boolean vaultOpenedToday,
    List<CashAllocationHoldingData> vaultHoldings,
    List<CashAllocationTellerData> unassignedTellers,
    BigDecimal vaultLimit,
    CashAllocationStandardFundData standardFund,
    List<CashAllocationFundingSourceData> fundingSources,
    boolean signatureRequired,
    List<CashAllocationCustodianData> custodians) {}
