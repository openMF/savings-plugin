/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.service.TreasuryAuthorizationPolicy.Figures;
import org.apache.fineract.treasury.service.TreasuryAuthorizationPolicy.Usage;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Evaluates batches against the approved limits and keeps what each submission was told.
 *
 * <p>A submitted batch uses the limits of its business date until it is rejected or cancelled, or
 * until the bank rejects it or is proven never to have received it. That is read from the batches
 * themselves, so there is no separate counter that could drift from them.
 */
@Component
@RequiredArgsConstructor
class TreasuryLimits {
  private final TreasuryAuthorizationPolicy policy;
  private final JdbcTemplate jdbc;

  /**
   * @param amount total that was submitted, and that the signatures authorize
   * @param exceptionReason the maker's justification for exceeding a limit
   */
  record Recorded(BigDecimal amount, TreasuryLimitEvaluation evaluation, String exceptionReason) {}

  /** Evaluates a batch as if it were submitted now. Nothing is reserved. */
  TreasuryLimitEvaluation evaluate(TreasuryConfiguration configuration, TreasuryBatch batch) {
    var largest =
        jdbc.queryForObject(
            "SELECT MAX(amount) FROM m_treasury_batch_item WHERE batch_id = ?",
            BigDecimal.class,
            batch.id());
    return policy.evaluate(
        configuration,
        new Figures(batch.serviceCode(), batch.transactionCount(), batch.totalAmount(), largest),
        usedByOthers(batch));
  }

  /**
   * Position of the next submission of a day. It must be read before the batch is evaluated:
   * whatever is submitted in between then takes the same position, and only one of the two commits.
   */
  long nextPosition(TreasuryBatch batch) {
    return jdbc.queryForObject(
        "SELECT COALESCE(MAX(day_position), 0) + 1 FROM m_treasury_limit_evaluation WHERE"
            + " currency_code = ? AND business_date = ?",
        Long.class,
        batch.currencyCode(),
        batch.businessDate());
  }

  void record(
      long authorizationId,
      TreasuryBatch batch,
      long position,
      TreasuryLimitEvaluation evaluation,
      String exceptionReason) {
    try {
      jdbc.update(
          "INSERT INTO m_treasury_limit_evaluation(authorization_id, currency_code, business_date,"
              + " day_position, amount, evaluation_json, exception_reason, evaluated_at)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
          authorizationId,
          batch.currencyCode(),
          batch.businessDate(),
          position,
          batch.totalAmount(),
          CreditProductJson.JSON.toJson(evaluation),
          exceptionReason,
          TreasuryAccess.now());
    } catch (DuplicateKeyException e) {
      throw new TreasuryErrors.Conflict(
          "Another batch was submitted at the same moment; submit this one again.");
    }
  }

  Optional<Recorded> recorded(long batchId) {
    return Optional.ofNullable(recorded(List.of(batchId)).get(batchId));
  }

  /** What was recorded for each batch, by batch. Batches without a record are absent. */
  Map<Long, Recorded> recorded(Collection<Long> batchIds) {
    Map<Long, Recorded> result = new HashMap<>();
    if (batchIds.isEmpty()) return result;
    jdbc.query(
        "SELECT a.batch_id, e.amount, e.evaluation_json, e.exception_reason FROM"
            + " m_treasury_limit_evaluation e JOIN m_treasury_authorization a ON a.id ="
            + " e.authorization_id WHERE a.batch_id IN ("
            + String.join(", ", Collections.nCopies(batchIds.size(), "?"))
            + ")",
        rs -> {
          result.put(
              rs.getLong("batch_id"),
              new Recorded(
                  rs.getBigDecimal("amount"),
                  CreditProductJson.JSON.fromJson(
                      rs.getString("evaluation_json"), TreasuryLimitEvaluation.class),
                  rs.getString("exception_reason")));
        },
        batchIds.toArray());
    return result;
  }

  /** Counts every office, whatever the caller may see, because the limits are the institution's. */
  private Map<TreasuryClassification, Usage> usedByOthers(TreasuryBatch batch) {
    Map<TreasuryClassification, Usage> usage = new EnumMap<>(TreasuryClassification.class);
    jdbc.query(
        "SELECT b.classification, SUM(i.amount) AS amount, COUNT(*) AS operations FROM"
            + " m_treasury_batch b JOIN m_treasury_batch_item i ON i.batch_id = b.id WHERE"
            + " b.business_date = ? AND b.currency_code = ? AND b.id <> ? AND"
            + " b.authorization_status IN ('PENDING_CHECKER', 'PENDING_EXCEPTION', 'AUTHORIZED')"
            + " AND i.active_transaction_id IS NOT NULL GROUP BY b.classification",
        rs -> {
          usage.put(
              TreasuryClassification.valueOf(rs.getString("classification")),
              new Usage(rs.getBigDecimal("amount"), rs.getLong("operations")));
        },
        batch.businessDate(),
        batch.currencyCode(),
        batch.id());
    return usage;
  }
}
