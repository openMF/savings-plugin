/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.provider;

import java.time.LocalDate;
import java.util.regex.Pattern;
import org.apache.fineract.treasury.domain.TreasuryDirection;

/**
 * What a statement of the institution's own bank account says about one entry, beyond its
 * references and its amount. Whoever reads the statement leaves null what its documentation does
 * not define.
 *
 * @param statementReference what the bank calls the statement
 * @param entryReference what the bank calls this entry; never given to another one of the same
 *     account and day
 * @param accountReference the institution's account, by its name in the approved configuration. The
 *     reader resolves what the bank prints; an account number is refused, so that none is stored
 * @param direction seen from the institution
 * @param operationCode kind of operation, unchanged
 * @param booked whether the documentation defines the entry as booked for good. An interim report
 *     is not, and neither is anything that leaves a doubt
 */
public record StatementEntry(
    String statementReference,
    String entryReference,
    String accountReference,
    TreasuryDirection direction,
    LocalDate operationDate,
    LocalDate valueDate,
    String operationCode,
    boolean booked) {
  private static final Pattern ACCOUNT_NUMBER = Pattern.compile("[0-9]{10}");

  public StatementEntry {
    fits("statementReference", statementReference, 100);
    fits("entryReference", entryReference, 100);
    fits("accountReference", accountReference, 100);
    fits("operationCode", operationCode, 20);
    if (accountReference != null && ACCOUNT_NUMBER.matcher(accountReference).find())
      throw new IllegalArgumentException("Name the account; do not state its number.");
  }

  private static void fits(String field, String value, int length) {
    if (value != null && (value.isBlank() || value.length() > length))
      throw new IllegalArgumentException(field + " has 1 to " + length + " characters.");
  }
}
