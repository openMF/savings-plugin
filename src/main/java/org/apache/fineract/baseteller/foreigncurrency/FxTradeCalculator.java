package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;

/** Money and denomination arithmetic of a trade. Nothing here reads or writes state. */
final class FxTradeCalculator {
  private FxTradeCalculator() {}

  record Settlement(BigDecimal amount, FxTradeData.Rounding rounding) {}

  /** The customer buys dollars in a sale: dollars leave the drawer and national cash enters. */
  static FxData.Direction direction(FxData.Operation operation, boolean usd) {
    return (operation == FxData.Operation.SALE) == usd
        ? FxData.Direction.OUTFLOW
        : FxData.Direction.INFLOW;
  }

  static BigDecimal rate(FxData.Operation operation, BigDecimal purchase, BigDecimal sale) {
    BigDecimal rate = operation == FxData.Operation.SALE ? sale : purchase;
    if (rate == null || rate.signum() <= 0)
      throw invalid("rate.invalid", "The activated rate for this operation must be positive.");
    return rate;
  }

  static BigDecimal usd(BigDecimal amount, FxData.Currency usd) {
    if (amount.stripTrailingZeros().scale() > usd.decimalPlaces())
      throw invalid("amount.precision", "USD amount exceeds the configured currency precision.");
    return amount.setScale(usd.decimalPlaces(), RoundingMode.UNNECESSARY);
  }

  /** Only the money is rounded, never the rate. */
  static Settlement settle(
      BigDecimal usd, BigDecimal rate, FxData.Currency quote, RoundingMode mode) {
    BigDecimal exact = usd.multiply(rate);
    BigDecimal amount = exact.setScale(quote.decimalPlaces(), mode);
    if (amount.signum() <= 0 || amount.compareTo(FxTradeValidation.AMOUNT_LIMIT) >= 0)
      throw invalid("amount.invalid", "The settled amount is outside the supported cash range.");
    return new Settlement(
        amount,
        new FxTradeData.Rounding(
            exact.stripTrailingZeros().scale() < 0
                ? exact.setScale(0, RoundingMode.UNNECESSARY)
                : exact.stripTrailingZeros(),
            quote.decimalPlaces(),
            mode.name()));
  }

  static FxData.CashLeg leg(
      List<FxData.Quantity> requested,
      List<FxData.Denomination> catalog,
      FxData.Currency currency,
      FxData.Direction direction) {
    var configured = new HashMap<String, FxData.Denomination>();
    catalog.forEach(d -> configured.put(d.id(), d));
    var lines = new ArrayList<FxData.CashLine>();
    BigDecimal total = BigDecimal.ZERO;
    for (var input : requested) {
      var d = configured.get(input.denominationId());
      long q = quantity(input.quantity());
      if (d == null || !d.currencyCode().equals(currency.code()))
        throw invalid(
            "denomination.unsupported",
            "Denomination is disabled, unknown or belongs to another currency.");
      if (q == 0) continue;
      if (direction == FxData.Direction.OUTFLOW && q > d.availableQuantity())
        throw invalid(
            "inventory.insufficient", "Insufficient recorded outgoing denomination inventory.");
      if (direction == FxData.Direction.INFLOW && d.availableQuantity() > Long.MAX_VALUE - q)
        throw invalid(
            "inventory.overflow", "Incoming quantity exceeds the supported inventory range.");
      BigDecimal amount = d.value().multiply(BigDecimal.valueOf(q));
      total = total.add(amount);
      decimal(total, false);
      lines.add(new FxData.CashLine(d.id(), currency.code(), d.type(), d.value(), q, amount));
    }
    if (total.signum() <= 0)
      throw invalid(
          "denominations.total", "Each currency must have a positive cash denomination total.");
    return new FxData.CashLeg(
        currency.code(),
        direction,
        total.setScale(currency.decimalPlaces(), RoundingMode.UNNECESSARY),
        List.copyOf(lines));
  }

  /** The breakdown of a currency must equal its amount to the last cent. */
  static void requireTotal(FxData.CashLeg leg, BigDecimal required) {
    BigDecimal difference = required.subtract(leg.denominationTotal());
    if (difference.signum() == 0) return;
    throw new GeneralPlatformDomainRuleException(
        "error.msg.base.teller.fx.denominations.mismatch",
        "The "
            + leg.currencyCode()
            + " denominations add up to "
            + leg.denominationTotal().toPlainString()
            + " but "
            + required.toPlainString()
            + " is required: "
            + difference.abs().toPlainString()
            + (difference.signum() > 0 ? " is missing." : " is left over."),
        leg.currencyCode(),
        required,
        leg.denominationTotal(),
        difference);
  }

  static List<FxTradeData.CurrencyMovement> generalTransaction(
      FxData.CashLeg usd, FxData.CashLeg quote) {
    return List.of(movement(quote), movement(usd));
  }

  private static FxTradeData.CurrencyMovement movement(FxData.CashLeg leg) {
    BigDecimal amount = leg.denominationTotal(), zero = BigDecimal.ZERO.setScale(amount.scale());
    BigDecimal in = leg.direction() == FxData.Direction.INFLOW ? amount : zero;
    BigDecimal out = leg.direction() == FxData.Direction.OUTFLOW ? amount : zero;
    return new FxTradeData.CurrencyMovement(
        leg.currencyCode(), in, zero, zero, in, out, zero, zero, out);
  }
}
