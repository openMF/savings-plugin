/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpData.OrderStatus;
import org.apache.fineract.treasury.stp.StpProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * The orders behind the lines of STP batches. How far the payment came is the status of its line;
 * the order only knows whether STP was called, and what it said.
 */
@Component
@RequiredArgsConstructor
class StpOrders {
  private static final String SELECT =
      "SELECT o.*, i.processing_status, b.business_date, t.currency_code, t.amount, t.client_id,"
          + " t.office_id, t.internal_reference, p.savings_account_id, p.beneficiary_name,"
          + " p.beneficiary_account, p.beneficiary_institution, p.concept FROM m_treasury_stp_order"
          + " o JOIN m_treasury_batch b ON b.id = o.batch_id JOIN m_treasury_batch_item i ON"
          + " i.batch_id = o.batch_id AND i.transaction_id = o.transaction_id JOIN"
          + " m_treasury_transaction t ON t.id = o.transaction_id JOIN m_treasury_stp_payment p ON"
          + " p.transaction_id = o.transaction_id WHERE ";

  private static final RowMapper<Row> MAPPER =
      (rs, row) ->
          new Row(
              rs.getLong("id"),
              rs.getLong("batch_id"),
              rs.getLong("transaction_id"),
              OrderStatus.valueOf(rs.getString("status")),
              rs.getInt("attempts"),
              TreasuryJdbc.nullableLong(rs, "hold_transaction_id"),
              TreasuryJdbc.nullableLong(rs, "savings_account_id"),
              TreasuryJdbc.nullableLong(rs, "client_id"),
              rs.getLong("office_id"),
              rs.getString("internal_reference"),
              TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
              rs.getString("tracking_reference"),
              rs.getString("provider_reference"),
              TreasuryJdbc.date(rs, "business_date"),
              rs.getString("currency_code"),
              rs.getBigDecimal("amount"),
              rs.getString("beneficiary_name"),
              rs.getString("beneficiary_account"),
              rs.getString("beneficiary_institution"),
              rs.getString("concept"));

  private final TreasurySteps steps;
  private final JdbcTemplate jdbc;

  /**
   * @param line status of the payment in its batch
   */
  record Row(
      long id,
      long batchId,
      long transactionId,
      OrderStatus status,
      int attempts,
      Long holdId,
      Long savingsId,
      Long clientId,
      long officeId,
      String movementReference,
      TreasuryProcessingStatus line,
      String trackingReference,
      String providerReference,
      LocalDate businessDate,
      String currencyCode,
      BigDecimal amount,
      String beneficiaryName,
      String beneficiaryAccount,
      String beneficiaryInstitution,
      String concept) {

    StpProvider.Order toProvider() {
      return new StpProvider.Order(
          trackingReference,
          providerReference,
          businessDate,
          currencyCode,
          amount,
          beneficiaryName,
          beneficiaryAccount,
          beneficiaryInstitution,
          concept);
    }

    /** Accounts and names must not reach a log. */
    @Override
    public String toString() {
      return "Order[" + trackingReference + "]";
    }
  }

  void create(long batchId, long transactionId, String trackingReference) {
    var now = steps.utc();
    jdbc.update(
        "INSERT INTO m_treasury_stp_order(batch_id, transaction_id, tracking_reference, status,"
            + " attempts, created_at, updated_at) VALUES (?, ?, ?, 'PENDING', 0, ?, ?)",
        batchId,
        transactionId,
        trackingReference,
        now,
        now);
  }

  Row lock(long id) {
    // The order alone is locked here; its batch and lines are locked by the batch store.
    jdbc.queryForList(
        "SELECT id FROM m_treasury_stp_order WHERE id = ? FOR UPDATE", Long.class, id);
    return jdbc.query(SELECT + "o.id = ?", MAPPER, id).stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("STP order", id));
  }

  Optional<Row> byTrackingReference(String reference) {
    if (reference == null) return Optional.empty();
    List<Long> ids =
        jdbc.queryForList(
            "SELECT id FROM m_treasury_stp_order WHERE tracking_reference = ?",
            Long.class,
            reference);
    return ids.stream().findFirst().map(this::lock);
  }

  /** The order behind the current attempt to pay, or empty when there is none. */
  Optional<Row> current(long transactionId) {
    return ids(
            "transaction_id = ? AND EXISTS (SELECT 1 FROM m_treasury_batch_item i WHERE i.batch_id"
                + " = o.batch_id AND i.active_transaction_id = o.transaction_id)",
            transactionId)
        .stream()
        .findFirst()
        .map(this::lock);
  }

  /** Committed before STP is called, so that no interruption can lead to a second call. */
  void claim(Row order, Long holdId) {
    var now = steps.utc();
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_stp_order SET status = 'SUBMITTING', claimed_at = ?, attempts ="
                + " attempts + 1, next_attempt_at = NULL, error_code = NULL, hold_transaction_id ="
                + " ?, updated_at = ? WHERE id = ? AND status = 'PENDING'",
            now,
            holdId,
            now,
            order.id()));
  }

  /** What STP said replaces what is known, and what it did not say leaves it as it is. */
  void move(
      Row order,
      OrderStatus next,
      String providerReference,
      String providerStatus,
      String errorCode) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_stp_order SET status = ?, provider_reference ="
                + " COALESCE(provider_reference, ?), provider_status = COALESCE(?,"
                + " provider_status), error_code = ?, next_attempt_at = NULL, updated_at = ? WHERE"
                + " id = ? AND status = ?",
            next.name(),
            providerReference,
            providerStatus,
            errorCode,
            steps.utc(),
            order.id(),
            order.status().name()));
  }

  /** Nothing left this server, so the same order waits for its next attempt. */
  void postpone(Row order, Duration delay, String errorCode, boolean counts) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_stp_order SET status = 'PENDING', next_attempt_at = ?, attempts ="
                + " attempts + ?, error_code = ?, updated_at = ? WHERE id = ? AND status = ?",
            TreasurySteps.utc(steps.now().plus(delay)),
            counts ? 1 : 0,
            errorCode,
            steps.utc(),
            order.id(),
            order.status().name()));
  }

  void checked(long id) {
    var now = steps.utc();
    jdbc.update(
        "UPDATE m_treasury_stp_order SET last_checked_at = ?, updated_at = ? WHERE id = ?",
        now,
        now,
        id);
  }

  void released(long id) {
    var now = steps.utc();
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_stp_order SET hold_released_at = ?, updated_at = ? WHERE id = ? AND"
                + " hold_transaction_id IS NOT NULL AND hold_released_at IS NULL",
            now,
            now,
            id));
  }

  /** Orders whose call was cut off. */
  List<Long> interrupted() {
    return ids("status = 'SUBMITTING' ORDER BY o.id");
  }

  /** Unsent orders whose signatures no longer hold. */
  List<Long> outdated(LocalDate today, long configurationVersion) {
    return ids(
        "status = 'PENDING' AND EXISTS (SELECT 1 FROM m_treasury_batch b WHERE b.id = o.batch_id"
            + " AND (b.business_date <> ? OR b.configuration_version <> ?)) ORDER BY o.id",
        today,
        configurationVersion);
  }

  List<Long> batchesToSend() {
    return jdbc.queryForList(
        "SELECT DISTINCT batch_id FROM m_treasury_stp_order WHERE status = 'PENDING' AND"
            + " (next_attempt_at IS NULL OR next_attempt_at <= ?) ORDER BY batch_id",
        Long.class,
        steps.utc());
  }

  List<Long> toSend(long batchId, int limit) {
    return ids(
        "status = 'PENDING' AND o.batch_id = ? AND (o.next_attempt_at IS NULL OR o.next_attempt_at"
            + " <= ?) ORDER BY o.id LIMIT ?",
        batchId,
        steps.utc(),
        limit);
  }

  /**
   * Orders without a final answer, those never asked about first.
   *
   * @param before only orders that were sent, and asked about, before this moment
   */
  List<Row> toAsk(Instant before, int limit) {
    var moment = TreasurySteps.utc(before);
    return jdbc.query(
        SELECT
            + "o.status IN ('SUBMITTED', 'UNKNOWN') AND i.processing_status IN ('TRANSMITTED',"
            + " 'UNCERTAIN', 'ACKNOWLEDGED') AND COALESCE(o.last_checked_at, o.claimed_at) <= ?"
            + " ORDER BY COALESCE(o.last_checked_at, o.claimed_at), o.id LIMIT ?",
        MAPPER,
        moment,
        limit);
  }

  /** Holds of payments that certainly do not take place. */
  List<Long> toRelease() {
    return ids(
        "hold_transaction_id IS NOT NULL AND o.hold_released_at IS NULL AND EXISTS (SELECT 1 FROM"
            + " m_treasury_batch_item i WHERE i.batch_id = o.batch_id AND i.transaction_id ="
            + " o.transaction_id AND i.processing_status IN ('REJECTED', 'FAILED')) ORDER BY o.id");
  }

  private List<Long> ids(String condition, Object... arguments) {
    return jdbc.queryForList(
        "SELECT o.id FROM m_treasury_stp_order o WHERE o." + condition, Long.class, arguments);
  }
}
