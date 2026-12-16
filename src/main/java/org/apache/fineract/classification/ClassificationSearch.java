/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.List;

/**
 * A validated catalog search. Digits match codes by prefix through a range on the indexed code
 * column; text matches every word of the normalized name. Both are bounded by {@code limit}.
 */
record ClassificationSearch(String normalized, boolean byCode, int codeLength, int limit) {
  static final int MAX_LIMIT = 50;

  static ClassificationSearch of(String query, int limit, int codeLength) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw ClassificationErrors.invalid(
          "limit", "search.limit.invalid", "limit must be between 1 and " + MAX_LIMIT + ".");
    }
    String stripped = query == null ? "" : query.strip();
    if (stripped.isEmpty() || stripped.length() > ClassificationText.QUERY_LENGTH) {
      throw ClassificationErrors.invalid(
          "q",
          "search.query.invalid",
          "q must have 1 to " + ClassificationText.QUERY_LENGTH + " characters.");
    }
    if (stripped.matches("[0-9]+")) {
      if (stripped.length() > codeLength) {
        throw ClassificationErrors.invalid(
            "q", "search.code.too.long", "Codes have at most " + codeLength + " digits.");
      }
      return new ClassificationSearch(stripped, true, codeLength, limit);
    }
    String normalized = ClassificationText.search(stripped);
    if (normalized.isEmpty()
        || ClassificationText.tokens(normalized).size() > ClassificationText.QUERY_TOKENS) {
      throw ClassificationErrors.invalid(
          "q",
          "search.query.invalid",
          "q must have 1 to " + ClassificationText.QUERY_TOKENS + " words.");
    }
    return new ClassificationSearch(normalized, false, codeLength, limit);
  }

  /** The filter on table alias {@code t}; appends its parameters. */
  String where(String t, List<Object> args) {
    if (byCode) {
      int pad = codeLength - normalized.length();
      args.add(normalized + "0".repeat(pad));
      args.add(normalized + "9".repeat(pad));
      return t + ".code BETWEEN ? AND ?";
    }
    var conditions = new StringBuilder();
    for (String token : ClassificationText.tokens(normalized)) {
      if (!conditions.isEmpty()) {
        conditions.append(" AND ");
      }
      conditions.append(t).append(".name_search LIKE ? ESCAPE '!'");
      args.add("%" + ClassificationText.like(token) + "%");
    }
    return "(" + conditions + ")";
  }

  /** Deterministic ranking on table alias {@code t}; appends its parameters. */
  String orderBy(String t, List<Object> args) {
    if (byCode) {
      return t + ".code";
    }
    String phrase = ClassificationText.like(normalized);
    args.add(normalized);
    args.add(phrase + "%");
    args.add("% " + phrase + "%");
    return "CASE WHEN "
        + t
        + ".name_search = ? THEN 0 WHEN "
        + t
        + ".name_search LIKE ? ESCAPE '!' THEN 1 WHEN "
        + t
        + ".name_search LIKE ? ESCAPE '!' THEN 2 ELSE 3 END, "
        + t
        + ".name_search, "
        + t
        + ".code";
  }

  /** Builds the result from up to {@code limit + 1} rows. */
  <T> ClassificationViews.SearchResult<T> result(
      ClassificationViews.CatalogRef catalog, List<T> rows) {
    boolean truncated = rows.size() > limit;
    return new ClassificationViews.SearchResult<>(
        catalog,
        byCode ? "CODE" : "NAME",
        List.copyOf(truncated ? rows.subList(0, limit) : rows),
        truncated);
  }
}
