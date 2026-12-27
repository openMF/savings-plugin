/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Issues internal references such as {@code ACC-20261209-000031}. The number comes from an identity
 * column, so concurrent callers neither wait for nor fail each other. It does not restart daily,
 * and a rolled back caller leaves a gap.
 */
@Component
@RequiredArgsConstructor
class TreasuryReferences {
  private final JdbcTemplate jdbc;

  enum Scope {
    TRANSACTION("TRX"),
    BATCH("LOT"),
    ACCESSORY("ACC"),
    STP_ORDER("STP");

    private final String prefix;

    Scope(String prefix) {
      this.prefix = prefix;
    }
  }

  String next(Scope scope, LocalDate businessDate) {
    long number =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_reference(scope, business_date) VALUES (?, ?)",
            scope.name(),
            businessDate);
    return "%s-%s-%06d"
        .formatted(scope.prefix, businessDate.format(DateTimeFormatter.BASIC_ISO_DATE), number);
  }
}
