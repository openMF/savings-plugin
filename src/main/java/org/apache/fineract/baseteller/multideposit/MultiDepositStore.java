/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.AllocationStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Balance;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Denomination;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** SQL access to the session tables. Callers own authorization and transactions. */
@Component
@RequiredArgsConstructor
public class MultiDepositStore {

  private static final String SESSION_SQL =
      "SELECT s.* FROM m_base_teller_deposit_session s JOIN m_office o ON o.id=s.office_id"
          + " WHERE s.id=? AND o.hierarchy LIKE ?";

  private final JdbcTemplate jdbc;

  /** Takes the custody mutex shared by every Base Teller cash writer. */
  public void lockCustody() {
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    jdbc.queryForObject("SELECT id FROM m_cash_exchange_mutex WHERE id=1 FOR UPDATE", Long.class);
  }

  /** The session within the actor's office scope, optionally row-locked; null when not visible. */
  public SessionRow session(final Long id, final String hierarchy, final boolean lock) {
    final List<SessionRow> rows =
        jdbc.query(
            SESSION_SQL + (lock ? " FOR UPDATE OF s" : ""), (rs, i) -> session(rs), id, hierarchy);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public List<AllocationRow> allocations(final Long sessionId) {
    return jdbc.query(
        "SELECT * FROM m_base_teller_deposit_session_allocation WHERE session_id=? ORDER BY"
            + " sequence_no",
        (rs, i) -> allocation(rs),
        sessionId);
  }

  public AllocationRow allocation(final Long id) {
    final List<AllocationRow> rows =
        jdbc.query(
            "SELECT * FROM m_base_teller_deposit_session_allocation WHERE id=?",
            (rs, i) -> allocation(rs),
            id);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public AllocationRow allocationByKey(final String key) {
    final List<AllocationRow> rows =
        jdbc.query(
            "SELECT * FROM m_base_teller_deposit_session_allocation WHERE idempotency_key=?",
            (rs, i) -> allocation(rs),
            key);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public List<Denomination> cash(final Long sessionId, final String direction, final Long ownerId) {
    return jdbc.query(
        "SELECT denomination_identifier,denomination_type,denomination_value,quantity,line_total"
            + " FROM m_base_teller_deposit_session_cash WHERE session_id=? AND direction=? AND"
            + (("RECEIVED".equals(direction)) ? " tender_id=?" : " change_id=?")
            + " ORDER BY denomination_value DESC,denomination_identifier",
        (rs, i) ->
            new Denomination(
                rs.getString(1),
                rs.getString(2),
                rs.getBigDecimal(3),
                rs.getLong(4),
                rs.getBigDecimal(5)),
        sessionId,
        direction,
        ownerId);
  }

  public void insertCash(
      final Long sessionId,
      final Long tenderId,
      final Long changeId,
      final String direction,
      final List<Denomination> lines) {
    for (Denomination line : lines) {
      jdbc.update(
          "INSERT INTO m_base_teller_deposit_session_cash(session_id,tender_id,change_id,direction,"
              + "denomination_identifier,denomination_type,denomination_value,quantity,line_total)"
              + " VALUES (?,?,?,?,?,?,?,?,?)",
          sessionId,
          tenderId,
          changeId,
          direction,
          line.denominationId(),
          line.denominationType(),
          line.value(),
          line.quantity(),
          line.lineTotal());
    }
  }

  /** Appends one audit event. {@code key} is set only on the event that consumed a client key. */
  public void event(
      final Long sessionId,
      final String type,
      final String key,
      final String fingerprint,
      final Long actorId,
      final BigDecimal amount,
      final long versionAfter,
      final String detail) {
    jdbc.update(
        "INSERT INTO m_base_teller_deposit_session_event(session_id,event_type,idempotency_key,"
            + "request_fingerprint,actor_id,amount,version_after,detail,created_on_utc)"
            + " VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
        sessionId,
        type,
        key,
        fingerprint,
        actorId,
        amount,
        versionAfter,
        detail);
  }

  /** Writes new totals and status with a version increment; returns the new version. */
  public long update(
      final SessionRow s,
      final SessionStatus status,
      final BigDecimal received,
      final BigDecimal allocated,
      final BigDecimal reserved,
      final BigDecimal change,
      final String reconciliationReason) {
    final int rows =
        jdbc.update(
            "UPDATE m_base_teller_deposit_session SET status=?,cash_received_total=?,"
                + "allocated_total=?,reserved_total=?,change_delivered_total=?,"
                + "reconciliation_reason=?,version=version+1,updated_on_utc=CURRENT_TIMESTAMP"
                + " WHERE id=? AND version=?",
            status.name(),
            received,
            allocated,
            reserved,
            change,
            reconciliationReason,
            s.id(),
            s.version());
    if (rows != 1) {
      throw MultiDepositValidation.invalid(
          "version.conflict", "The session changed concurrently; reload it and retry.");
    }
    return s.version() + 1;
  }

  public void shortfall(
      final Long sessionId,
      final Long accountId,
      final BigDecimal requested,
      final BigDecimal amount) {
    jdbc.update(
        "UPDATE m_base_teller_deposit_session SET shortfall_account_id=?,"
            + "shortfall_requested_amount=?,shortfall_amount=? WHERE id=?",
        accountId,
        requested,
        amount,
        sessionId);
  }

  public boolean activeSessionExists(
      final Long cashierId, final String currencyCode, final LocalDate date) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM m_base_teller_deposit_session WHERE cashier_id=? AND"
                + " currency_code=? AND business_date=? AND status IN"
                + " ('OPEN','AWAITING_ADDITIONAL_CASH','RECONCILIATION_REQUIRED'))",
            Boolean.class,
            cashierId,
            currencyCode,
            date));
  }

  static SessionRow session(final ResultSet rs) throws SQLException {
    return new SessionRow(
        rs.getLong("id"),
        rs.getString("reference"),
        rs.getString("idempotency_key"),
        rs.getString("request_fingerprint"),
        SessionStatus.valueOf(rs.getString("status")),
        rs.getLong("version"),
        rs.getLong("client_id"),
        rs.getLong("office_id"),
        rs.getLong("teller_id"),
        rs.getLong("cashier_id"),
        rs.getLong("staff_id"),
        rs.getLong("created_by"),
        rs.getObject("business_date", LocalDate.class),
        rs.getString("currency_code"),
        rs.getInt("decimal_places"),
        rs.getLong("payment_type_id"),
        rs.getBigDecimal("cash_received_total"),
        rs.getBigDecimal("allocated_total"),
        rs.getBigDecimal("reserved_total"),
        rs.getBigDecimal("change_delivered_total"),
        rs.getObject("shortfall_account_id", Long.class),
        rs.getBigDecimal("shortfall_requested_amount"),
        rs.getBigDecimal("shortfall_amount"),
        rs.getString("closing_idempotency_key"),
        rs.getString("closing_fingerprint"),
        rs.getObject("closed_by", Long.class),
        rs.getString("closing_reason"),
        rs.getString("reconciliation_reason"),
        rs.getObject("created_on_utc", OffsetDateTime.class),
        rs.getObject("completed_on_utc", OffsetDateTime.class),
        rs.getObject("cancelled_on_utc", OffsetDateTime.class));
  }

  static AllocationRow allocation(final ResultSet rs) throws SQLException {
    return new AllocationRow(
        rs.getLong("id"),
        rs.getLong("session_id"),
        rs.getInt("sequence_no"),
        rs.getString("reference"),
        rs.getString("idempotency_key"),
        rs.getString("request_fingerprint"),
        rs.getString("native_idempotency_key"),
        rs.getString("funding_type"),
        rs.getLong("savings_account_id"),
        rs.getBigDecimal("amount"),
        AllocationStatus.valueOf(rs.getString("status")),
        rs.getObject("deposit_id", Long.class),
        rs.getObject("savings_transaction_id", Long.class),
        rs.getString("failure_message"),
        rs.getLong("created_by"),
        rs.getObject("created_on_utc", OffsetDateTime.class),
        rs.getObject("resolved_on_utc", OffsetDateTime.class));
  }

  public record SessionRow(
      Long id,
      String reference,
      String idempotencyKey,
      String fingerprint,
      SessionStatus status,
      long version,
      Long clientId,
      Long officeId,
      Long tellerId,
      Long cashierId,
      Long staffId,
      Long createdBy,
      LocalDate businessDate,
      String currencyCode,
      int decimalPlaces,
      Long paymentTypeId,
      BigDecimal received,
      BigDecimal allocated,
      BigDecimal reserved,
      BigDecimal change,
      Long shortfallAccountId,
      BigDecimal shortfallRequested,
      BigDecimal shortfallAmount,
      String closingKey,
      String closingFingerprint,
      Long closedBy,
      String closingReason,
      String reconciliationReason,
      OffsetDateTime createdOn,
      OffsetDateTime completedOn,
      OffsetDateTime cancelledOn) {

    public Balance balance() {
      return MultiDepositBalance.of(received, allocated, reserved, change, decimalPlaces);
    }
  }

  public record AllocationRow(
      Long id,
      Long sessionId,
      int sequence,
      String reference,
      String idempotencyKey,
      String fingerprint,
      String nativeKey,
      String fundingType,
      Long savingsAccountId,
      BigDecimal amount,
      AllocationStatus status,
      Long depositId,
      Long savingsTransactionId,
      String failureMessage,
      Long createdBy,
      OffsetDateTime createdOn,
      OffsetDateTime resolvedOn) {

    public boolean cash() {
      return "CASH".equals(fundingType);
    }
  }
}
