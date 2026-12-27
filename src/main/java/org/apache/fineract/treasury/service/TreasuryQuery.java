/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.fineract.infrastructure.core.service.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** A FROM and WHERE clause that grows with the filters in use, and its pages. */
public final class TreasuryQuery {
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

  /** Adds a condition of the filters in another clause, unless there are none. */
  TreasuryQuery andExists(String from, TreasuryQuery other) {
    if (other.arguments.isEmpty()) return this;
    sql.append(" AND EXISTS (SELECT 1").append(from).append(other.sql).append(")");
    arguments.addAll(other.arguments);
    return this;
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
