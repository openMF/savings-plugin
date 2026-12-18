/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Column readers that preserve recorded timestamps without reinterpreting them. */
final class FinancialPanelJdbc {

  private FinancialPanelJdbc() {}

  static Long nullableLong(final ResultSet rs, final String column) throws SQLException {
    final long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }

  /** *_utc TIMESTAMP columns of the plugin hold UTC wall-clock values. */
  static OffsetDateTime utcWallClock(final ResultSet rs, final String column) throws SQLException {
    final Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toLocalDateTime().atOffset(ZoneOffset.UTC);
  }

  /** Fineract audit columns (TIMESTAMP WITH TIME ZONE on PostgreSQL) as UTC instants. */
  static OffsetDateTime instant(final ResultSet rs, final String column) throws SQLException {
    final OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC);
  }

  static LocalDate localDate(final ResultSet rs, final String column) throws SQLException {
    final Date value = rs.getDate(column);
    return value == null ? null : value.toLocalDate();
  }

  /** A recorded date at 00:00 UTC; its precision is reported as DATE. */
  static OffsetDateTime startOfDay(final LocalDate date) {
    return date == null ? null : date.atStartOfDay().atOffset(ZoneOffset.UTC);
  }
}
