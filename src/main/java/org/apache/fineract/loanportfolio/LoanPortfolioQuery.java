/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;

public record LoanPortfolioQuery(
    Integer offset,
    Integer limit,
    Long officeId,
    Long productId,
    Boolean includeClosed,
    List<Integer> statuses,
    String search,
    Sort sort,
    List<Filter> filters,
    List<Field> columns) {

  public record Field(String column, String table) {
    void validate() {
      if (column == null
          || column.isBlank()
          || column.length() > 128
          || (table != null && (table.isBlank() || table.length() > 128))) {
        throw invalid("field");
      }
    }
  }

  public record Sort(Field field, String direction) {}

  public record Filter(
      Field field,
      String text,
      BigDecimal min,
      BigDecimal max,
      String from,
      String to,
      Boolean value,
      List<String> values) {

    Kind kind() {
      validateField(field);
      int kinds =
          (text == null ? 0 : 1)
              + (min == null && max == null ? 0 : 1)
              + (from == null && to == null ? 0 : 1)
              + (value == null ? 0 : 1)
              + (values == null ? 0 : 1);
      if (kinds != 1) throw invalid("filter");
      if (text != null) {
        if (text.isEmpty() || text.length() > 200) throw invalid("filter.text");
        return Kind.TEXT;
      }
      if (min != null || max != null) {
        if (outOfRange(min)
            || outOfRange(max)
            || (min != null && max != null && min.compareTo(max) > 0)) {
          throw invalid("filter.range");
        }
        return Kind.NUMBER;
      }
      if (from != null || to != null) {
        LocalDate fromDate = date(from);
        LocalDate toDate = date(to);
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate))
          throw invalid("filter.date");
        return Kind.DATE;
      }
      if (value != null) return Kind.BOOLEAN;
      if (values.isEmpty()
          || values.size() > 100
          || values.stream().anyMatch(v -> v == null || v.length() > 256)) {
        throw invalid("filter.values");
      }
      return Kind.SELECT;
    }
  }

  enum Kind {
    TEXT,
    NUMBER,
    DATE,
    BOOLEAN,
    SELECT
  }

  static final int MAX_PAGE_SIZE = 500;

  void validate() {
    if (offset != null && offset < 0) throw invalid("offset");
    if (limit != null && (limit < 1 || limit > MAX_PAGE_SIZE)) throw invalid("limit");
    if (officeId != null && officeId < 1) throw invalid("officeId");
    if (productId != null && productId < 1) throw invalid("productId");
    if (search != null && search.length() > 200) throw invalid("search");
    if (statuses != null
        && (statuses.size() > 20 || statuses.stream().anyMatch(java.util.Objects::isNull)))
      throw invalid("statuses");
    if (sort != null) {
      validateField(sort.field());
      if (!"asc".equals(sort.direction()) && !"desc".equals(sort.direction()))
        throw invalid("sort.direction");
    }
    if (filters != null
        && (filters.size() > 24 || filters.stream().anyMatch(java.util.Objects::isNull)))
      throw invalid("filters");
    if (columns != null
        && (columns.size() > 100 || columns.stream().anyMatch(java.util.Objects::isNull)))
      throw invalid("columns");
  }

  private static boolean outOfRange(BigDecimal value) {
    return value != null && (value.precision() > 38 || Math.abs((long) value.scale()) > 24);
  }

  static void validateField(Field field) {
    if (field == null) throw invalid("field");
    field.validate();
  }

  static LocalDate date(String value) {
    if (value == null) return null;
    try {
      if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw invalid("filter.date");
      LocalDate result = LocalDate.parse(value);
      if (result.getYear() < 1 || result.getYear() >= 9999) throw invalid("filter.date");
      return result;
    } catch (DateTimeParseException e) {
      throw invalid("filter.date");
    }
  }

  static PlatformApiDataValidationException invalid(String parameter) {
    return new PlatformApiDataValidationException(
        "error.msg.loan.portfolio.invalid.query",
        "Invalid loan portfolio parameter: " + parameter,
        parameter);
  }
}
