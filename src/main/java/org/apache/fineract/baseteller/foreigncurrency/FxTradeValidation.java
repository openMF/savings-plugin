package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.fineract.baseteller.cashtransfer.CashTransferValidation;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;

/** Reads trade requests strictly: unknown fields, such as a client-side total, are rejected. */
final class FxTradeValidation {
  /** m_cashier_transactions and the cash tables store DECIMAL(19,6). */
  static final BigDecimal AMOUNT_LIMIT = new BigDecimal("10000000000000");

  private static final Set<String> PREVIEW_FIELDS =
      Set.of(
          "clientId",
          "identifierId",
          "identificationTypeId",
          "identificationReference",
          "reference",
          "quoteCurrency",
          "usdAmount",
          "rateId",
          "usdDenominations",
          "quoteDenominations");

  private FxTradeValidation() {}

  static FxTradeData.QuoteRequest quote(String json) {
    return parse(
        "Invalid FX quote JSON. Send only usdAmount.",
        () -> {
          var o = object(json, Set.of("usdAmount"));
          number(o.get("usdAmount"));
          var request = GSON.fromJson(o, FxTradeData.QuoteRequest.class);
          amount(request.usdAmount());
          return request;
        });
  }

  static FxTradeData.TradeRequest trade(FxData.Operation operation, String json, boolean execute) {
    return parse(
        "Invalid FX trade JSON or field types.",
        () -> {
          var o =
              object(
                  json,
                  execute
                      ? union(PREVIEW_FIELDS, Set.of("previewToken", "idempotencyKey"))
                      : PREVIEW_FIELDS);
          for (String field : List.of("clientId", "rateId")) number(o.get(field)).longValueExact();
          for (String field : List.of("identifierId", "identificationTypeId"))
            if (o.has(field)) number(o.get(field)).longValueExact();
          string(o.get("quoteCurrency"));
          for (String field :
              List.of("reference", "identificationReference", "previewToken", "idempotencyKey"))
            if (o.has(field)) string(o.get(field));
          number(o.get("usdAmount"));
          for (String side : List.of("usdDenominations", "quoteDenominations"))
            for (var item : o.getAsJsonArray(side)) {
              var line = item.getAsJsonObject();
              allowed(line, Set.of("denominationId", "quantity"));
              string(line.get("denominationId"));
              number(line.get("quantity")).longValueExact();
            }
          var request = GSON.fromJson(o, FxTradeData.TradeRequest.class);
          validate(operation, request, execute);
          return request;
        });
  }

  static FxTradeData.PolicyRequest policy(String json) {
    return parse(
        "Invalid FX execution policy JSON or field types.",
        () -> {
          var o =
              object(
                  json,
                  Set.of(
                      "quoteCurrency",
                      "expectedVersion",
                      "usdPositionAccountId",
                      "quotePositionAccountId",
                      "maximumSaleUsd",
                      "maximumPurchaseUsd",
                      "previewValiditySeconds",
                      "approvalReference"));
          string(o.get("quoteCurrency"));
          string(o.get("approvalReference"));
          for (String field :
              List.of("expectedVersion", "usdPositionAccountId", "quotePositionAccountId"))
            number(o.get(field)).longValueExact();
          number(o.get("previewValiditySeconds")).intValueExact();
          number(o.get("maximumSaleUsd"));
          number(o.get("maximumPurchaseUsd"));
          var request = GSON.fromJson(o, FxTradeData.PolicyRequest.class);
          validate(request);
          return request;
        });
  }

  static void validate(FxData.Operation operation, FxTradeData.TradeRequest r, boolean execute) {
    if (r == null || !positive(r.clientId()) || !positive(r.rateId()))
      throw invalid("request.invalid", "A customer and the quoted rate are required.");
    pair("USD", r.quoteCurrency());
    amount(r.usdAmount());
    boolean byNumber = r.identificationTypeId() != null || r.identificationReference() != null;
    if (r.identifierId() != null
        ? byNumber || r.identifierId() <= 0
        : byNumber
            && (!positive(r.identificationTypeId()) || !printable(r.identificationReference(), 50)))
      throw invalid(
          "identification.request",
          "Send either identifierId, or identificationTypeId with identificationReference.");
    boolean purchase = operation == FxData.Operation.PURCHASE;
    if (purchase && r.identifierId() == null && !byNumber)
      throw invalid(
          "identification.required", "A purchase requires the customer's identification.");
    if (purchase && r.reference() == null)
      throw invalid("reference.required", "A purchase requires a reference.");
    if (r.reference() != null && !printable(r.reference(), 100))
      throw invalid("reference.invalid", "A reference has 1-100 printable characters.");
    quantities(r.usdDenominations());
    quantities(r.quoteDenominations());
    if (!execute) return;
    if (r.previewToken() == null || !r.previewToken().matches("[0-9a-f]{64}"))
      throw invalid("preview.required", "Review the trade and send the token of its preview.");
    if (r.idempotencyKey() == null || !r.idempotencyKey().matches("[A-Za-z0-9._:-]{1,100}"))
      throw invalid(
          "idempotency.invalid",
          "An idempotencyKey of 1-100 letters, digits, dots, underscores, colons or hyphens is"
              + " required.");
  }

  static void validate(FxTradeData.PolicyRequest r) {
    if (r == null) throw invalid("request.required", "An execution policy is required.");
    pair("USD", r.quoteCurrency());
    if (r.expectedVersion() == null || r.expectedVersion() < 0)
      throw invalid("policy.version", "Send the version being replaced, or 0 for the first one.");
    if (!positive(r.usdPositionAccountId()) || !positive(r.quotePositionAccountId()))
      throw invalid("policy.accounts", "A position GL account is required for each currency.");
    amount(r.maximumSaleUsd());
    amount(r.maximumPurchaseUsd());
    if (r.previewValiditySeconds() == null
        || r.previewValiditySeconds() < 30
        || r.previewValiditySeconds() > 3600)
      throw invalid("policy.preview.validity", "Previews may stay valid for 30-3600 seconds.");
    if (!printable(r.approvalReference(), 200))
      throw invalid(
          "policy.approval", "State who approved this policy, in 1-200 printable characters.");
  }

  /**
   * Identifies the reviewed trade. Field order, decimal notation, line order and lines counted as
   * zero do not change it; any other difference does.
   */
  static String fingerprint(FxData.Operation operation, FxTradeData.TradeRequest r, Long actor) {
    return CashTransferValidation.hash(
        GSON.toJson(
            List.of(
                operation.name(),
                actor,
                r.clientId(),
                String.valueOf(r.identifierId()),
                String.valueOf(r.identificationTypeId()),
                r.identificationReference() == null ? "" : r.identificationReference().strip(),
                r.reference() == null ? "" : r.reference().strip(),
                r.quoteCurrency(),
                plain(r.usdAmount()),
                r.rateId(),
                lines(r.usdDenominations()),
                lines(r.quoteDenominations()))));
  }

  private static List<List<String>> lines(List<FxData.Quantity> lines) {
    return lines.stream()
        .filter(line -> quantity(line.quantity()) > 0)
        .sorted(Comparator.comparing(FxData.Quantity::denominationId))
        .map(line -> List.of(line.denominationId(), Long.toString(quantity(line.quantity()))))
        .toList();
  }

  private static String plain(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }

  private static void amount(BigDecimal value) {
    decimal(value, true);
    if (value.stripTrailingZeros().scale() > 6 || value.compareTo(AMOUNT_LIMIT) >= 0)
      throw invalid("amount.invalid", "The amount exceeds the supported cash range or precision.");
  }

  private static boolean positive(Long value) {
    return value != null && value > 0;
  }

  private static boolean printable(String value, int length) {
    return value != null
        && !value.isBlank()
        && value.length() <= length
        && value.chars().noneMatch(Character::isISOControl);
  }

  private static Set<String> union(Set<String> a, Set<String> b) {
    return java.util.stream.Stream.concat(a.stream(), b.stream()).collect(Collectors.toSet());
  }

  private static <T> T parse(String message, java.util.function.Supplier<T> reader) {
    try {
      return reader.get();
    } catch (GeneralPlatformDomainRuleException e) {
      throw e;
    } catch (RuntimeException e) {
      throw invalid("request.malformed", message);
    }
  }
}
