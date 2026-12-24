/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import java.math.BigDecimal;
import java.util.regex.Pattern;
import org.apache.fineract.creditproduct.CreditProductJson;

/** Input rules shared by the treasury services. Invalid values are refused, never adjusted. */
final class TreasuryInput {
  /** Largest value of DECIMAL(19,6). */
  static final BigDecimal MAXIMUM = new BigDecimal("9999999999999.999999");

  static final int MAXIMUM_PAGE = 200;

  static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_-]{1,39}");
  static final Pattern LAYOUT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,59}");

  /** Names a registered account. Ten digits in a row would be an account number or a CLABE. */
  static final Pattern ACCOUNT =
      Pattern.compile("(?!.*[0-9]{10})[A-Z][A-Z0-9_.:-]{2,99}", Pattern.DOTALL);

  /**
   * Names an entry in an external store, such as {@code vault:treasury/banorte/signing}. URLs,
   * query strings, user info and pasted key material do not match.
   */
  static final Pattern SECURE_REFERENCE =
      Pattern.compile("[a-z][a-z0-9-]{1,30}:[A-Za-z0-9][A-Za-z0-9/._-]{0,199}");

  static final Pattern CATEGORY = Pattern.compile("[A-Z][A-Z0-9_.-]{0,59}");
  private static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}");

  private TreasuryInput() {}

  static <T> T required(String field, T value) {
    if (value == null) throw invalid(field, "A value is required.");
    return value;
  }

  static String matching(String field, String value, Pattern pattern) {
    if (value == null || !pattern.matcher(value).matches())
      throw invalid(field, "The value is missing or has an unsupported format.");
    return value;
  }

  static String idempotencyKey(String value) {
    return matching("idempotencyKey", value, KEY);
  }

  static String optionalAccount(String field, String value) {
    return value == null ? null : matching(field, value, ACCOUNT);
  }

  static String optionalExternalReference(String value) {
    return value == null ? null : text("externalReference", value, 100);
  }

  static String reason(String value) {
    return reason("reason", value);
  }

  static String reason(String field, String value) {
    return text(field, value, 1000);
  }

  private static String text(String field, String value, int maximum) {
    if (value == null
        || value.isBlank()
        || value.length() > maximum
        || value.chars().anyMatch(Character::isISOControl))
      throw invalid(
          field, "Use 1 to " + maximum + " characters, not blank and without control characters.");
    return value;
  }

  /** Requires an exact positive amount in the currency's own precision. */
  static BigDecimal amount(String field, BigDecimal value, Integer digits) {
    if (digits == null) throw invalid("currencyCode", "The currency is not enabled.");
    if (value == null || value.signum() <= 0 || value.compareTo(MAXIMUM) > 0)
      throw invalid(field, "A positive amount is required.");
    if (value.stripTrailingZeros().scale() > digits)
      throw invalid(field, "The currency has at most " + digits + " decimal places.");
    return value;
  }

  static void page(long afterId, int limit) {
    if (afterId < 0 || limit < 1 || limit > MAXIMUM_PAGE)
      throw invalid("pagination", "Use afterId >= 0 and limit 1-" + MAXIMUM_PAGE + ".");
  }

  /** Identifies a request so that a reused idempotency key with other content is detected. */
  static String fingerprint(Object... values) {
    for (int i = 0; i < values.length; i++)
      if (values[i] instanceof BigDecimal amount) values[i] = amount.stripTrailingZeros();
    return CreditProductJson.sha256(CreditProductJson.JSON.toJson(values));
  }
}
