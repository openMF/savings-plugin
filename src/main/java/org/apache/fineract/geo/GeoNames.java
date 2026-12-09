/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

final class GeoNames {

  private static final Set<String> CONNECTORS = Set.of("de", "la", "del", "y", "los", "las");

  private GeoNames() {}

  static String search(String name) {
    return Normalizer.normalize(name, Normalizer.Form.NFD)
        .replaceAll("\\p{M}+", "")
        .toLowerCase(Locale.ROOT)
        .strip()
        .replaceAll("\\s+", " ");
  }

  static String display(String curated, String source) {
    if (curated != null && !curated.isBlank()) {
      return curated;
    }
    String[] words = source.strip().toLowerCase(Locale.forLanguageTag("es-MX")).split("\\s+");
    words[0] = title(words[0]);
    return Arrays.stream(words)
        .map(word -> CONNECTORS.contains(word) ? word : title(word))
        .collect(Collectors.joining(" "));
  }

  private static String title(String word) {
    if (word.isEmpty()) {
      return word;
    }
    int first = word.codePointAt(0);
    return Character.toString(Character.toTitleCase(first))
        + word.substring(Character.charCount(first));
  }
}
