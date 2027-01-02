package org.apache.fineract.baseteller.foreigncurrency;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;

/** Requests, previews and completed records of cash trades in US dollars. */
public final class FxTradeData {
  private FxTradeData() {}

  public record QuoteRequest(BigDecimal usdAmount) {}

  /**
   * What the teller captured. A preview has no previewToken and no idempotencyKey; an execution
   * needs both and repeats every other value of the reviewed preview.
   */
  public record TradeRequest(
      Long clientId,
      Long identifierId,
      Long identificationTypeId,
      String identificationReference,
      String reference,
      String quoteCurrency,
      BigDecimal usdAmount,
      Long rateId,
      List<FxData.Quantity> usdDenominations,
      List<FxData.Quantity> quoteDenominations,
      String previewToken,
      String idempotencyKey) {}

  /** The published revision pinned to the teller's session, and the side of it that applies. */
  public record Rate(
      Long rateId,
      Long activationId,
      long version,
      BigDecimal appliedRate,
      String publishedAt,
      String activatedAt) {}

  /** How the settled amount was derived from dollars and rate. */
  public record Rounding(BigDecimal exactAmount, int decimalPlaces, String mode) {}

  public record Quote(
      FxData.Operation operation,
      String businessDate,
      Cashier cashier,
      Rate rate,
      String baseCurrency,
      BigDecimal usdAmount,
      FxData.Direction usdDirection,
      String quoteCurrency,
      BigDecimal quoteAmount,
      FxData.Direction quoteDirection,
      Rounding rounding,
      BigDecimal maximumUsdAmount) {}

  public record Identification(Long identifierId, String type, String maskedReference) {}

  /** One currency of the general transaction. Checks and vouchers are always zero. */
  public record CurrencyMovement(
      String currencyCode,
      BigDecimal cashInflow,
      BigDecimal checkInflow,
      BigDecimal voucherInflow,
      BigDecimal totalInflow,
      BigDecimal cashOutflow,
      BigDecimal checkOutflow,
      BigDecimal voucherOutflow,
      BigDecimal totalOutflow) {}

  public record TradePreview(
      FxData.Operation operation,
      String status,
      boolean executable,
      String previewToken,
      String expiresAt,
      FxData.Customer customer,
      Identification identification,
      String reference,
      Cashier cashier,
      Long operatorId,
      String businessDate,
      Rate rate,
      String baseCurrency,
      BigDecimal usdAmount,
      String quoteCurrency,
      BigDecimal quoteAmount,
      Rounding rounding,
      FxData.CashLeg usdCash,
      FxData.CashLeg quoteCash,
      List<CurrencyMovement> generalTransaction) {}

  /** Native records behind one currency of the trade. */
  public record Posting(
      String currencyCode,
      FxData.Direction direction,
      Long cashierTransactionId,
      String accountingTransactionId) {}

  /** The completed trade. This same document is persisted as its only receipt. */
  public record Trade(
      Long id,
      String folio,
      FxData.Operation operation,
      String status,
      String institution,
      FxData.Customer customer,
      Identification identification,
      String reference,
      Cashier cashier,
      Long operatorId,
      String operatorName,
      String businessDate,
      String executedAt,
      Rate rate,
      String baseCurrency,
      BigDecimal usdAmount,
      String quoteCurrency,
      BigDecimal quoteAmount,
      Rounding rounding,
      FxData.CashLeg usdCash,
      FxData.CashLeg quoteCash,
      List<CurrencyMovement> generalTransaction,
      List<Posting> postings,
      long policyVersion) {}

  public record PolicyRequest(
      String quoteCurrency,
      Long expectedVersion,
      Long usdPositionAccountId,
      Long quotePositionAccountId,
      BigDecimal maximumSaleUsd,
      BigDecimal maximumPurchaseUsd,
      Integer previewValiditySeconds,
      String approvalReference) {}

  /** What the institution approved before trades may run. Every change is a new version. */
  public record Policy(
      Long id,
      long version,
      String baseCurrency,
      String quoteCurrency,
      Long usdPositionAccountId,
      Long quotePositionAccountId,
      BigDecimal maximumSaleUsd,
      BigDecimal maximumPurchaseUsd,
      int previewValiditySeconds,
      String approvalReference,
      Long createdBy,
      String createdAt) {
    BigDecimal maximum(FxData.Operation operation) {
      return operation == FxData.Operation.SALE ? maximumSaleUsd : maximumPurchaseUsd;
    }
  }

  /** The stored policy and what still prevents trades with it. */
  public record PolicyStatus(
      String baseCurrency, String quoteCurrency, Policy policy, List<String> blockers) {}
}
