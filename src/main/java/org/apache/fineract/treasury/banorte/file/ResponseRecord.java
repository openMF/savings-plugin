/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.math.BigDecimal;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.Meaning;
import org.apache.fineract.treasury.provider.StatementEntry;

/**
 * One normalized record of a bank response, for the processing that follows. Every record is kept,
 * whatever its outcome.
 *
 * @param answeredFileId outbound file the record belongs to, or null when it is not known
 * @param entry what a statement says besides, or null
 */
public record ResponseRecord(
    long id,
    long fileId,
    int line,
    Long answeredFileId,
    String batchReference,
    String internalReference,
    String externalReference,
    String resultCode,
    Meaning meaning,
    Outcome outcome,
    BigDecimal amount,
    String currencyCode,
    StatementEntry entry) {

  public enum Outcome {
    MATCHED,
    /** The same answer for the same operation was already received. */
    DUPLICATE,
    /** The reference is ours, but the amount or currency is not. */
    MISMATCHED,
    /** The reference is missing or is not in the answered file. */
    UNMATCHED
  }
}
