/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.provider.StatementEntry;
import org.apache.fineract.treasury.service.TreasuryMatching.Candidate;
import org.apache.fineract.treasury.service.TreasuryMatching.Earlier;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Method;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementSource;
import org.apache.fineract.treasury.stp.StpProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * Entries of bank statements, each once, and the movements they could belong to. What the bank said
 * never changes; only what became of an entry does.
 */
@Component
@RequiredArgsConstructor
class TreasuryStatements {
  static final String FROM =
      " FROM m_treasury_statement_record x LEFT JOIN m_banorte_h2h_file f ON f.id = x.file_id LEFT"
          + " JOIN m_treasury_transaction t ON t.id = x.transaction_id WHERE ";

  static final String SELECT =
      "SELECT x.*, f.file_name, t.internal_reference AS movement_reference";

  static final RowMapper<StatementRecord> MAPPER =
      (rs, row) ->
          new StatementRecord(
              rs.getLong("id"),
              TreasuryChannel.valueOf(rs.getString("channel")),
              StatementSource.valueOf(rs.getString("source")),
              TreasuryJdbc.nullableLong(rs, "file_id"),
              rs.getString("file_name"),
              rs.getObject("line_number", Integer.class),
              TreasuryJdbc.nullableLong(rs, "stp_event_id"),
              rs.getString("statement_reference"),
              rs.getString("entry_reference"),
              rs.getString("account_reference"),
              TreasuryJdbc.nullableEnum(TreasuryDirection.class, rs.getString("direction")),
              rs.getString("currency_code"),
              rs.getBigDecimal("amount"),
              TreasuryJdbc.date(rs, "operation_date"),
              TreasuryJdbc.date(rs, "value_date"),
              rs.getString("internal_reference"),
              rs.getString("external_reference"),
              rs.getString("operation_code"),
              rs.getString("result_code"),
              rs.getString("meaning"),
              rs.getBoolean("booked"),
              TreasuryJdbc.date(rs, "business_date"),
              TreasuryJdbc.instant(rs, "received_at"),
              RecordStatus.valueOf(rs.getString("status")),
              TreasuryJdbc.nullableEnum(Finding.class, rs.getString("reason_code")),
              TreasuryJdbc.nullableEnum(Method.class, rs.getString("method")),
              TreasuryJdbc.nullableLong(rs, "transaction_id"),
              rs.getString("movement_reference"),
              TreasuryJdbc.nullableLong(rs, "earlier_id"),
              TreasuryJdbc.nullableLong(rs, "decided_by"),
              TreasuryJdbc.instant(rs, "decided_at"),
              TreasuryJdbc.nullableLong(rs, "execution_id"),
              rs.getLong("version"));

  /** Files whose last line was not taken yet. */
  private static final String UNFINISHED =
      " FROM m_banorte_h2h_file f WHERE f.direction = 'INBOUND' AND f.status = 'ARCHIVED' AND"
          + " f.family IN ('SYM', 'MT942', 'CEP') AND f.record_count > 0 AND NOT EXISTS (SELECT 1"
          + " FROM m_treasury_statement_record s WHERE s.file_id = f.id AND s.line_number ="
          + " f.record_count)";

  /** A person has not refused the pair of an entry {@code x} and a movement {@code c}. */
  private static final String NOT_REFUSED =
      " AND NOT EXISTS (SELECT 1 FROM m_treasury_match_rejection r WHERE r.record_id = x.id AND"
          + " r.transaction_id = c.id)";

  /**
   * What the next run looks at: new entries, and those whose cause may have ended. Each of these
   * gets another status or another reason, so that none comes back without a change.
   */
  private static final String DUE =
      "SELECT x.id FROM m_treasury_statement_record x WHERE x.status = 'RECEIVED' OR (x.status ="
          + " 'SUGGESTED' AND EXISTS (SELECT 1 FROM m_treasury_transaction c WHERE c.id ="
          + " x.transaction_id AND ((x.reason_code = 'MOVEMENT_NOT_ANSWERED' AND"
          + " c.processing_status NOT IN ('TRANSMITTING', 'TRANSMITTED', 'ACKNOWLEDGED',"
          + " 'UNCERTAIN')) OR (x.reason_code = 'CLASSIFICATION_REQUIRED' AND c.classification <>"
          + " 'UNCLASSIFIED') OR (x.reason_code = 'MOVEMENT_IN_DISCREPANCY' AND"
          + " c.reconciliation_status <> 'DISCREPANCY')))) OR (x.status = 'UNMATCHED' AND"
          + " x.reason_code = 'MOVEMENT_NOT_FOUND' AND (EXISTS (SELECT 1 FROM"
          + " m_treasury_transaction c WHERE c.internal_reference = x.internal_reference"
          + NOT_REFUSED
          + ") OR EXISTS (SELECT 1 FROM m_treasury_transaction c WHERE c.channel = x.channel AND"
          + " c.external_reference = x.external_reference"
          + NOT_REFUSED
          + ") OR EXISTS (SELECT 1 FROM m_treasury_stp_order o JOIN m_treasury_transaction c ON"
          + " c.id = o.transaction_id WHERE o.tracking_reference IN (x.internal_reference,"
          + " x.external_reference)"
          + NOT_REFUSED
          + "))) ORDER BY x.id LIMIT ?";

  /** A movement next to an entry: three times the entry's references, its channel, and itself. */
  private static final String CANDIDATE =
      "SELECT x.*, COALESCE(b.business_date, x.business_date) AS due_date, CASE WHEN"
          + " x.internal_reference = ? OR EXISTS (SELECT 1 FROM m_treasury_stp_order o WHERE"
          + " o.transaction_id = x.id AND o.tracking_reference IN (?, ?)) THEN 1 ELSE 0 END AS"
          + " ours, CASE WHEN x.channel = ? AND x.external_reference = ? THEN 1 ELSE 0 END AS"
          + " theirs, CASE WHEN EXISTS (SELECT 1 FROM m_treasury_stp_order o WHERE"
          + " o.transaction_id = x.id AND o.tracking_reference IN (?, ?) AND (i.batch_id IS NULL"
          + " OR o.batch_id <> i.batch_id)) THEN 1 ELSE 0 END AS outdated, CASE WHEN EXISTS"
          + " (SELECT 1 FROM m_treasury_statement_record m WHERE m.active_transaction_id = x.id AND"
          + " m.source = ? AND m.id <> ?) THEN 1 ELSE 0 END AS matched, CASE WHEN EXISTS (SELECT 1"
          + " FROM m_treasury_match_rejection r WHERE r.record_id = ? AND r.transaction_id = x.id)"
          + " THEN 1 ELSE 0 END AS rejected FROM m_treasury_transaction x LEFT JOIN"
          + " m_treasury_batch_item i ON i.active_transaction_id = x.id LEFT JOIN m_treasury_batch"
          + " b ON b.id = i.batch_id WHERE"
          + TreasuryAccess.VISIBLE;

  /** More movements with one reference than anybody would compare. */
  private static final int CANDIDATES = 20;

  /** How far apart, in days, movements without a common reference are still worth listing. */
  private static final int NEARBY_DAYS = 7;

  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final JdbcTemplate jdbc;

  /** What a new entry says, from whichever file or notice. */
  private record Evidence(
      TreasuryChannel channel,
      StatementSource source,
      Long bankRecordId,
      Long fileId,
      Integer line,
      Long stpEventId,
      StatementEntry entry,
      String currencyCode,
      BigDecimal amount,
      String internalReference,
      String externalReference,
      String resultCode,
      String meaning) {}

  private static final StatementEntry NOTHING_STATED =
      new StatementEntry(null, null, null, null, null, null, null, false);

  /** Files with entries that nobody took yet. */
  List<Long> filesToTake() {
    return jdbc.queryForList("SELECT f.id" + UNFINISHED + " ORDER BY f.id", Long.class);
  }

  /**
   * Takes the next entries of a file.
   *
   * @return how many were taken; zero when none is left
   */
  int take(long fileId, int limit) {
    var entries =
        jdbc.query(
            "SELECT r.*, f.family FROM m_banorte_h2h_response_record r JOIN m_banorte_h2h_file f ON"
                + " f.id = r.file_id WHERE r.file_id = ? AND r.line_number > (SELECT"
                + " COALESCE(MAX(s.line_number), 0) FROM m_treasury_statement_record s WHERE"
                + " s.file_id = ?) ORDER BY r.line_number LIMIT ?",
            (rs, row) ->
                new Evidence(
                    TreasuryChannel.BANORTE,
                    StatementSource.valueOf(rs.getString("family")),
                    rs.getLong("id"),
                    fileId,
                    rs.getInt("line_number"),
                    null,
                    new StatementEntry(
                        rs.getString("statement_reference"),
                        rs.getString("entry_reference"),
                        rs.getString("account_reference"),
                        TreasuryJdbc.nullableEnum(
                            TreasuryDirection.class, rs.getString("direction")),
                        TreasuryJdbc.date(rs, "operation_date"),
                        TreasuryJdbc.date(rs, "value_date"),
                        rs.getString("operation_code"),
                        rs.getBoolean("booked")),
                    rs.getString("currency_code"),
                    rs.getBigDecimal("amount"),
                    text(rs.getString("internal_reference")),
                    text(rs.getString("external_reference")),
                    rs.getString("result_code"),
                    rs.getString("meaning")),
            fileId,
            fileId,
            limit);
    entries.forEach(this::insert);
    return entries.size();
  }

  /** Takes the entry that a notice of STP brought, together with the notice. */
  void take(long stpEventId, StpProvider.Event event) {
    var answer = event.answer();
    // STP repeats the tracking reference of the sender. Ours are those of the payments we sent.
    boolean ours = event.entry().direction() == TreasuryDirection.OUTGOING;
    String tracking = StpData.text(event.trackingReference(), 100);
    insert(
        new Evidence(
            TreasuryChannel.STP,
            StatementSource.STP,
            null,
            null,
            null,
            stpEventId,
            event.entry(),
            answer.currencyCode(),
            answer.amount(),
            ours ? tracking : null,
            ours ? StpData.text(answer.providerReference(), 100) : tracking,
            StpData.text(answer.providerStatus(), 100),
            answer.meaning().name()));
  }

  private void insert(Evidence evidence) {
    var entry = evidence.entry() == null ? NOTHING_STATED : evidence.entry();
    TreasuryJdbc.insert(
        jdbc,
        "INSERT INTO m_treasury_statement_record(channel, source, bank_record_id, file_id,"
            + " line_number, stp_event_id, statement_reference, entry_reference,"
            + " account_reference, direction, currency_code, amount, operation_date, value_date,"
            + " internal_reference, external_reference, operation_code, result_code, meaning,"
            + " booked, business_date, received_at, content_hash, status, version) VALUES (?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED', 0)",
        evidence.channel().name(),
        evidence.source().name(),
        evidence.bankRecordId(),
        evidence.fileId(),
        evidence.line(),
        evidence.stpEventId(),
        entry.statementReference(),
        entry.entryReference(),
        entry.accountReference(),
        TreasuryJdbc.name(entry.direction()),
        evidence.currencyCode(),
        evidence.amount(),
        entry.operationDate(),
        entry.valueDate(),
        evidence.internalReference(),
        evidence.externalReference(),
        entry.operationCode(),
        evidence.resultCode(),
        evidence.meaning(),
        entry.booked(),
        TreasuryAccess.today(),
        steps.utc(),
        // Neither the statement nor whether it is final: a later one repeats entries of earlier
        // ones, and then books what was provisional.
        TreasuryInput.fingerprint(
            entry.entryReference(),
            entry.accountReference(),
            entry.direction(),
            evidence.currencyCode(),
            evidence.amount(),
            entry.operationDate(),
            entry.valueDate(),
            evidence.internalReference(),
            evidence.externalReference(),
            entry.operationCode(),
            evidence.resultCode(),
            evidence.meaning()));
  }

  List<Long> due(int limit) {
    return jdbc.queryForList(DUE, Long.class, limit);
  }

  StatementRecord lock(long id) {
    // The entry alone is locked here; its movement is locked by its own store.
    if (jdbc.queryForList(
            "SELECT id FROM m_treasury_statement_record WHERE id = ? FOR UPDATE", Long.class, id)
        .isEmpty()) throw new TreasuryErrors.NotFound("statement record", id);
    return jdbc.query(SELECT + FROM + "x.id = ?", MAPPER, id).getFirst();
  }

  /** An earlier entry of the same kind of statement with the same number or the same content. */
  Optional<Earlier> earlier(StatementRecord entry) {
    String hash =
        jdbc.queryForObject(
            "SELECT content_hash FROM m_treasury_statement_record WHERE id = ?",
            String.class,
            entry.id());
    // One with the same content explains this one better than one that only has its number. What a
    // person explained as wrong does not stand in the way of what corrects it.
    List<Earlier> found =
        entry.entryReference() == null
            ? earlier("x.content_hash = ?", entry, hash, hash)
            : earlier(
                "x.entry_reference = ? AND COALESCE(x.account_reference, '') = COALESCE(?, '') AND"
                    + " (x.operation_date = ? OR x.content_hash = ?) AND (x.content_hash = ? OR"
                    + " x.status <> 'EXPLAINED')",
                entry,
                hash,
                entry.entryReference(),
                entry.accountReference(),
                entry.operationDate(),
                hash,
                hash);
    return found.stream().findFirst();
  }

  private List<Earlier> earlier(
      String condition, StatementRecord entry, String hash, Object... arguments) {
    List<Object> all = new ArrayList<>(List.of(hash, entry.source().name(), entry.id()));
    for (Object argument : arguments) all.add(argument);
    return jdbc.query(
        "SELECT x.id, x.file_id, CASE WHEN x.content_hash = ? THEN 1 ELSE 0 END AS same_content"
            + " FROM m_treasury_statement_record x WHERE x.source = ? AND x.id < ? AND x.status <>"
            + " 'DUPLICATE' AND "
            + condition
            + " ORDER BY same_content DESC, x.id LIMIT 1",
        (rs, row) ->
            new Earlier(
                rs.getLong("id"),
                TreasuryJdbc.nullableLong(rs, "file_id"),
                rs.getInt("same_content") == 1),
        all.toArray());
  }

  /** Movements that share a reference with an entry. */
  List<Candidate> referenced(StatementRecord entry) {
    return candidates(
        entry,
        " AND x.id IN (SELECT id FROM m_treasury_transaction WHERE internal_reference = ? UNION"
            + " SELECT id FROM m_treasury_transaction WHERE channel = ? AND external_reference = ?"
            + " UNION SELECT transaction_id FROM m_treasury_stp_order WHERE tracking_reference IN"
            + " (?, ?)) ORDER BY x.id LIMIT "
            + CANDIDATES,
        entry.internalReference(),
        entry.channel().name(),
        entry.externalReference(),
        entry.internalReference(),
        entry.externalReference());
  }

  /** Movements that merely look alike, for a person to choose from. */
  List<Candidate> similar(StatementRecord entry) {
    if (!TreasuryMatching.isComplete(entry)) return List.of();
    LocalDate day = entry.operationDate();
    return candidates(
        entry,
        " AND x.channel = ? AND x.direction = ? AND x.currency_code = ? AND x.amount = ? AND"
            + " x.processing_status NOT IN ('REJECTED', 'FAILED', 'CANCELLED') AND"
            + " x.reconciliation_status <> 'RECONCILED' AND COALESCE(b.business_date,"
            + " x.business_date) BETWEEN ? AND ? ORDER BY x.id LIMIT "
            + CANDIDATES,
        entry.channel().name(),
        entry.direction().name(),
        entry.currencyCode(),
        entry.amount(),
        day.minusDays(NEARBY_DAYS),
        day.plusDays(NEARBY_DAYS));
  }

  Candidate candidate(StatementRecord entry, long transactionId) {
    return candidates(entry, " AND x.id = ?", transactionId).stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("transaction", transactionId));
  }

  private List<Candidate> candidates(StatementRecord entry, String condition, Object... arguments) {
    List<Object> all = new ArrayList<>();
    all.add(entry.internalReference());
    all.add(entry.internalReference());
    all.add(entry.externalReference());
    all.add(entry.channel().name());
    all.add(entry.externalReference());
    all.add(entry.internalReference());
    all.add(entry.externalReference());
    all.add(entry.source().name());
    all.add(entry.id());
    all.add(entry.id());
    all.add(access.hierarchy());
    for (Object argument : arguments) all.add(argument);
    return jdbc.query(
        CANDIDATE + condition,
        (rs, row) ->
            new Candidate(
                JdbcTreasuryTransactionStore.MAPPER.mapRow(rs, row),
                TreasuryJdbc.date(rs, "due_date"),
                rs.getInt("ours") == 1,
                rs.getInt("theirs") == 1,
                rs.getInt("outdated") == 1,
                rs.getInt("matched") == 1,
                rs.getInt("rejected") == 1),
        all.toArray());
  }

  /**
   * @param earlierId entry that this one repeats or contradicts, or null
   * @param executionId run that decided it, or null when a person did
   */
  void decide(
      StatementRecord entry,
      RecordStatus status,
      Finding reason,
      Long transactionId,
      Long earlierId,
      Long executionId) {
    TreasuryJdbc.requireOne(
        update(
            "UPDATE m_treasury_statement_record SET status = ?, reason_code = ?, method = ?,"
                + " transaction_id = ?, active_transaction_id = ?, earlier_id = ?, execution_id ="
                + " ?, decided_by = ?, decided_at = ?, version = version + 1 WHERE id = ? AND"
                + " version = ?",
            status.name(),
            TreasuryJdbc.name(reason),
            (executionId == null ? Method.MANUAL : Method.AUTOMATIC).name(),
            transactionId,
            status == RecordStatus.MATCHED ? transactionId : null,
            earlierId,
            executionId,
            access.actor(),
            steps.utc(),
            entry.id(),
            entry.version()));
  }

  /** Lets the next run look at an entry as if it had just arrived. */
  void reopen(StatementRecord entry) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_statement_record SET status = 'RECEIVED', reason_code = NULL, method"
                + " = NULL, transaction_id = NULL, active_transaction_id = NULL, earlier_id = NULL,"
                + " execution_id = NULL, decided_by = NULL, decided_at = NULL, version = version +"
                + " 1 WHERE id = ? AND version = ?",
            entry.id(),
            entry.version()));
  }

  void refuse(StatementRecord entry, long transactionId) {
    jdbc.update(
        "INSERT INTO m_treasury_match_rejection(record_id, transaction_id, rejected_by,"
            + " rejected_at) VALUES (?, ?, ?, ?)",
        entry.id(),
        transactionId,
        access.actor(),
        steps.utc());
  }

  /** Whether another entry in one of these states concerns the movement. */
  boolean concerns(long transactionId, long exceptEntry, RecordStatus... states) {
    for (var state : states)
      if (!jdbc.queryForList(
              "SELECT id FROM m_treasury_statement_record WHERE transaction_id = ? AND status = ?"
                  + " AND id <> ? LIMIT 1",
              Long.class,
              transactionId,
              state.name(),
              exceptEntry)
          .isEmpty()) return true;
    return false;
  }

  private int update(String sql, Object... arguments) {
    try {
      return jdbc.update(sql, arguments);
    } catch (DuplicateKeyException e) {
      throw new TreasuryErrors.Conflict("Another entry was matched with this movement meanwhile.");
    }
  }

  private static String text(String reference) {
    return reference == null || reference.isBlank() ? null : reference;
  }
}
