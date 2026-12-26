/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;

/** A run in progress, with the numbers that are stored as it advances. */
@RequiredArgsConstructor
final class TreasuryRun {
  final long id;
  final Job job;
  final LocalDate businessDate;
  final TreasuryConfigurationVersion version;

  int batchesDiscovered;
  int batchesProcessed;
  int transactionsProcessed;
  int itemsRejected;
  int itemsFailed;
  int retries;

  /** Code of the first stage that broke off, or null. */
  String failure;

  TreasuryConfiguration configuration() {
    return version.configuration();
  }

  Instant at(String time) {
    return at(configuration(), businessDate, time);
  }

  /** The moment of a configured time on a business date. */
  static Instant at(TreasuryConfiguration configuration, LocalDate businessDate, String time) {
    return businessDate
        .atTime(LocalTime.parse(time))
        .atZone(ZoneId.of(configuration.businessTimezone()))
        .toInstant();
  }
}
