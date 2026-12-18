/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.function.Consumer;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioReadPlatformServiceImpl.Validated;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class CreditCommercialPortfolioValidationTest {

  private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 3, 18);

  @Test
  void defaultsAreTheBusinessMonthToDateAndLongestInactivityFirst() {
    final Validated validated =
        CreditCommercialPortfolioReadPlatformServiceImpl.validate(null, BUSINESS_DATE);

    assertEquals(LocalDate.of(2026, 3, 1), validated.period().from());
    assertEquals(BUSINESS_DATE, validated.period().to());
    assertTrue(validated.criteria().descending());
    assertEquals(0, validated.criteria().offset());
    assertEquals(50, validated.criteria().limit());
    assertEquals("daysSinceLastAction", validated.filters().orderBy());
    assertEquals("DESC", validated.filters().sortOrder());
    assertNull(validated.criteria().q());
  }

  @Test
  void filtersAreNormalizedAndEchoed() {
    final Validated validated =
        validate(
            request -> {
              request.setQ("  SOL-26  ");
              request.setOfficeId(3L);
              request.setExecutiveId(7L);
              request.setProductId(2L);
              request.setCustomerProfile("legal_entity");
              request.setStage("file_integration");
              request.setAging("orange");
              request.setSortOrder("asc");
              request.setPeriodFrom("2026-01-01");
              request.setPeriodTo("2026-02-28");
              request.setOffset(20);
              request.setLimit(200);
            });

    assertEquals("SOL-26", validated.criteria().q());
    assertEquals(CreditCustomerProfile.LEGAL_ENTITY, validated.criteria().profile());
    assertEquals(CreditCommercialPortfolioStage.FILE_INTEGRATION, validated.criteria().stage());
    assertEquals("ORANGE", validated.criteria().aging());
    assertFalse(validated.criteria().descending());
    assertEquals(7L, validated.criteria().executiveId());
    assertEquals("FILE_INTEGRATION", validated.filters().stage());
    assertEquals("ASC", validated.filters().sortOrder());
    assertEquals(LocalDate.of(2026, 1, 1), validated.period().from());
    assertEquals(LocalDate.of(2026, 2, 28), validated.period().to());
  }

  @Test
  void periodFromDefaultsToTheMonthOfPeriodTo() {
    final Validated validated = validate(request -> request.setPeriodTo("2026-02-10"));

    assertEquals(LocalDate.of(2026, 2, 1), validated.period().from());
  }

  @Test
  void invalidParametersAreRejected() {
    invalid(request -> request.setQ("x".repeat(101)), "q");
    invalid(request -> request.setOfficeId(0L), "officeId");
    invalid(request -> request.setExecutiveId(-1L), "executiveId");
    invalid(request -> request.setProductId(0L), "productId");
    invalid(request -> request.setCustomerProfile("COOPERATIVE"), "customerProfile");
    invalid(request -> request.setStage("RECOVERY"), "stage");
    invalid(request -> request.setAging("GREEN"), "aging");
    invalid(request -> request.setOrderBy("customerName"), "orderBy");
    invalid(request -> request.setSortOrder("SIDEWAYS"), "sortOrder");
    invalid(request -> request.setOffset(-1), "offset");
    invalid(request -> request.setOffset(10_001), "offset");
    invalid(request -> request.setLimit(0), "limit");
    invalid(request -> request.setLimit(201), "limit");
    invalid(request -> request.setPeriodFrom("01/02/2026"), "periodFrom");
    invalid(
        request -> {
          request.setPeriodFrom("2026-03-01");
          request.setPeriodTo("2026-02-01");
        },
        "periodFrom");
    invalid(
        request -> {
          request.setPeriodFrom("2025-01-01");
          request.setPeriodTo("2026-01-02");
        },
        "periodTo");
  }

  private static Validated validate(final Consumer<CreditCommercialPortfolioRequest> setup) {
    final CreditCommercialPortfolioRequest request = new CreditCommercialPortfolioRequest();
    setup.accept(request);
    return CreditCommercialPortfolioReadPlatformServiceImpl.validate(request, BUSINESS_DATE);
  }

  private static void invalid(
      final Consumer<CreditCommercialPortfolioRequest> setup, final String parameter) {
    final PlatformApiDataValidationException error =
        assertThrows(PlatformApiDataValidationException.class, () -> validate(setup));
    assertEquals(parameter, error.getErrors().getFirst().getParameterName(), parameter);
  }
}
