/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounds of one run. They limit its size only: what may be sent, and when, is decided by the
 * approved treasury configuration of each tenant.
 *
 * @param batchesPerRun authorized batches sent in one run
 * @param answersPerRun bank answers applied in one run
 * @param maximumAttempts failures after which a person must decide
 * @param retryDelay wait after the first failure; it doubles with each further one, up to an hour
 * @param abandonedAfter silence after which a run counts as interrupted. A run reports after each
 *     payment file, and once after receiving all files that wait in a folder, so it must exceed the
 *     longest of these
 */
@ConfigurationProperties(TreasuryProcessingProperties.PREFIX)
public record TreasuryProcessingProperties(
    Integer batchesPerRun,
    Integer answersPerRun,
    Integer maximumAttempts,
    Duration retryDelay,
    Duration abandonedAfter) {
  static final String PREFIX = "fineract.module.treasury-processing";
  private static final Duration LONGEST_DELAY = Duration.ofHours(1);

  public TreasuryProcessingProperties {
    if (batchesPerRun == null) batchesPerRun = 50;
    if (answersPerRun == null) answersPerRun = 5000;
    if (maximumAttempts == null) maximumAttempts = 5;
    if (retryDelay == null) retryDelay = Duration.ofMinutes(5);
    if (abandonedAfter == null) abandonedAfter = Duration.ofMinutes(30);
    if (batchesPerRun < 1
        || answersPerRun < 1
        || maximumAttempts < 1
        || !retryDelay.isPositive()
        || !abandonedAfter.isPositive())
      throw new IllegalArgumentException(PREFIX + ": every value must be positive.");
  }

  Duration delayAfter(int attempts) {
    var delay = retryDelay.multipliedBy(1L << Math.min(attempts - 1, 10));
    return delay.compareTo(LONGEST_DELAY) > 0 ? LONGEST_DELAY : delay;
  }
}
