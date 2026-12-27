/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryBatchItem;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;

/** Groups transactions of one contracted service into the unit that is signed and sent. */
public interface TreasuryBatchStore {

  /**
   * Creates a draft with fixed content for today's business date. Every transaction must be
   * eligible for the service; one that is still live in another batch is refused.
   */
  TreasuryBatch create(NewBatch request);

  /**
   * Records file-level progress and carries it to the lines that share it. Readiness and
   * transmission need the batch's channel enabled, an intact authorization and today's business
   * date. {@code ACCEPTED} and {@code SETTLED} are not accepted here: they follow from the lines,
   * as does everything after the transmission of STP orders has begun.
   */
  TreasuryBatch advance(
      long id,
      long expectedVersion,
      TreasuryProcessingStatus next,
      String externalReference,
      String reason);

  /** Withdraws a batch that was never transmitted and releases its transactions. */
  TreasuryBatch cancel(long id, long expectedVersion, String reason);

  /**
   * Records the bank's answer for one line. Repeating the same answer changes nothing. The batch
   * becomes accepted, settled or rejected once every line has an answer.
   */
  TreasuryBatchItem recordItemResult(long batchId, long transactionId, ItemResult result);

  TreasuryBatch find(long id);

  List<TreasuryBatchItem> items(long batchId);

  List<TreasuryBatch> search(Query query);

  record NewBatch(String serviceCode, String idempotencyKey, List<Long> transactionIds) {}

  record ItemResult(
      TreasuryProcessingStatus status,
      String externalReference,
      String resultCode,
      String reason) {}

  record Query(
      LocalDate businessDate,
      TreasuryProcessingStatus processingStatus,
      TreasuryAuthorizationStatus authorizationStatus,
      long afterId,
      int limit) {}
}
