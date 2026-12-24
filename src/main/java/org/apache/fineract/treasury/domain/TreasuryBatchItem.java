/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Membership of a transaction in a batch, with the bank's answer for that line.
 *
 * @param active whether this membership still blocks the transaction from entering another batch
 */
public record TreasuryBatchItem(
    long id,
    long batchId,
    long transactionId,
    int lineNumber,
    BigDecimal amount,
    boolean active,
    TreasuryProcessingStatus processingStatus,
    String externalReference,
    String resultCode,
    Instant acknowledgedAt) {}
