/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativePeriod;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonQuery;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.loanschedule.data.LoanSchedulePeriodData;
import org.apache.fineract.portfolio.loanaccount.loanschedule.service.LoanScheduleCalculationPlatformService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NativeCreditAmortizationScheduleTest {
  static final LocalDate DISBURSEMENT = LocalDate.of(2026, 12, 9);
  static final NativeTerms TERMS =
      new NativeTerms(
          7,
          5,
          new BigDecimal("951750.00"),
          60,
          1,
          new BigDecimal("20"),
          CreditAmortizationNativeComparison.YEARS,
          1,
          CreditAmortizationNativeComparison.SAME_AS_REPAYMENT_PERIOD,
          12,
          0,
          0,
          DISBURSEMENT,
          DISBURSEMENT,
          DISBURSEMENT.plusMonths(1));

  final LoanScheduleCalculationPlatformService schedules =
      mock(LoanScheduleCalculationPlatformService.class);
  final NativeCreditAmortizationSchedule nativeSchedule =
      new NativeCreditAmortizationSchedule(schedules, new FromJsonHelper());

  static final String TENANT = "web1555-native-schedule-unit";

  @BeforeEach
  void tenant() {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(TENANT);
    ThreadLocalContextUtil.setTenant(tenant);
    MoneyHelper.initializeTenantRoundingMode(TENANT, RoundingMode.HALF_EVEN.ordinal());
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DISBURSEMENT)));
  }

  @AfterEach
  void reset() {
    MoneyHelper.clearCacheForTenant(TENANT);
    ThreadLocalContextUtil.reset();
  }

  @Test
  void onlyNumberedRepaymentPeriodsAreRead() {
    var due = DISBURSEMENT.plusMonths(1);
    var rows =
        List.of(
            LoanSchedulePeriodData.disbursementOnlyPeriod(
                DISBURSEMENT, new BigDecimal("951750.00"), BigDecimal.ZERO, false),
            LoanSchedulePeriodData.downPaymentOnlyPeriod(
                1, DISBURSEMENT, new BigDecimal("100.00"), new BigDecimal("951650.00")),
            LoanSchedulePeriodData.repaymentOnlyPeriod(
                1,
                DISBURSEMENT,
                due,
                BigDecimal.ZERO,
                new BigDecimal("951750.00"),
                new BigDecimal("15862.500000"),
                BigDecimal.ZERO,
                BigDecimal.ZERO),
            LoanSchedulePeriodData.repaymentOnlyPeriod(
                2,
                due,
                due.plusMonths(1),
                new BigDecimal("19828.13"),
                new BigDecimal("931921.87"),
                new BigDecimal("15862.50"),
                BigDecimal.ZERO,
                BigDecimal.ZERO));
    assertEquals(
        List.of(
            new NativePeriod(
                1,
                due,
                BigDecimal.ZERO,
                new BigDecimal("15862.500000"),
                BigDecimal.ZERO,
                new BigDecimal("15862.500000"),
                new BigDecimal("951750.00")),
            new NativePeriod(
                2,
                due.plusMonths(1),
                new BigDecimal("19828.13"),
                new BigDecimal("15862.50"),
                BigDecimal.ZERO,
                new BigDecimal("35690.63"),
                new BigDecimal("931921.87"))),
        NativeCreditAmortizationSchedule.periods(rows));
  }

  @Test
  void nativeFailuresBecomeMissingEvidenceNotAGuessedSchedule() {
    when(schedules.calculateLoanSchedule(any(), eq(false)))
        .thenThrow(
            new PlatformApiDataValidationException(
                "validation.msg.validation.errors.exist", "Invalid terms", List.of()));
    var invalid = nativeSchedule.calculate(TERMS);
    var query = ArgumentCaptor.forClass(JsonQuery.class);
    verify(schedules).calculateLoanSchedule(query.capture(), eq(false));
    assertEquals(NativeCreditAmortizationSchedule.json(TERMS), query.getValue().json());
    assertEquals(7, query.getValue().parsedJson().getAsJsonObject().get("productId").getAsLong());
    assertNull(invalid.periods());
    assertEquals("NATIVE_SCHEDULE_FAILED:validation.msg.validation.errors.exist", invalid.detail());

    org.mockito.Mockito.reset(schedules);
    when(schedules.calculateLoanSchedule(any(), eq(false)))
        .thenThrow(new IllegalStateException("boom"));
    var failed = nativeSchedule.calculate(TERMS);
    assertNull(failed.periods());
    assertEquals("NATIVE_SCHEDULE_FAILED:IllegalStateException", failed.detail());
  }
}
