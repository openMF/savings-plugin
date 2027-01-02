package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxData.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** What a trade request may contain, and what makes two requests the same trade. */
class FxTradeValidationTest {
  static final String TRADE =
      """
      {"clientId":1,"identifierId":7,"reference":"synthetic","quoteCurrency":"MXN","usdAmount":100,
       "rateId":9,"usdDenominations":[{"denominationId":"usd-note","quantity":1}],
       "quoteDenominations":[{"denominationId":"mxn-note","quantity":18},{"denominationId":"mxn-coin","quantity":60}]}
      """;
  private static final String TOKEN = "a1".repeat(32);
  static final String EXECUTION =
      TRADE.replaceFirst(
          "\\{", "{\"previewToken\":\"" + TOKEN + "\",\"idempotencyKey\":\"synthetic-1\",");
  private static final String POLICY =
      """
      {"quoteCurrency":"MXN","expectedVersion":0,"usdPositionAccountId":3,"quotePositionAccountId":4,
       "maximumSaleUsd":1000,"maximumPurchaseUsd":2000.50,"previewValiditySeconds":300,"approvalReference":"Synthetic"}
      """;

  private static void refused(String code, Executable action) {
    var e = assertThrows(GeneralPlatformDomainRuleException.class, action);
    assertEquals("error.msg.base.teller.fx." + code, e.getGlobalisationMessageCode());
  }

  private static FxTradeData.TradeRequest trade(String json) {
    return FxTradeValidation.trade(PURCHASE, json, false);
  }

  private static String without(String json, String member) {
    return json.replace(member + ",", "");
  }

  @Test
  void aCompleteRequestIsReadExactly() {
    var r = FxTradeValidation.trade(PURCHASE, EXECUTION, true);
    assertEquals(new BigDecimal("100"), r.usdAmount());
    assertEquals(9L, r.rateId());
    assertEquals(7L, r.identifierId());
    assertEquals(2, r.quoteDenominations().size());
    assertEquals(TOKEN, r.previewToken());
    assertEquals("synthetic-1", r.idempotencyKey());
  }

  @Test
  void clientTotalsRatesAndForeignScopeCannotBeSmuggledThroughPayloads() {
    for (String field :
        List.of(
            "quoteAmount",
            "mxnAmount",
            "appliedRate",
            "roundingMode",
            "officeId",
            "tellerId",
            "cashierId",
            "businessDate",
            "operation",
            "status",
            "nationalCurrency",
            "execute"))
      refused(
          "request.malformed",
          () -> trade(TRADE.replace("{\"clientId\"", "{\"" + field + "\":1,\"clientId\"")));
    // A preview cannot already carry the values that confirm it.
    refused("request.malformed", () -> trade(EXECUTION));
  }

  @Test
  void malformedTypesDuplicateDenominationsAndInvalidMoneyAreRejected() {
    for (String json :
        List.of(
            "null",
            "[]",
            "{}",
            "not json",
            TRADE.replace("\"quantity\":1}", "\"quantity\":1.5}"),
            TRADE.replace("\"quantity\":1}", "\"quantity\":9223372036854775808}"),
            TRADE.replace("\"quantity\":1}", "\"quantity\":\"1\"}"),
            TRADE.replace("\"usdAmount\":100", "\"usdAmount\":\"100\""),
            TRADE.replace("\"clientId\":1,", "\"clientId\":1.5,"),
            TRADE.replace("\"rateId\":9", "\"rateId\":null")))
      refused("request.malformed", () -> trade(json));
    assertThrows(GeneralPlatformDomainRuleException.class, () -> trade(null));
    refused("quantity.invalid", () -> trade(TRADE.replace("\"quantity\":1}", "\"quantity\":-1}")));
    refused("denomination.invalid", () -> trade(TRADE.replace("mxn-coin", "mxn-note")));
    for (String amount : List.of("0", "-100", "1e100"))
      refused(
          "decimal.invalid",
          () -> trade(TRADE.replace("\"usdAmount\":100", "\"usdAmount\":" + amount)));
    for (String amount : List.of("0.0000001", "10000000000000"))
      refused(
          "amount.invalid",
          () -> trade(TRADE.replace("\"usdAmount\":100", "\"usdAmount\":" + amount)));
    refused("currency.pair", () -> trade(TRADE.replace("\"MXN\"", "\"USD\"")));
    refused("request.invalid", () -> trade(TRADE.replace("\"clientId\":1", "\"clientId\":0")));
  }

  @Test
  void aPurchaseNeedsIdentificationAndReferenceWhileASaleMayOmitThem() {
    String anonymous = without(TRADE, "\"identifierId\":7");
    refused("identification.required", () -> trade(anonymous));
    refused("reference.required", () -> trade(without(TRADE, "\"reference\":\"synthetic\"")));
    var sale =
        FxTradeValidation.trade(SALE, without(anonymous, "\"reference\":\"synthetic\""), false);
    assertNull(sale.identifierId());
    assertNull(sale.reference());
    for (String reference : List.of("", "   ", "x".repeat(101), "line\\nbreak"))
      refused("reference.invalid", () -> trade(TRADE.replace("synthetic", reference)));
  }

  @Test
  void identificationIsEitherARegisteredRecordOrItsTypeAndNumber() {
    String byNumber =
        TRADE.replace(
            "\"identifierId\":7",
            "\"identificationTypeId\":2,\"identificationReference\":\"SYNTH-001\"");
    assertEquals("SYNTH-001", trade(byNumber).identificationReference());
    for (String json :
        List.of(
            TRADE.replace("\"identifierId\":7", "\"identifierId\":0"),
            TRADE.replace("\"identifierId\":7", "\"identifierId\":7,\"identificationTypeId\":2"),
            without(byNumber, "\"identificationTypeId\":2"),
            without(byNumber, "\"identificationReference\":\"SYNTH-001\""),
            byNumber.replace("SYNTH-001", " "),
            byNumber.replace("SYNTH-001", "9".repeat(51))))
      refused("identification.request", () -> trade(json));
  }

  @Test
  void anExecutionNeedsTheReviewedTokenAndAnIdempotencyKey() {
    refused("preview.required", () -> FxTradeValidation.trade(SALE, TRADE, true));
    refused(
        "preview.required",
        () -> FxTradeValidation.trade(SALE, EXECUTION.replace(TOKEN, "A1".repeat(32)), true));
    refused(
        "idempotency.invalid",
        () ->
            FxTradeValidation.trade(
                SALE, without(EXECUTION, "\"idempotencyKey\":\"synthetic-1\""), true));
    for (String key : List.of("", "with space", "k".repeat(101)))
      refused(
          "idempotency.invalid",
          () -> FxTradeValidation.trade(SALE, EXECUTION.replace("synthetic-1", key), true));
  }

  @Test
  void theFingerprintIgnoresNotationAndFollowsEveryReviewedValue() {
    String expected = FxTradeValidation.fingerprint(PURCHASE, trade(TRADE), 5L);
    assertEquals(64, expected.length());
    for (String same :
        List.of(
            TRADE.replace("\"usdAmount\":100", "\"usdAmount\":100.00"),
            TRADE.replace("\"synthetic\"", "\" synthetic \""),
            TRADE.replace(
                "[{\"denominationId\":\"usd-note\",\"quantity\":1}]",
                "[{\"denominationId\":\"usd-coin\",\"quantity\":0},{\"denominationId\":\"usd-note\",\"quantity\":1}]"),
            TRADE.replace(
                "{\"denominationId\":\"mxn-note\",\"quantity\":18},{\"denominationId\":\"mxn-coin\",\"quantity\":60}",
                "{\"denominationId\":\"mxn-coin\",\"quantity\":60},{\"denominationId\":\"mxn-note\",\"quantity\":18}")))
      assertEquals(expected, FxTradeValidation.fingerprint(PURCHASE, trade(same), 5L), same);
    // The token and the key confirm a trade. They are not part of it.
    assertEquals(
        expected,
        FxTradeValidation.fingerprint(
            PURCHASE, FxTradeValidation.trade(PURCHASE, EXECUTION, true), 5L));
    for (String other :
        List.of(
            TRADE.replace("\"clientId\":1", "\"clientId\":2"),
            TRADE.replace("\"identifierId\":7", "\"identifierId\":8"),
            TRADE.replace("synthetic", "other"),
            TRADE.replace("\"usdAmount\":100", "\"usdAmount\":100.01"),
            TRADE.replace("\"rateId\":9", "\"rateId\":10"),
            TRADE.replace("\"MXN\"", "\"EUR\""),
            TRADE.replace("\"quantity\":60", "\"quantity\":61"),
            TRADE.replace("mxn-coin", "mxn-other")))
      assertNotEquals(expected, FxTradeValidation.fingerprint(PURCHASE, trade(other), 5L), other);
    assertNotEquals(expected, FxTradeValidation.fingerprint(SALE, trade(TRADE), 5L));
    assertNotEquals(expected, FxTradeValidation.fingerprint(PURCHASE, trade(TRADE), 6L));
  }

  @Test
  void aQuoteTakesOnlyAnAmount() {
    assertEquals(
        new BigDecimal("350.00"), FxTradeValidation.quote("{\"usdAmount\":350.00}").usdAmount());
    for (String json :
        List.of("{}", "null", "{\"usdAmount\":1,\"rate\":18}", "{\"usdAmount\":\"1\"}"))
      refused("request.malformed", () -> FxTradeValidation.quote(json));
    refused("decimal.invalid", () -> FxTradeValidation.quote("{\"usdAmount\":0}"));
  }

  @Test
  void aPolicyStatesAccountsLimitsValidityAndItsApproval() {
    var policy = FxTradeValidation.policy(POLICY);
    assertEquals(new BigDecimal("2000.50"), policy.maximumPurchaseUsd());
    refused(
        "request.malformed",
        () -> FxTradeValidation.policy(POLICY.replace("\"expectedVersion\"", "\"version\"")));
    refused(
        "policy.accounts",
        () ->
            FxTradeValidation.policy(
                POLICY.replace("\"usdPositionAccountId\":3", "\"usdPositionAccountId\":0")));
    refused(
        "policy.version",
        () ->
            FxTradeValidation.policy(
                POLICY.replace("\"expectedVersion\":0", "\"expectedVersion\":-1")));
    for (String seconds : List.of("29", "3601"))
      refused(
          "policy.preview.validity",
          () -> FxTradeValidation.policy(POLICY.replace("300", seconds)));
    refused("policy.approval", () -> FxTradeValidation.policy(POLICY.replace("Synthetic", " ")));
    refused(
        "decimal.invalid",
        () ->
            FxTradeValidation.policy(
                POLICY.replace("\"maximumSaleUsd\":1000", "\"maximumSaleUsd\":0")));
  }
}
