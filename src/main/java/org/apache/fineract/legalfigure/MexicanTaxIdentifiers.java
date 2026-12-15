/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Pattern;

/** Structural and checksum checks for individually assigned Mexican identifiers. */
final class MexicanTaxIdentifiers {
  private static final String RFC_ALPHABET = "0123456789ABCDEFGHIJKLMN&OPQRSTUVWXYZ Ñ";
  private static final String CURP_ALPHABET = "0123456789ABCDEFGHIJKLMNÑOPQRSTUVWXYZ";
  private static final Pattern RFC_NATURAL = Pattern.compile("[A-ZÑ&]{4}[0-9]{6}[A-Z0-9]{2}[0-9A]");
  private static final Pattern RFC_LEGAL = Pattern.compile("[A-ZÑ&]{3}[0-9]{6}[A-Z0-9]{2}[0-9A]");
  private static final Pattern CURP =
      Pattern.compile(
          "[A-Z][AEIOUX][A-Z]{2}[0-9]{6}[HMX]"
              + "(?:AS|BC|BS|CC|CL|CM|CS|CH|DF|DG|GT|GR|HG|JC|MC|MN|MS|NT|NL|OC|PL|QT|QR|SP|SL|SR|TC|TS|TL|VZ|YN|ZS|NE)"
              + "[B-DF-HJ-NP-TV-Z]{3}[0-9A-J][0-9]");

  private MexicanTaxIdentifiers() {}

  static String normalize(String value) {
    return value == null
        ? null
        : Normalizer.normalize(value.strip(), Normalizer.Form.NFC).toUpperCase(Locale.ROOT);
  }

  static String normalizeClientIdentifier(String value) {
    return value == null ? null : normalize(value).replace(" ", "");
  }

  static boolean validRfc(String rfc, LegalFigure.PersonType type, LocalDate today) {
    boolean natural = type == LegalFigure.PersonType.NATURAL;
    if (rfc == null || !(natural ? RFC_NATURAL : RFC_LEGAL).matcher(rfc).matches()) {
      return false;
    }
    // SAT's generic invoice identifiers do not individually identify an owner or representative.
    if (rfc.equals("XAXX010101000") || rfc.equals("XEXX010101000")) {
      return false;
    }
    String date = rfc.substring(natural ? 4 : 3, natural ? 10 : 9);
    int century = today.getYear() / 100 * 100;
    if (!validDate(date, century, today) && !validDate(date, century - 100, today)) {
      return false;
    }
    String padded = natural ? rfc : " " + rfc;
    int sum = weightedSum(padded, 12, 13, RFC_ALPHABET);
    int digit = (11 - sum % 11) % 11;
    return padded.charAt(12) == (digit == 10 ? 'A' : '0' + digit);
  }

  static boolean validCurp(String curp, LocalDate today) {
    if (curp == null || !CURP.matcher(curp).matches()) {
      return false;
    }
    int century = Character.isDigit(curp.charAt(16)) ? 1900 : 2000;
    return validDate(curp.substring(4, 10), century, today)
        && curp.charAt(17) == '0' + (10 - weightedSum(curp, 17, 18, CURP_ALPHABET) % 10) % 10;
  }

  private static int weightedSum(String value, int length, int firstWeight, String alphabet) {
    int sum = 0;
    for (int index = 0; index < length; index++) {
      sum += alphabet.indexOf(value.charAt(index)) * (firstWeight - index);
    }
    return sum;
  }

  private static boolean validDate(String date, int century, LocalDate today) {
    try {
      return !LocalDate.of(
              century + Integer.parseInt(date.substring(0, 2)),
              Integer.parseInt(date.substring(2, 4)),
              Integer.parseInt(date.substring(4, 6)))
          .isAfter(today);
    } catch (DateTimeException ex) {
      return false;
    }
  }
}
