/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Commits a run piece by piece, so that an interruption never loses what was already done. */
@Component
class TreasurySteps {
  private final TransactionTemplate transactions;
  private final Clock clock;

  @Autowired
  TreasurySteps(PlatformTransactionManager manager) {
    this(manager, Clock.systemUTC());
  }

  TreasurySteps(PlatformTransactionManager manager, Clock clock) {
    this.transactions = new TransactionTemplate(manager);
    this.clock = clock;
  }

  <T> T commit(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  /** Inside a longer transaction nothing would be committed before the bank could see a file. */
  static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Treasury jobs cannot run inside a database transaction.");
  }

  Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  /** The current time as it is stored. */
  LocalDateTime utc() {
    return utc(now());
  }

  static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
