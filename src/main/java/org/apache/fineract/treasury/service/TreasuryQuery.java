/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.fineract.infrastructure.core.service.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

/** A FROM and WHERE clause that grows with the filters in use, and its pages. */
public final class TreasuryQuery {
  private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9._:-]{1,100}");
  private static final int FETCHED_AT_ONCE = 500;

  private final StringBuilder sql;
  private final List<Object> arguments;

  TreasuryQuery(String from, Object... arguments) {
    this.sql = new StringBuilder(from);
    this.arguments = new ArrayList<>(List.of(arguments));
  }

  /**
   * @param orderBy one of the documented fields of the list; the newest first when null
   * @param sortOrder {@code ASC} or {@code DESC}; {@code DESC} when null
   */
  public record Window(int offset, int limit, String orderBy, String sortOrder) {}

  /** Adds nothing when there is no value to compare. */
  TreasuryQuery and(String condition, Object value) {
    if (value != null) {
      sql.append(" AND ").append(condition);
      arguments.add(value);
    }
    return this;
  }

  TreasuryQuery and(String condition) {
    sql.append(" AND ").append(condition);
    return this;
  }

  /** Adds a condition that compares several values, or the same one more than once. */
  TreasuryQuery with(String condition, Object... values) {
    sql.append(" AND ").append(condition);
    arguments.addAll(List.of(values));
    return this;
  }

  /** Adds a search for a part of a reference in any of the columns. */
  TreasuryQuery containing(String field, String part, String... columns) {
    if (part == null) return this;
    TreasuryInput.matching(field, part, REFERENCE);
    // The underscore is the only allowed character that LIKE would treat as a wildcard.
    String pattern = "%" + part.toUpperCase(Locale.ROOT).replace("_", "!_") + "%";
    List<String> conditions = new ArrayList<>();
    for (String column : columns) {
      conditions.add("UPPER(" + column + ") LIKE ? ESCAPE '!'");
      arguments.add(pattern);
    }
    sql.append(" AND (").append(String.join(" OR ", conditions)).append(")");
    return this;
  }

  /** Adds a condition of the filters in another clause, unless there are none. */
  TreasuryQuery andExists(String from, TreasuryQuery other) {
    if (other.arguments.isEmpty()) return this;
    sql.append(" AND EXISTS (SELECT 1").append(from).append(other.sql).append(")");
    arguments.addAll(other.arguments);
    return this;
  }

  /** All rows of a question whose answer is small by its nature, such as totals. */
  <T> List<T> list(JdbcTemplate jdbc, String select, String rest, RowMapper<T> mapper) {
    return jdbc.query(select + sql + rest, mapper, arguments.toArray());
  }

  /**
   * Hands over one row after another without keeping them. The driver only does so inside a
   * transaction, and no other statement may run on the connection meanwhile.
   */
  void each(JdbcTemplate jdbc, String select, String rest, RowCallbackHandler handler) {
    jdbc.query(
        connection -> {
          var statement =
              connection.prepareStatement(
                  select + sql + rest, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
          statement.setFetchSize(FETCHED_AT_ONCE);
          for (int i = 0; i < arguments.size(); i++) statement.setObject(i + 1, arguments.get(i));
          return statement;
        },
        handler);
  }

  <T> Page<T> page(
      JdbcTemplate jdbc,
      String select,
      Window window,
      Map<String, String> fields,
      String newest,
      String id,
      RowMapper<T> mapper) {
    requirePage(window.offset(), window.limit());
    String column = fields.get(window.orderBy() == null ? newest : window.orderBy());
    if (column == null)
      throw invalid("orderBy", "Use one of " + fields.keySet().stream().sorted().toList() + ".");
    String direction =
        window.sortOrder() == null ? "DESC" : window.sortOrder().toUpperCase(Locale.ROOT);
    if (!direction.equals("ASC") && !direction.equals("DESC"))
      throw invalid("sortOrder", "Use ASC or DESC.");
    int total = jdbc.queryForObject("SELECT COUNT(*)" + sql, Integer.class, arguments.toArray());
    List<Object> all = new ArrayList<>(arguments);
    all.add(window.limit());
    all.add(window.offset());
    // The id makes the order total, so that nothing is repeated or skipped between pages.
    String order = " ORDER BY " + column + " " + direction + ", " + id + " " + direction;
    return new Page<>(
        jdbc.query(select + sql + order + " LIMIT ? OFFSET ?", mapper, all.toArray()), total);
  }

  static void requirePage(int offset, int limit) {
    if (offset < 0 || limit < 1 || limit > TreasuryInput.MAXIMUM_PAGE)
      throw invalid(
          "pagination", "Use offset >= 0 and limit 1-" + TreasuryInput.MAXIMUM_PAGE + ".");
  }
}
