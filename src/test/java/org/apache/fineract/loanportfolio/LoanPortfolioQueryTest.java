/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Field;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Filter;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Kind;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Sort;
import org.junit.jupiter.api.Test;

class LoanPortfolioQueryTest {
  private static final Field FIELD = new Field("principal", null);

  @Test
  void boundsThePageAndRequestComplexity() {
    assertDoesNotThrow(() -> query(0, 500, List.of(FIELD), null).validate());
    assertThrows(
        PlatformApiDataValidationException.class, () -> query(-1, 50, List.of(), null).validate());
    assertThrows(
        PlatformApiDataValidationException.class, () -> query(0, 0, List.of(), null).validate());
    assertThrows(
        PlatformApiDataValidationException.class, () -> query(0, 501, List.of(), null).validate());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> query(0, 50, java.util.Collections.nCopies(101, FIELD), null).validate());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> query(0, 50, List.of(), new Sort(FIELD, "unknown")).validate());
  }

  @Test
  void requiresExactlyOneFilterKindAndAnOrderedRange() {
    assertEquals(
        Kind.NUMBER,
        new Filter(FIELD, null, BigDecimal.ZERO, BigDecimal.ONE, null, null, null, null).kind());
    assertEquals(Kind.BOOLEAN, new Filter(FIELD, null, null, null, null, null, false, null).kind());
    assertEquals(
        Kind.SELECT,
        new Filter(FIELD, null, null, null, null, null, null, List.of("Label")).kind());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> new Filter(FIELD, "name", null, BigDecimal.ONE, null, null, null, null).kind());
    assertThrows(
        PlatformApiDataValidationException.class,
        () ->
            new Filter(FIELD, null, BigDecimal.ONE, BigDecimal.ZERO, null, null, null, null)
                .kind());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> new Filter(FIELD, null, null, null, "2026-12-02", "2026-12-01", null, null).kind());
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> new Filter(new Field("", null), "name", null, null, null, null, null, null).kind());
    assertEquals(LocalDate.of(2026, 12, 1), LoanPortfolioQuery.date("2026-12-01"));
    assertThrows(
        PlatformApiDataValidationException.class, () -> LoanPortfolioQuery.date("2026-02-29"));
  }

  private LoanPortfolioQuery query(int offset, int limit, List<Field> columns, Sort sort) {
    return new LoanPortfolioQuery(
        offset, limit, null, null, false, List.of(), "", sort, List.of(), columns);
  }
}
