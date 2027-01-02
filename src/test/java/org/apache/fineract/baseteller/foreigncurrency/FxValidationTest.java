package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;

class FxValidationTest {
  private static final String RATE =
      """
      {"effectiveDate":"2026-10-21","baseCurrency":"USD","quoteCurrency":"EUR",
       "dailyBaseRate":2.34,"branches":[{"officeId":1,"expectedVersion":0,"buyPoints":-1,"sellPoints":3}]}
      """;

  @Test
  void exactDraftValuesAreStoredWithoutInterpretingPoints() {
    var r = FxValidation.rate(RATE);
    assertEquals(new BigDecimal("-1"), r.branches().getFirst().buyPoints());
    assertEquals(new BigDecimal("2.34"), r.dailyBaseRate());
    assertFalse(FxValidation.capabilities(List.of()).publicationEnabled());
  }

  @Test
  void signedPointsAreAddedOnceToTheDailyRateWithoutRounding() {
    var daily = new BigDecimal("18.2500");
    assertEquals(
        new BigDecimal("17.8000"), FxValidation.effectiveRate(daily, new BigDecimal("-0.4500")));
    assertEquals(
        new BigDecimal("18.6000"), FxValidation.effectiveRate(daily, new BigDecimal("0.3500")));
    // Display uses four decimals; the rate itself keeps every stored decimal.
    assertEquals(
        new BigDecimal("18.250000000001"),
        FxValidation.effectiveRate(daily, new BigDecimal("0.000000000001")));
    for (String points : List.of("-18.25", "-18.250000000001", "-100"))
      assertThrows(
          GeneralPlatformDomainRuleException.class,
          () -> FxValidation.effectiveRate(daily, new BigDecimal(points)));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            FxValidation.effectiveRate(
                new BigDecimal("99999999999999999999"), new BigDecimal("1")));
  }

  @Test
  void publicationAndTradesNeedBothCurrencies() {
    var usd = new FxData.Currency("USD", "Dollar", 2);
    var mxn = new FxData.Currency("MXN", "Peso", 2);
    var eur = new FxData.Currency("EUR", "Euro", 2);
    for (var enabled : List.of(List.of(usd), List.of(mxn), List.of(usd, eur))) {
      var c = FxValidation.capabilities(enabled);
      assertFalse(c.publicationEnabled());
      assertEquals(FxValidation.BLOCKERS, c.blockers());
      var teller = FxValidation.capabilities(enabled, List.of());
      assertFalse(teller.executionEnabled());
      assertEquals(FxValidation.BLOCKERS, teller.blockers());
    }
    var enabled = List.of(eur, mxn, usd);
    var administration = FxValidation.capabilities(enabled);
    assertTrue(administration.publicationEnabled());
    assertEquals(List.of(), administration.blockers());
    // Administering rates says nothing about a drawer, so it makes no claim about trades.
    assertNull(administration.executionEnabled());
    var ready = FxValidation.capabilities(enabled, List.of());
    assertTrue(ready.executionEnabled());
    assertFalse(ready.checksSupported());
    assertFalse(ready.vouchersSupported());
    var blocked = FxValidation.capabilities(enabled, List.of("FX_RATE_NOT_ACTIVATED"));
    assertTrue(blocked.publicationEnabled());
    assertFalse(blocked.executionEnabled());
    assertEquals(List.of("FX_RATE_NOT_ACTIVATED"), blocked.blockers());
    assertTrue(FxValidation.tradable("USD", "MXN"));
    assertFalse(FxValidation.tradable("USD", "EUR"));
    assertFalse(FxValidation.tradable("MXN", "USD"));
  }

  @Test
  void aRateRequestCannotCarryItsOwnActivation() {
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            FxValidation.rate(
                RATE.replace("\"dailyBaseRate\"", "\"active\":true,\"dailyBaseRate\"")));
  }

  @Test
  void invalidDatesPairsRatesVersionsAndPrecisionAreRejected() {
    for (String json :
        List.of(
            RATE.replace("2026-10-21", "2026-02-30"),
            RATE.replace("\"EUR\"", "\"USD\""),
            RATE.replace("2.34", "0"),
            RATE.replace("2.34", "-1"),
            RATE.replace("2.34", "0.1234567890123"),
            RATE.replace("2.34", "1e100"),
            RATE.replace("\"expectedVersion\":0", "\"expectedVersion\":-1"),
            RATE.replace("\"officeId\":1", "\"officeId\":1.5")))
      assertThrows(GeneralPlatformDomainRuleException.class, () -> FxValidation.rate(json));
  }
}
