/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.util.regex.Pattern;

/**
 * Last safeguard for the free text of CRM adapters, which must not send personal identifiers: masks
 * a CURP or the RFC of a natural person, both of which reveal a date of birth.
 */
final class PersonalIdentifiers {

  private static final Pattern CURP_OR_NATURAL_RFC =
      Pattern.compile(
          "(?<![\\p{L}\\d])[\\p{L}&]{4}\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])"
              + "(?:[A-Z\\d]{8}|[A-Z\\d]{3})(?![\\p{L}\\d])",
          Pattern.CASE_INSENSITIVE);

  private PersonalIdentifiers() {}

  static String mask(final String text) {
    return text == null ? null : CURP_OR_NATURAL_RFC.matcher(text).replaceAll("…");
  }
}
