/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpData.Detail;
import org.apache.fineract.treasury.service.StpData.Event;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpData.Movement;
import org.apache.fineract.treasury.service.StpData.Order;
import org.apache.fineract.treasury.service.StpData.OrderStatus;
import org.apache.fineract.treasury.service.StpData.Payment;
import org.apache.fineract.treasury.service.StpData.Source;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side of the STP movements, for users with READ_TREASURY and within their offices. Customers,
 * names and concepts need READ_CLIENT as well, and accounts are never shown in full.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StpMonitor {
  /** The latest order of a payment, and the notice that brought a deposit. */
  private static final String MOVEMENTS =
      " FROM m_treasury_transaction x LEFT JOIN m_treasury_stp_order o ON o.id = (SELECT MAX(l.id)"
          + " FROM m_treasury_stp_order l WHERE l.transaction_id = x.id) LEFT JOIN m_treasury_batch"
          + " b ON b.id = o.batch_id LEFT JOIN m_treasury_stp_event e ON e.id = (SELECT MAX(l.id)"
          + " FROM m_treasury_stp_event l WHERE l.transaction_id = x.id AND l.kind = 'DEPOSIT') LEFT"
          + " JOIN m_treasury_stp_event r ON r.id = (SELECT MAX(l.id) FROM m_treasury_stp_event l"
          + " WHERE l.transaction_id = x.id AND l.status = 'REVIEW') WHERE x.channel = 'STP' AND"
          + TreasuryAccess.VISIBLE;

  private static final String SELECT_MOVEMENT =
      "SELECT x.*, COALESCE(o.tracking_reference, e.tracking_reference) AS tracking_reference,"
          + " COALESCE(o.provider_reference, e.provider_reference) AS provider_reference,"
          + " COALESCE(o.provider_status, e.provider_status) AS provider_status, o.status AS"
          + " order_status, b.internal_reference AS batch_reference, r.reason_code AS review_code";

  private static final Map<String, String> MOVEMENT_ORDER =
      Map.of(
          "createdAt", "x.created_at",
          "businessDate", "x.business_date",
          "reference", "x.internal_reference",
          "amount", "x.amount",
          "currencyCode", "x.currency_code",
          "classification", "x.classification",
          "processingStatus", "x.processing_status");

  private static final Map<String, String> EVENT_ORDER =
      Map.of(
          "receivedAt", "x.received_at",
          "businessDate", "x.business_date",
          "status", "x.status",
          "amount", "x.amount");

  private final TreasuryAccess access;
  private final TreasuryAuthorizationInbox inbox;
  private final JdbcTemplate jdbc;

  /**
   * Null filters match everything.
   *
   * @param reference internal reference of the movement
   * @param externalReference tracking reference, or the reference that STP assigned
   * @param unmatched true for movements whose classification a person has to decide
   */
  public record Filter(
      LocalDate businessDate,
      TreasuryDirection direction,
      Long clientId,
      Long loanId,
      TreasuryProcessingStatus processingStatus,
      String currencyCode,
      TreasuryClassification classification,
      String reference,
      String externalReference,
      Long batchId,
      Boolean unmatched) {}

  public Page<Movement> movements(Filter filter, Window window) {
    access.authorize(TreasuryAccess.READ);
    // Otherwise a filter would tell what the answer withholds.
    if (filter.clientId() != null || filter.loanId() != null)
      access.authorize(TreasuryAuthorizationInbox.READ_CLIENT);
    var where =
        new TreasuryQuery(MOVEMENTS, access.hierarchy())
            .and("x.business_date = ?", filter.businessDate())
            .and("x.direction = ?", TreasuryJdbc.name(filter.direction()))
            .and("x.client_id = ?", filter.clientId())
            .and("x.loan_id = ?", filter.loanId())
            .and("x.processing_status = ?", TreasuryJdbc.name(filter.processingStatus()))
            .and("x.currency_code = ?", filter.currencyCode())
            .and("x.classification = ?", TreasuryJdbc.name(filter.classification()))
            .and("x.internal_reference = ?", filter.reference())
            .and(
                "? IN (x.external_reference, o.tracking_reference, o.provider_reference,"
                    + " e.provider_reference)",
                filter.externalReference())
            .and("o.batch_id = ?", filter.batchId());
    if (filter.unmatched() != null)
      where.and(
          filter.unmatched()
              ? "x.classification = 'UNCLASSIFIED'"
              : "x.classification <> 'UNCLASSIFIED'");
    return where.page(
        jdbc, SELECT_MOVEMENT, window, MOVEMENT_ORDER, "createdAt", "x.id", this::read);
  }

  public Detail movement(long id) {
    access.authorize(TreasuryAccess.READ);
    var movement =
        jdbc
            .query(
                SELECT_MOVEMENT + MOVEMENTS + " AND x.id = ?", this::read, access.hierarchy(), id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new TreasuryErrors.NotFound("STP movement", id));
    boolean masked = isMasked();
    return new Detail(
        movement,
        payment(id, masked),
        jdbc.query(
            "SELECT o.*, b.internal_reference AS batch_reference FROM m_treasury_stp_order o JOIN"
                + " m_treasury_batch b ON b.id = o.batch_id WHERE o.transaction_id = ? ORDER BY"
                + " o.id",
            StpMonitor::order,
            id),
        jdbc.query(
            "SELECT * FROM m_treasury_stp_event WHERE transaction_id = ? ORDER BY id DESC LIMIT ?",
            event(masked),
            id,
            TreasuryInput.MAXIMUM_PAGE));
  }

  /**
   * Everything STP said, including what belongs to no movement, for users of the head office.
   *
   * @param trackingReference exact reference, or null
   */
  public Page<Event> events(
      LocalDate businessDate,
      Kind kind,
      EventStatus status,
      String trackingReference,
      Window window) {
    access.authorizeInstitution(TreasuryAccess.READ);
    return new TreasuryQuery(" FROM m_treasury_stp_event x WHERE 1 = 1")
        .and("x.business_date = ?", businessDate)
        .and("x.kind = ?", TreasuryJdbc.name(kind))
        .and("x.status = ?", TreasuryJdbc.name(status))
        .and("x.tracking_reference = ?", trackingReference)
        .page(jdbc, "SELECT x.*", window, EVENT_ORDER, "receivedAt", "x.id", event(isMasked()));
  }

  private boolean isMasked() {
    return !access.can(TreasuryAuthorizationInbox.READ_CLIENT);
  }

  private Movement read(ResultSet rs, int row) throws SQLException {
    return new Movement(
        inbox.masked(JdbcTreasuryTransactionStore.MAPPER.mapRow(rs, row)),
        rs.getString("tracking_reference"),
        rs.getString("provider_reference"),
        rs.getString("provider_status"),
        TreasuryJdbc.nullableEnum(OrderStatus.class, rs.getString("order_status")),
        rs.getString("batch_reference"),
        rs.getString("review_code"));
  }

  private Payment payment(long id, boolean masked) {
    List<Payment> payments =
        jdbc.query(
            "SELECT * FROM m_treasury_stp_payment WHERE transaction_id = ?",
            (rs, row) ->
                new Payment(
                    masked ? null : TreasuryJdbc.nullableLong(rs, "savings_account_id"),
                    masked ? null : rs.getString("beneficiary_name"),
                    masked ? null : StpData.masked(rs.getString("beneficiary_account")),
                    rs.getString("beneficiary_institution"),
                    masked ? null : rs.getString("concept")),
            id);
    return payments.isEmpty() ? null : payments.getFirst();
  }

  private static Order order(ResultSet rs, int row) throws SQLException {
    return new Order(
        rs.getLong("id"),
        rs.getLong("batch_id"),
        rs.getString("batch_reference"),
        rs.getString("tracking_reference"),
        OrderStatus.valueOf(rs.getString("status")),
        rs.getInt("attempts"),
        TreasuryJdbc.instant(rs, "next_attempt_at"),
        TreasuryJdbc.instant(rs, "claimed_at"),
        rs.getString("provider_reference"),
        rs.getString("provider_status"),
        TreasuryJdbc.instant(rs, "last_checked_at"),
        rs.getString("error_code"),
        TreasuryJdbc.nullableLong(rs, "hold_transaction_id") != null
            && rs.getObject("hold_released_at") == null);
  }

  private static RowMapper<Event> event(boolean masked) {
    return (rs, row) ->
        new Event(
            rs.getLong("id"),
            Source.valueOf(rs.getString("source")),
            Kind.valueOf(rs.getString("kind")),
            rs.getString("tracking_reference"),
            rs.getString("provider_reference"),
            rs.getString("provider_status"),
            Meaning.valueOf(rs.getString("meaning")),
            rs.getString("currency_code"),
            rs.getBigDecimal("amount"),
            masked ? null : StpData.masked(rs.getString("source_account")),
            masked ? null : rs.getString("source_name"),
            rs.getString("source_institution"),
            masked ? null : StpData.masked(rs.getString("destination_account")),
            masked ? null : rs.getString("concept"),
            TreasuryJdbc.instant(rs, "occurred_at"),
            TreasuryJdbc.date(rs, "business_date"),
            TreasuryJdbc.instant(rs, "received_at"),
            EventStatus.valueOf(rs.getString("status")),
            rs.getString("reason_code"),
            TreasuryJdbc.instant(rs, "processed_at"));
  }
}
