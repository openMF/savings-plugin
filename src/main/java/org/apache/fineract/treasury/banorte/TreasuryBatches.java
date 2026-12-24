/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * What the file exchange needs from the treasury domain (WEB-1704 BE-01), which owns batches,
 * signatures and transaction statuses. Until that domain registers an implementation, no file can
 * be prepared.
 *
 * <p>Implementations apply the caller's permissions and office restrictions. The hand-off methods
 * join the caller's database transaction and must accept being called again with the same outcome.
 */
public interface TreasuryBatches {

  /** The batch as it stands now, or empty when it does not exist or the caller may not see it. */
  Optional<Batch> find(String batchReference);

  /**
   * Records that transmission is about to start. Committed before the bank can see the file.
   *
   * @throws H2hException with {@link H2hError#BATCH_NOT_AUTHORIZED} when the batch may not be sent
   */
  void handOffStarting(String batchReference);

  /** Records what is known about the hand-off. It never means that a payment was settled. */
  void handOffFinished(String batchReference, HandOff outcome);

  enum HandOff {
    /** The bank can read, or has read, the file. */
    PUBLISHED,
    /** Proven never to have been readable by the bank. */
    NOT_PUBLISHED,
    /** The bank may or may not have the file. It must not be sent again. */
    UNKNOWN
  }

  /**
   * Whose money moves. Payroll, administrative and unclassified movements deliberately have no
   * value here, so they cannot be handed to the exchange.
   */
  enum FundsGroup {
    CUSTOMER,
    CREDIT_ACCESSORY,
    ENTITY
  }

  /**
   * @param channel execution channel; only {@code BANORTE} may travel in these files
   * @param authorized whether every signature the policy requires is in force. It stays true while
   *     this hand-off is in progress, and becomes false if the batch is cancelled
   * @param authorizedContentHash hash the signatures cover
   * @param contentHash hash of the content as it is now
   */
  record Batch(
      String reference,
      String serviceCode,
      String layoutVersion,
      LocalDate businessDate,
      String channel,
      FundsGroup group,
      String currencyCode,
      String accountReference,
      int transactionCount,
      BigDecimal totalAmount,
      boolean authorized,
      String authorizedContentHash,
      String contentHash,
      List<Line> lines) {
    public Batch {
      lines = List.copyOf(lines);
    }
  }

  /**
   * @param reference our reference, which the bank echoes in its responses
   * @param folio tracking reference of a credit accessory; null for other movements
   */
  record Line(
      String reference,
      String transactionType,
      String channel,
      FundsGroup group,
      String currencyCode,
      BigDecimal amount,
      String sourceAccountReference,
      String destinationAccountReference,
      String folio) {}
}
