/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountDebitsBlockedException;
import org.junit.jupiter.api.Test;

class InvestmentApplicationValidationTest {
  private static final String VALID =
      """
      {"clientId":1,"productId":1,"investmentAmount":100.00,"termDays":90,"requestedStartDate":"2026-12-01",
      "fundingAccountId":11,"interestPayoutMode":"AT_MATURITY","capitalizationEnabled":false,
      "automaticReinvestment":false,"requestedReinvestmentCount":0}
      """;
  private final InvestmentApplicationValidation validation =
      new InvestmentApplicationValidation(new InvestmentSimulationValidation());
  private final InvestmentProductData.Policy policy =
      new InvestmentProductValidation().parse(InvestmentProductFixtures.JSON).policy();

  @Test
  void draftReusesProductValidationAndNormalizesPrincipalForIdempotency() {
    var first = validation.request(VALID);
    var second = validation.request(VALID.replace("100.00", "100"));
    validation.eligible(first, policy, InvestmentProductFixtures.nativeProduct());
    assertEquals(first, second);
    for (String money : List.of("99.99", "100000.01", "100.001", "0"))
      assertThrows(
          PlatformApiDataValidationException.class,
          () ->
              validation.eligible(
                  validation.request(VALID.replace("100.00", money)),
                  policy,
                  InvestmentProductFixtures.nativeProduct()),
          money);
  }

  @Test
  void restrictsCapitalizationPayoutAndRenewalsAndRejectsUnknownSigns() {
    for (String json :
        List.of(
            VALID.replace("\"capitalizationEnabled\":false", "\"capitalizationEnabled\":true"),
            VALID.replace("AT_MATURITY", "MONTHLY"),
            VALID
                .replace("\"automaticReinvestment\":false", "\"automaticReinvestment\":true")
                .replace("\"requestedReinvestmentCount\":0", "\"requestedReinvestmentCount\":1"),
            VALID.replace("\"clientId\":1", "\"clientId\":1,\"clientId\":2"),
            VALID.replace("\"clientId\":1", "\"clientId\":1,\"signed\":true")))
      assertThrows(
          PlatformApiDataValidationException.class,
          () ->
              validation.eligible(
                  validation.request(json), policy, InvestmentProductFixtures.nativeProduct()));
  }

  @Test
  void pricingUsesTodayInstantAndRejectsSkippedMidnight() {
    var now = Instant.parse("2026-12-01T08:00:00Z");
    assertEquals(
        now, InvestmentApplicationService.pricingOn(LocalDate.parse("2026-12-01"), now, "UTC"));
    assertEquals(
        Instant.parse("2026-12-02T06:00:00Z"),
        InvestmentApplicationService.pricingOn(
            LocalDate.parse("2026-12-02"), now, "America/Mexico_City"));
    assertNull(
        InvestmentApplicationService.pricingOn(LocalDate.parse("2011-12-30"), now, "Pacific/Apia"));
  }

  @Test
  void nativeWithdrawableBalanceAndTransferFeeDetermineDraftFundingBlocker() {
    SavingsAccount account = mock(SavingsAccount.class);
    LocalDate day = LocalDate.parse("2026-12-01");
    when(account.isActive()).thenReturn(true);
    when(account.allowWithdrawal()).thenReturn(true);
    when(account.getActivationDate()).thenReturn(day);
    when(account.getWithdrawableBalance()).thenReturn(new BigDecimal("100.01"));
    var amount = new BigDecimal("100.00");
    assertTrue(InvestmentFundingAssessment.debit(account, amount, day).isEmpty());
    when(account.isWithdrawalFeeApplicableForTransfer()).thenReturn(true);
    when(account.calculateWithdrawalFee(amount)).thenReturn(new BigDecimal("0.02"));
    assertEquals(
        List.of(InvestmentApplicationData.Blocker.INSUFFICIENT_AVAILABLE_FUNDS),
        InvestmentFundingAssessment.debit(account, amount, day));
    doThrow(mock(SavingsAccountDebitsBlockedException.class)).when(account).validateForDebitBlock();
    assertEquals(
        List.of(InvestmentApplicationData.Blocker.MAIN_ACCOUNT_DEBIT_RESTRICTED),
        InvestmentFundingAssessment.debit(account, amount, day));
  }
}
