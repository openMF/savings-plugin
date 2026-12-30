/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;

/**
 * Last safeguard for the free text of CRM adapters, which must not send personal identifiers: masks
 * a CURP or the RFC of a natural person, both of which reveal a date of birth. It also masks the
 * idHash of a client.
 */
public final class PersonalIdentifiers {

  /**
   * A 128-bit digest in hexadecimal. Eight visible characters of anything shorter could identify
   * the client, for example if the source sent an unhashed CURP (18 characters).
   */
  private static final int MIN_MASKABLE_ID_HASH_LENGTH = 32;

  private static final Pattern CURP_OR_NATURAL_RFC =
      Pattern.compile(
          "(?<![\\p{L}\\d])[\\p{L}&]{4}\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])"
              + "(?:[A-Z\\d]{8}|[A-Z\\d]{3})(?![\\p{L}\\d])",
          Pattern.CASE_INSENSITIVE);

  private PersonalIdentifiers() {}

  public static String mask(final String text) {
    return text == null ? null : CURP_OR_NATURAL_RFC.matcher(text).replaceAll("…");
  }

  /** The first and last four characters of the digest, or null if it is too short to mask. */
  public static String maskIdHash(final String idHash) {
    final String value = StringUtils.trimToEmpty(idHash);
    return value.length() < MIN_MASKABLE_ID_HASH_LENGTH
        ? null
        : value.substring(0, 4) + "…" + value.substring(value.length() - 4);
  }
}
