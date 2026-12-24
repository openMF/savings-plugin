/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** Small JDBC helpers shared by the treasury stores. */
final class TreasuryJdbc {
  private TreasuryJdbc() {}

  /** Inserts and returns the identity value. A lost uniqueness race becomes a conflict. */
  static long insert(JdbcTemplate jdbc, String sql, Object... arguments) {
    var key = new GeneratedKeyHolder();
    try {
      jdbc.update(
          connection -> {
            var statement = connection.prepareStatement(sql, new String[] {"id"});
            for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]);
            return statement;
          },
          key);
    } catch (DuplicateKeyException e) {
      throw new TreasuryErrors.Conflict("The record already exists; read it again.");
    }
    return Objects.requireNonNull(key.getKey()).longValue();
  }

  static void requireOne(int updatedRows) {
    if (updatedRows != 1)
      throw new TreasuryErrors.Conflict("The record changed since it was read.");
  }

  static void requireVersion(long actual, long expected) {
    if (actual != expected)
      throw new TreasuryErrors.Conflict("The record changed since it was read.");
  }

  static Long nullableLong(ResultSet rs, String column) throws SQLException {
    long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }

  static LocalDate date(ResultSet rs, String column) throws SQLException {
    return rs.getObject(column, LocalDate.class);
  }

  /** Timestamps are stored as UTC without a zone. */
  static Instant instant(ResultSet rs, String column) throws SQLException {
    var value = rs.getObject(column, LocalDateTime.class);
    return value == null ? null : value.toInstant(ZoneOffset.UTC);
  }

  static <E extends Enum<E>> E nullableEnum(Class<E> type, String value) {
    return value == null ? null : Enum.valueOf(type, value);
  }

  static String name(Enum<?> value) {
    return value == null ? null : value.name();
  }
}
