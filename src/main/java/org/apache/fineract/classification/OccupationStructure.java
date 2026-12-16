/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates a SINCO structure file: {@code code,name}, one row per división (1 digit), grupo
 * principal (2), subgrupo (3) and grupo unitario (4). Every row below a división needs its parent
 * in the file. Only grupos unitarios are stored and selectable; the división is their major group.
 */
final class OccupationStructure {
  static final String FILE = "structure";
  static final List<String> HEADERS = List.of("code", "name");

  record Occupation(long row, String code, String name) {
    String majorGroup() {
      return code.substring(0, 1);
    }
  }

  private OccupationStructure() {}

  static List<Occupation> parse(List<ClassificationCsv.Row> rows) {
    Map<String, Long> codes = new LinkedHashMap<>();
    Map<String, Occupation> units = new LinkedHashMap<>();
    for (var row : rows) {
      String code = row.values()[0];
      String name = row.values()[1];
      if (!code.matches("[0-9]{1,4}")) {
        throw invalid(row.number(), "invalid-code");
      }
      if (!ClassificationText.validName(name)) {
        throw invalid(row.number(), "invalid-name");
      }
      if (codes.putIfAbsent(code, row.number()) != null) {
        throw invalid(row.number(), "duplicate-code");
      }
      if (code.length() == 4) {
        units.put(code, new Occupation(row.number(), code, name));
      }
    }
    codes.forEach(
        (code, row) -> {
          if (code.length() > 1 && !codes.containsKey(code.substring(0, code.length() - 1))) {
            throw invalid(row, "invalid-parent");
          }
        });
    if (units.isEmpty()) {
      throw invalid(0, "no-occupations");
    }
    return units.values().stream().sorted(Comparator.comparing(Occupation::code)).toList();
  }

  private static ClassificationCsv.Invalid invalid(long row, String reason) {
    return new ClassificationCsv.Invalid(FILE, row, reason);
  }
}
