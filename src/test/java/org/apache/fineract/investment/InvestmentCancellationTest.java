/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InvestmentCancellationTest {
  private static final LocalDate DAY = LocalDate.parse("2026-12-07");
  private static final MonetaryCurrency CURRENCY = new MonetaryCurrency("MXN", 2, null);

  @BeforeEach
  void tenant() {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn("cancellation-test");
    ThreadLocalContextUtil.setTenant(tenant);
    MoneyHelper.initializeTenantRoundingMode("cancellation-test", RoundingMode.HALF_EVEN.ordinal());
  }

  @AfterEach
  void reset() {
    MoneyHelper.clearCacheForTenant("cancellation-test");
    ThreadLocalContextUtil.reset();
  }

  @ParameterizedTest
  @CsvSource({"1,10.01,10.00", "30,10.01,10.00", "31,9.01,9.00", "60,9.01,9.00"})
  void choosesInclusiveBandAndAppliesNativePrecision(int days, String interest, String principal) {
    var policy = definition(List.of(band(1, 30, 100, 10), band(31, 60, 90, 9)));
    InvestmentPenaltyPolicyService.validate("PEN", policy, DAY);
    var amounts =
        InvestmentPenaltyPolicyService.calculate(
            policy, days, new BigDecimal("100.05"), new BigDecimal("10.01"), CURRENCY);
    assertEquals(new BigDecimal(interest), amounts.interest());
    assertEquals(new BigDecimal(principal), amounts.principal());
  }

  @Test
  void validatesCompletenessAndEffectiveDate() {
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            InvestmentPenaltyPolicyService.validate(
                "PEN", definition(List.of(band(1, 30, 100, 10), band(30, 60, 90, 9))), DAY));
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            InvestmentPenaltyPolicyService.validate(
                "PEN", definition(List.of(band(1, 29, 100, 10), band(31, 60, 90, 9))), DAY));
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            InvestmentPenaltyPolicyService.validate(
                "PEN", definition(List.of(band(1, 59, 100, 10))), DAY));
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            InvestmentPenaltyPolicyService.validate(
                "PEN", definition(List.of(band(1, 60, 100, 10))), DAY.plusDays(1)));
    assertNull(
        InvestmentPenaltyPolicyService.calculate(
                definition(List.of(band(1, 60, 30, 9))), 30, new BigDecimal("100"), null, CURRENCY)
            .interest());
  }

  @Test
  void noticeWindowRespectsBusinessDateAndMaturityNeverCountsAsEarly() {
    assertFalse(InvestmentCancellationService.withinNotice(DAY.minusDays(3), DAY, 2));
    assertTrue(InvestmentCancellationService.withinNotice(DAY.minusDays(2), DAY, 2));
    assertFalse(InvestmentCancellationService.withinNotice(DAY.minusDays(2), DAY, 1));
    assertTrue(InvestmentCancellationService.withinNotice(DAY.minusDays(1), DAY, 1));
    assertFalse(InvestmentCancellationService.withinNotice(DAY, DAY, 2));
    var cycle =
        new InvestmentServicingData.Cycle(
            0, 1, null, 2, 1, 1, 1, BigDecimal.valueOf(100), DAY.toString(), null);
    assertFalse(
        InvestmentCancellationService.early(
            new InvestmentServicingAccess.Context(
                null, cycle, account(false), DAY.minusDays(1), List.of())));
    assertTrue(
        InvestmentCancellationService.early(
            new InvestmentServicingAccess.Context(
                null, cycle, account(true), DAY.minusDays(1), List.of())));
    assertFalse(
        InvestmentCancellationService.early(
            new InvestmentServicingAccess.Context(null, cycle, account(true), DAY, List.of())));
  }

  private static InvestmentServicingData.Account account(boolean funded) {
    return new InvestmentServicingData.Account(
        1,
        "ACTIVE",
        DAY.minusDays(60).toString(),
        null,
        DAY.toString(),
        null,
        "MXN",
        BigDecimal.valueOf(100),
        BigDecimal.valueOf(8),
        false,
        60,
        0,
        7,
        7,
        1,
        365,
        "WITHDRAW_DEPOSIT",
        false,
        null,
        funded,
        false,
        null,
        null,
        null);
  }

  private static InvestmentPenaltyPolicyService.Definition definition(
      List<InvestmentPenaltyPolicyService.Band> bands) {
    return new InvestmentPenaltyPolicyService.Definition(
        DAY.toString(),
        DAY.plusMonths(1).toString(),
        InvestmentPenaltyPolicyService.Convention.ACTUAL_CALENDAR_DAYS_FROM_ACTIVATION,
        InvestmentPenaltyPolicyService.PenaltyBasis
            .ORIGINAL_CYCLE_PRINCIPAL_AND_GROSS_EARNED_INTEREST,
        61,
        bands,
        null,
        "SYNTHETIC-POLICY");
  }

  private static InvestmentPenaltyPolicyService.Band band(
      int from, int to, int interest, int principal) {
    return new InvestmentPenaltyPolicyService.Band(
        from, to, BigDecimal.valueOf(interest), BigDecimal.valueOf(principal));
  }
}
