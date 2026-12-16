/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Text rules shared by catalog imports and searches. */
final class ClassificationText {
  static final int NAME_LENGTH = 300;
  static final int QUERY_LENGTH = 100;
  static final int QUERY_TOKENS = 6;

  private ClassificationText() {}

  /** Unaccented, lower-case and single-spaced form stored in name_search and used for queries. */
  static String search(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFD)
        .replaceAll("\\p{M}+", "")
        .toLowerCase(Locale.ROOT)
        .strip()
        .replaceAll("\\s+", " ");
  }

  static List<String> tokens(String normalized) {
    return Arrays.stream(normalized.split(" ")).filter(t -> !t.isEmpty()).distinct().toList();
  }

  /** Escapes a normalized value for {@code LIKE ... ESCAPE '!'}. */
  static String like(String normalized) {
    return normalized.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }

  static boolean validName(String value) {
    return !value.isBlank()
        && value.length() <= NAME_LENGTH
        && value.codePoints().noneMatch(Character::isISOControl);
  }
}
