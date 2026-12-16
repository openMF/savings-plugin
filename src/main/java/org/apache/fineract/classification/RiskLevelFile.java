/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates a Compliance risk-level file: {@code code,risk_level}. Listed entries are set; entries
 * the file does not list keep their current level.
 */
final class RiskLevelFile {
  static final String FILE = "riskLevels";
  static final List<String> HEADERS = List.of("code", "risk_level");

  record Entry(long row, String code, RiskLevel level) {}

  private RiskLevelFile() {}

  static Map<String, Entry> parse(List<ClassificationCsv.Row> rows, int codeLength) {
    Map<String, Entry> entries = new LinkedHashMap<>();
    for (var row : rows) {
      String code = row.values()[0];
      if (!code.matches("[0-9]{" + codeLength + "}")) {
        throw new ClassificationCsv.Invalid(FILE, row.number(), "invalid-code");
      }
      var level =
          RiskLevel.parse(row.values()[1])
              .orElseThrow(
                  () -> new ClassificationCsv.Invalid(FILE, row.number(), "invalid-risk-level"));
      if (entries.putIfAbsent(code, new Entry(row.number(), code, level)) != null) {
        throw new ClassificationCsv.Invalid(FILE, row.number(), "duplicate-code");
      }
    }
    return entries;
  }
}
