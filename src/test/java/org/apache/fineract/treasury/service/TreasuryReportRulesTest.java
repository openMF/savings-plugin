/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.Arrays;
import java.util.stream.Stream;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ConnectionState;
import org.apache.fineract.treasury.service.TreasuryReportData.Worksheet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class TreasuryReportRulesTest {
  /** Otherwise the sheets would not make up the totals. */
  @ParameterizedTest
  @EnumSource(TreasuryTransactionType.class)
  void everyMovementIsInOneSheetAndAdministrativeOnesInNone(TreasuryTransactionType type) {
    long sheets =
        Arrays.stream(Worksheet.values()).filter(sheet -> sheet.types.contains(type)).count();
    assertEquals(type.classification() == TreasuryClassification.ADMINISTRATIVE ? 0 : 1, sheets);
  }

  @Test
  void limitsHaveDefaultsAndBounds() {
    assertEquals(
        new TreasuryReportProperties(366, 50_000), new TreasuryReportProperties(null, null));
    assertEquals(500_000, new TreasuryReportProperties(1, 500_000).maximumExportedTransactions());
    Stream.<Runnable>of(
            () -> new TreasuryReportProperties(0, 1),
            () -> new TreasuryReportProperties(1, 0),
            () -> new TreasuryReportProperties(1, 500_001))
        .forEach(wrong -> assertThrows(IllegalArgumentException.class, wrong::run));
  }

  /** The business date began at 06:00. */
  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "-,     -,     CONFIGURED",
        "05:59, -,     CONFIGURED",
        "06:00, -,     OPERATIONAL",
        "09:00, 08:00, OPERATIONAL",
        "08:00, 09:00, FAILED",
        "-,     05:00, FAILED",
        "05:00, 04:00, CONFIGURED"
      })
  void onlyAnAnswerOfTheDayMakesAConnectionOperational(
      String answered, String failed, ConnectionState expected) {
    assertEquals(expected, TreasuryProcessingMonitor.state(at(answered), at(failed), at("06:00")));
  }

  private static Instant at(String time) {
    return time == null ? null : Instant.parse("2026-12-23T" + time + ":00Z");
  }
}
