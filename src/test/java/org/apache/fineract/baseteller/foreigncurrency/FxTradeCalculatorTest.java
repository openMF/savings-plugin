package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxData.Direction.*;
import static org.apache.fineract.baseteller.foreigncurrency.FxData.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** The specification's amounts and the rules that keep cash, rate and denominations consistent. */
class FxTradeCalculatorTest {
  private static final FxData.Currency USD = new FxData.Currency("USD", "US Dollar", 2);
  private static final FxData.Currency MXN = new FxData.Currency("MXN", "Mexican Peso", 2);
  private static final BigDecimal PURCHASE_RATE = n("17.8000"), SALE_RATE = n("18.6000");

  private static BigDecimal n(String value) {
    return new BigDecimal(value);
  }

  private static FxData.Denomination cash(String currency, String value, long available) {
    return new FxData.Denomination(
        currency + "-" + value, currency, "BANKNOTE", n(value).setScale(2), available);
  }

  private static FxData.Quantity line(String id, long quantity) {
    return new FxData.Quantity(id, BigDecimal.valueOf(quantity));
  }

  private static GeneralPlatformDomainRuleException refused(String code, Executable action) {
    var e = assertThrows(GeneralPlatformDomainRuleException.class, action);
    assertEquals("error.msg.base.teller.fx." + code, e.getGlobalisationMessageCode());
    return e;
  }

  @Test
  void aSaleDeliversDollarsAndAPurchaseReceivesThem() {
    assertEquals(OUTFLOW, FxTradeCalculator.direction(SALE, true));
    assertEquals(INFLOW, FxTradeCalculator.direction(SALE, false));
    assertEquals(INFLOW, FxTradeCalculator.direction(PURCHASE, true));
    assertEquals(OUTFLOW, FxTradeCalculator.direction(PURCHASE, false));
  }

  @Test
  void eachOperationUsesItsOwnSideOfTheRate() {
    assertEquals(SALE_RATE, FxTradeCalculator.rate(SALE, PURCHASE_RATE, SALE_RATE));
    assertEquals(PURCHASE_RATE, FxTradeCalculator.rate(PURCHASE, PURCHASE_RATE, SALE_RATE));
    refused("rate.invalid", () -> FxTradeCalculator.rate(SALE, PURCHASE_RATE, null));
    refused("rate.invalid", () -> FxTradeCalculator.rate(PURCHASE, BigDecimal.ZERO, SALE_RATE));
  }

  @Test
  void specificationFixturesSettleExactly() {
    var sale = FxTradeCalculator.settle(n("350.00"), SALE_RATE, MXN, RoundingMode.HALF_EVEN);
    assertEquals(n("6510.00"), sale.amount());
    assertEquals(new FxTradeData.Rounding(n("6510"), 2, "HALF_EVEN"), sale.rounding());
    var purchase =
        FxTradeCalculator.settle(n("485.00"), PURCHASE_RATE, MXN, RoundingMode.HALF_EVEN);
    assertEquals(n("8633.00"), purchase.amount());
  }

  @Test
  void onlyTheSettledMoneyIsRoundedAndTheExactProductIsKept() {
    BigDecimal rate = n("18.654321000001");
    var down = FxTradeCalculator.settle(n("1.25"), rate, MXN, RoundingMode.DOWN);
    var up = FxTradeCalculator.settle(n("1.25"), rate, MXN, RoundingMode.UP);
    assertEquals(n("23.31"), down.amount());
    assertEquals(n("23.32"), up.amount());
    assertEquals(n("23.31790125000125"), down.rounding().exactAmount());
    assertEquals(down.rounding().exactAmount(), up.rounding().exactAmount());
    // 0.125 sits exactly between two cents, where the tenant's mode decides.
    assertEquals(
        n("0.12"),
        FxTradeCalculator.settle(n("0.25"), n("0.5"), MXN, RoundingMode.HALF_EVEN).amount());
    assertEquals(
        n("0.13"),
        FxTradeCalculator.settle(n("0.25"), n("0.5"), MXN, RoundingMode.HALF_UP).amount());
    var yen = new FxData.Currency("JPY", "Yen", 0);
    assertEquals(
        n("16"), FxTradeCalculator.settle(n("1"), n("15.5"), yen, RoundingMode.HALF_UP).amount());
  }

  @Test
  void amountsOutsideTheSupportedRangeOrPrecisionAreRefusedInsteadOfRounded() {
    assertEquals(n("350.00"), FxTradeCalculator.usd(n("350"), USD));
    assertEquals(n("350.00"), FxTradeCalculator.usd(n("350.000"), USD));
    refused("amount.precision", () -> FxTradeCalculator.usd(n("350.001"), USD));
    refused(
        "amount.invalid",
        () -> FxTradeCalculator.settle(n("0.01"), n("0.1"), MXN, RoundingMode.HALF_EVEN));
    refused(
        "amount.invalid",
        () ->
            FxTradeCalculator.settle(
                n("9999999999999.99"), SALE_RATE, MXN, RoundingMode.HALF_EVEN));
  }

  @Test
  void aBreakdownMustEqualItsAmountAndTheErrorNamesTheDifference() {
    var catalog =
        List.of(
            cash("MXN", "500", 20),
            cash("MXN", "100", 5),
            cash("MXN", "20", 5),
            cash("MXN", "10", 5),
            cash("MXN", "2", 5),
            cash("MXN", "1", 5));
    var complete =
        FxTradeCalculator.leg(
            List.of(
                line("MXN-500", 17),
                line("MXN-100", 1),
                line("MXN-20", 1),
                line("MXN-10", 1),
                line("MXN-2", 1),
                line("MXN-1", 1)),
            catalog,
            MXN,
            OUTFLOW);
    assertDoesNotThrow(() -> FxTradeCalculator.requireTotal(complete, n("8633.00")));
    var partial =
        FxTradeCalculator.leg(
            List.of(line("MXN-500", 17), line("MXN-100", 1), line("MXN-20", 1)),
            catalog,
            MXN,
            OUTFLOW);
    assertEquals(n("8620.00"), partial.denominationTotal());
    var missing =
        refused(
            "denominations.mismatch", () -> FxTradeCalculator.requireTotal(partial, n("8633.00")));
    assertEquals(
        "The MXN denominations add up to 8620.00 but 8633.00 is required: 13.00 is missing.",
        missing.getDefaultUserMessage());
    assertTrue(
        refused(
                "denominations.mismatch",
                () -> FxTradeCalculator.requireTotal(partial, n("8600.00")))
            .getDefaultUserMessage()
            .endsWith("20.00 is left over."));
  }

  @Test
  void linesKeepTheCatalogValueAndSkipWhatWasNotCounted() {
    var catalog = List.of(cash("USD", "100", 3), cash("USD", "20", 2), cash("USD", "0.25", 4));
    var leg =
        FxTradeCalculator.leg(
            List.of(line("USD-100", 3), line("USD-20", 0), line("USD-0.25", 2)),
            catalog,
            USD,
            OUTFLOW);
    assertEquals(
        List.of(
            new FxData.CashLine("USD-100", "USD", "BANKNOTE", n("100.00"), 3, n("300.00")),
            new FxData.CashLine("USD-0.25", "USD", "BANKNOTE", n("0.25"), 2, n("0.50"))),
        leg.denominations());
    assertEquals(n("300.50"), leg.denominationTotal());
    assertEquals(OUTFLOW, leg.direction());
  }

  @Test
  void outgoingStockIsRequiredAndCurrenciesCannotBeMixed() {
    var catalog = List.of(cash("USD", "100", 1));
    var two = List.of(line("USD-100", 2));
    refused("inventory.insufficient", () -> FxTradeCalculator.leg(two, catalog, USD, OUTFLOW));
    assertEquals(n("200.00"), FxTradeCalculator.leg(two, catalog, USD, INFLOW).denominationTotal());
    refused("denomination.unsupported", () -> FxTradeCalculator.leg(two, catalog, MXN, INFLOW));
    refused(
        "denomination.unsupported",
        () -> FxTradeCalculator.leg(List.of(line("disabled", 1)), catalog, USD, INFLOW));
    refused(
        "denominations.total",
        () -> FxTradeCalculator.leg(List.of(line("USD-100", 0)), catalog, USD, INFLOW));
  }

  @Test
  void incomingOverflowIsRejectedWithoutTruncation() {
    refused(
        "inventory.overflow",
        () ->
            FxTradeCalculator.leg(
                List.of(line("USD-1", 1)), List.of(cash("USD", "1", Long.MAX_VALUE)), USD, INFLOW));
  }

  @Test
  void theGeneralTransactionShowsEachCurrencyApartWithoutChecksOrVouchers() {
    var usd =
        FxTradeCalculator.leg(
            List.of(line("USD-50", 7)), List.of(cash("USD", "50", 9)), USD, OUTFLOW);
    var mxn =
        FxTradeCalculator.leg(
            List.of(line("MXN-10", 651)), List.of(cash("MXN", "10", 0)), MXN, INFLOW);
    BigDecimal zero = n("0.00"), pesos = n("6510.00"), dollars = n("350.00");
    assertEquals(
        List.of(
            new FxTradeData.CurrencyMovement(
                "MXN", pesos, zero, zero, pesos, zero, zero, zero, zero),
            new FxTradeData.CurrencyMovement(
                "USD", zero, zero, zero, zero, dollars, zero, zero, dollars)),
        FxTradeCalculator.generalTransaction(usd, mxn));
  }
}
