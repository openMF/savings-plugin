/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

/** The deposits that STP reports, as the approved classification rules know them. */
class StpInboundTransactionService {
  static final String SOURCE_SYSTEM = "STP";
  static final String CATEGORY = "INCOMING";

  /** Starts the idempotency keys of these movements, so that nobody else can take one. */
  static final String KEY = "STP-EVENT:";

  /** Names an account by its last four digits only. */
  static String reference(String prefix, String account) {
    if (account == null) return null;
    String digits = account.replaceAll("[^0-9]", "");
    return prefix + "-" + digits.substring(Math.max(0, digits.length() - 4));
  }
}
