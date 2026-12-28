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
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpData.Source;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** What STP said, each event once. Its content never changes; the jobs only add its outcome. */
@Component
@RequiredArgsConstructor
class StpEvents {
  private static final int REFERENCE = 100;

  private static final RowMapper<Row> MAPPER =
      (rs, row) ->
          new Row(
              rs.getLong("id"),
              Kind.valueOf(rs.getString("kind")),
              rs.getString("tracking_reference"),
              rs.getString("provider_reference"),
              rs.getString("provider_status"),
              Meaning.valueOf(rs.getString("meaning")),
              rs.getString("currency_code"),
              rs.getBigDecimal("amount"),
              rs.getString("source_account"),
              rs.getString("source_institution"),
              rs.getString("destination_account"),
              TreasuryJdbc.date(rs, "business_date"),
              EventStatus.valueOf(rs.getString("status")),
              rs.getString("reason_code"),
              TreasuryJdbc.nullableLong(rs, "order_id"),
              TreasuryJdbc.nullableLong(rs, "transaction_id"),
              TreasuryJdbc.nullableLong(rs, "execution_id"));

  private final TreasurySteps steps;
  private final TreasuryStatements statements;
  private final JdbcTemplate jdbc;

  record Row(
      long id,
      Kind kind,
      String trackingReference,
      String providerReference,
      String providerStatus,
      Meaning meaning,
      String currencyCode,
      BigDecimal amount,
      String sourceAccount,
      String sourceInstitution,
      String destinationAccount,
      LocalDate businessDate,
      EventStatus status,
      String reasonCode,
      Long orderId,
      Long transactionId,
      Long executionId) {

    /** Accounts must not reach a log. */
    @Override
    public String toString() {
      return "Event[" + id + "]";
    }
  }

  /**
   * Keeps an event, unless it is already there.
   *
   * @param messageSha256 evidence of the message it came in, or null
   * @return whether it is new
   * @throws TreasuryErrors.Conflict when STP used the same identifier for something else
   */
  boolean store(
      Source source,
      StpProvider.Event event,
      String contract,
      String messageSha256,
      long receivedBy) {
    var answer = event.answer();
    var from = event.source() == null ? new StpProvider.Party(null, null, null) : event.source();
    var to =
        event.destination() == null ? new StpProvider.Party(null, null, null) : event.destination();
    // Compared as STP stated it, before any text is shortened to fit.
    String hash =
        TreasuryInput.fingerprint(
            event.trackingReference(),
            answer.meaning(),
            answer.providerReference(),
            answer.providerStatus(),
            answer.amount(),
            answer.currencyCode(),
            String.valueOf(answer.occurredAt()),
            from.account(),
            from.name(),
            from.institution(),
            to.account(),
            to.name(),
            to.institution(),
            event.concept());
    if (event.entry() != null)
      hash = TreasuryInput.fingerprint(hash, CreditProductJson.JSON.toJson(event.entry()));
    var earlier =
        jdbc.queryForList(
            "SELECT content_hash FROM m_treasury_stp_event WHERE source = ? AND kind = ? AND"
                + " event_key = ?",
            String.class,
            source.name(),
            event.kind().name(),
            event.eventId());
    if (!earlier.isEmpty()) {
      // The key of an answer already covers what it says; see queryKey.
      if (source == Source.QUERY || hash.equals(earlier.getFirst())) return false;
      throw new Contradiction();
    }
    long id =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_stp_event(source, kind, event_key, content_hash, message_sha256,"
                + " contract_version, tracking_reference, provider_reference, provider_status, meaning,"
                + " currency_code, amount, occurred_at, source_account, source_name,"
                + " source_institution, destination_account, destination_name, concept, business_date,"
                + " received_by, received_at, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED')",
            source.name(),
            event.kind().name(),
            event.eventId(),
            hash,
            messageSha256,
            contract,
            StpData.text(event.trackingReference(), REFERENCE),
            StpData.text(answer.providerReference(), REFERENCE),
            StpData.text(answer.providerStatus(), REFERENCE),
            answer.meaning().name(),
            StpData.text(answer.currencyCode(), 10),
            answer.amount(),
            answer.occurredAt() == null ? null : TreasurySteps.utc(answer.occurredAt()),
            StpData.text(from.account(), 40),
            StpData.text(from.name(), 150),
            StpData.text(from.institution(), 40),
            StpData.text(to.account(), 40),
            StpData.text(to.name(), 150),
            StpData.text(event.concept(), 210),
            TreasuryAccess.today(),
            receivedBy,
            steps.utc());
    if (event.entry() != null) statements.take(id, event);
    return true;
  }

  /** The same identifier with other content. The first one stays; nobody can replace it. */
  static final class Contradiction extends TreasuryErrors.Conflict {
    private Contradiction() {
      super("STP already reported something else under this identifier.");
    }
  }

  Row lock(long id) {
    return jdbc
        .query("SELECT * FROM m_treasury_stp_event WHERE id = ? FOR UPDATE", MAPPER, id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("STP event", id));
  }

  /** Events nobody looked at yet, and those a person returned after correcting their cause. */
  List<Long> due(int limit) {
    return jdbc.queryForList(
        "SELECT e.id FROM m_treasury_stp_event e WHERE e.status = 'RECEIVED' OR (e.status ="
            + " 'REVIEW' AND EXISTS (SELECT 1 FROM m_treasury_processing_issue i WHERE i.kind ="
            + " 'STP_EVENT' AND i.resource_id = e.id AND i.status = 'WAITING' AND"
            + " i.next_attempt_at <= ?)) ORDER BY e.id LIMIT ?",
        Long.class,
        steps.utc(),
        limit);
  }

  /**
   * @param executionId run that decided it
   */
  void conclude(
      Row event,
      EventStatus status,
      String reasonCode,
      Long orderId,
      Long transactionId,
      long executionId) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_stp_event SET status = ?, reason_code = ?, order_id = ?,"
                + " transaction_id = ?, execution_id = ?, processed_at = ? WHERE id = ?",
            status.name(),
            reasonCode,
            orderId,
            transactionId,
            executionId,
            steps.utc(),
            event.id()));
  }

  /** Whether another deposit came with the same reference from the same institution. */
  boolean hasTwin(Row deposit) {
    return !jdbc.queryForList(
            "SELECT id FROM m_treasury_stp_event WHERE kind = 'DEPOSIT' AND id <> ? AND"
                + " tracking_reference = ? AND transaction_id IS NOT NULL AND"
                + " COALESCE(source_institution, '') = COALESCE(?, '') LIMIT 1",
            Long.class,
            deposit.id(),
            deposit.trackingReference(),
            deposit.sourceInstitution())
        .isEmpty();
  }

  /** Orders about which STP said the same before get no second event. */
  static String queryKey(long orderId, StpProvider.Answer answer) {
    return orderId
        + ":"
        + TreasuryInput.fingerprint(
            answer.meaning(),
            answer.providerReference(),
            answer.providerStatus(),
            answer.amount(),
            answer.currencyCode());
  }
}
