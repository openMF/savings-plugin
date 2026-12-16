/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** AML risk level (Riesgo PLD) that Compliance assigns to a SCIAN class or SINCO occupation. */
public enum RiskLevel {
  LOW,
  MEDIUM,
  HIGH;

  /** The level of an entry Compliance has not configured (WEB-1571 section 4.2). */
  public static final RiskLevel DEFAULT = LOW;

  static RiskLevel effective(String stored) {
    return stored == null ? DEFAULT : valueOf(stored);
  }

  static Optional<RiskLevel> parse(String value) {
    if (value == null) {
      return Optional.empty();
    }
    String normalized = value.strip().toUpperCase(Locale.ROOT);
    return Arrays.stream(values()).filter(level -> level.name().equals(normalized)).findFirst();
  }
}
