/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;

/** Records treasury movements and their status. It never moves money or posts accounting. */
public interface TreasuryTransactionStore {

  /**
   * Records a movement once per {@code sourceSystem} and {@code idempotencyKey}: a repeated request
   * returns the first record and a different request under the same key is a conflict. The
   * classification always comes from the approved rules, never from the caller.
   */
  TreasuryTransaction record(NewTransaction request);

  /** Classifies, with a reason, a movement that has never been in a batch. */
  TreasuryTransaction classify(
      long id, long expectedVersion, TreasuryTransactionType type, String reason);

  /**
   * Moves an {@code EXTERNAL} movement through its lifecycle. For {@code HOST_TO_HOST} movements,
   * whose progress belongs to their batch, it only cancels an unbatched draft or returns a
   * definitively rejected or failed one to draft for correction.
   */
  TreasuryTransaction advance(
      long id,
      long expectedVersion,
      TreasuryProcessingStatus next,
      String externalReference,
      String reason);

  TreasuryTransaction reconcile(
      long id, long expectedVersion, TreasuryReconciliationStatus next, String reason);

  TreasuryTransaction find(long id);

  /**
   * All movements with a bank reference. More than one is possible: reference uniqueness is not
   * assumed until Banorte and STP confirm its scope.
   */
  List<TreasuryTransaction> findByExternalReference(
      TreasuryChannel channel, String externalReference);

  List<TreasuryTransaction> search(Query query);

  /**
   * @param sourceCategory category in the source system that the classification rules map
   * @param sourceAccountReference registered name of the charged account, not its number
   */
  record NewTransaction(
      String sourceSystem,
      String sourceCategory,
      String idempotencyKey,
      long officeId,
      LocalDate businessDate,
      TreasuryDirection direction,
      TreasuryChannel channel,
      TreasuryExecutionMode executionMode,
      String currencyCode,
      BigDecimal amount,
      Long clientId,
      Long loanId,
      String accessoryFolio,
      String sourceAccountReference,
      String destinationAccountReference,
      String externalReference) {}

  /** Null filters match everything; results are ordered by id after {@code afterId}. */
  record Query(
      LocalDate businessDate,
      TreasuryChannel channel,
      TreasuryClassification classification,
      TreasuryProcessingStatus processingStatus,
      TreasuryReconciliationStatus reconciliationStatus,
      long afterId,
      int limit) {}
}
