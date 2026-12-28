/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.file.H2hFile.Direction;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.Meaning;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.provider.StatementEntry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Files, their history and the records of bank responses, in the tenant's own database. */
public class H2hFileStore {

  enum Event {
    STATUS_CHANGED,
    RETRY_SCHEDULED,
    DUPLICATE_RECEIVED
  }

  private static final RowMapper<H2hFile> FILE =
      (rs, row) ->
          new H2hFile(
              rs.getLong("id"),
              Direction.valueOf(rs.getString("direction")),
              rs.getString("profile_reference"),
              rs.getString("configuration_version"),
              rs.getString("correlation_id"),
              rs.getString("batch_reference"),
              rs.getString("service_code"),
              rs.getString("family"),
              rs.getString("layout_version"),
              rs.getObject("answered_file_id", Long.class),
              rs.getString("file_name"),
              rs.getObject("business_date", LocalDate.class),
              rs.getObject("record_count", Integer.class),
              rs.getBigDecimal("total_amount"),
              rs.getString("currency_code"),
              rs.getString("content_sha256"),
              rs.getString("file_sha256"),
              H2hFileStatus.valueOf(rs.getString("status")),
              rs.getString("error_code") == null
                  ? null
                  : H2hError.valueOf(rs.getString("error_code")),
              rs.getInt("attempts"),
              instant(rs, "next_attempt_at"),
              instant(rs, "created_at"),
              instant(rs, "updated_at"),
              rs.getLong("version"));

  private static final RowMapper<ResponseRecord> RECORD =
      (rs, row) ->
          new ResponseRecord(
              rs.getLong("id"),
              rs.getLong("file_id"),
              rs.getInt("line_number"),
              rs.getObject("answered_file_id", Long.class),
              rs.getString("batch_reference"),
              rs.getString("internal_reference"),
              rs.getString("external_reference"),
              rs.getString("result_code"),
              Meaning.valueOf(rs.getString("meaning")),
              ResponseRecord.Outcome.valueOf(rs.getString("outcome")),
              rs.getBigDecimal("amount"),
              rs.getString("currency_code"),
              entry(rs));

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final Clock clock;

  public H2hFileStore(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(manager);
    this.clock = clock;
  }

  /**
   * Runs one step of the exchange. Steps commit on their own, around the file operations between
   * them, so they must not be part of a longer transaction that could undo them later.
   */
  <T> T step(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Files cannot be exchanged inside a database transaction.");
  }

  Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  H2hFile get(long id) {
    return first("id = ?", id)
        .orElseThrow(() -> new IllegalStateException("Exchange file " + id + " was not found."));
  }

  Optional<H2hFile> find(String profileReference, long id) {
    return first("id = ? AND profile_reference = ?", id, profileReference);
  }

  Optional<H2hFile> forBatch(String batchReference) {
    return first("batch_reference = ?", batchReference);
  }

  Optional<H2hFile> outbound(String profileReference, String name) {
    return first(
        "direction = 'OUTBOUND' AND profile_reference = ? AND file_name = ?",
        profileReference,
        name);
  }

  Optional<H2hFile> byIdentity(String profileReference, Direction direction, String identity) {
    return first(
        "profile_reference = ? AND direction = ? AND identity_key = ?",
        profileReference,
        direction.name(),
        identity);
  }

  /**
   * Locks a file for one step, or returns empty when another process is working on it. It must be
   * the first statement of the step: under REPEATABLE READ it also fixes what the step can see.
   */
  Optional<H2hFile> lock(long id) {
    return first("id = ? FOR UPDATE SKIP LOCKED", id);
  }

  /** Next number for a service and day. A unique key settles races between two writers. */
  int nextSequence(String profileReference, String prefix, LocalDate businessDate) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(file_sequence), 0) + 1 FROM m_banorte_h2h_file WHERE"
                + " profile_reference = ? AND file_prefix = ? AND business_date = ?",
            Integer.class,
            profileReference,
            prefix,
            businessDate));
  }

  /** Outbound files that a previous run left unfinished and that may be tried again now. */
  List<Long> unfinished(String profileReference, Instant interruptedBefore, int limit) {
    return jdbc.queryForList(
        "SELECT id FROM m_banorte_h2h_file WHERE profile_reference = ? AND direction = 'OUTBOUND'"
            + " AND status IN ('GENERATED', 'ENCRYPTED', 'PUBLISHING') AND (next_attempt_at <= ? OR"
            + " (next_attempt_at IS NULL AND updated_at <= ?)) ORDER BY id LIMIT ?",
        Long.class,
        profileReference,
        utc(now()),
        utc(interruptedBefore),
        limit);
  }

  /** Inserts a file with its first event. Column names are constants of this package. */
  long insert(Map<String, Object> values, H2hFileStatus status, long actor) {
    var row = new LinkedHashMap<>(values);
    var now = utc(now());
    row.put("status", status.name());
    row.put("attempts", 0);
    row.put("created_by", actor);
    row.put("created_at", now);
    row.put("updated_at", now);
    row.put("version", 0L);
    long id = insert("m_banorte_h2h_file", row);
    event(id, Event.STATUS_CHANGED, null, status, null, (String) row.get("correlation_id"), actor);
    return id;
  }

  /** Moves a file to its next status. A new status starts without error or failed attempts. */
  H2hFile move(
      H2hFile file, H2hFileStatus next, H2hError error, Map<String, Object> changes, long actor) {
    if (!file.status().next().contains(next))
      throw new IllegalStateException(
          "An exchange file cannot go from " + file.status() + " to " + next + ".");
    var all = new LinkedHashMap<>(changes);
    all.put("status", next.name());
    all.put("error_code", error == null ? null : error.name());
    all.put("attempts", 0);
    all.put("next_attempt_at", null);
    update(file, all);
    event(file.id(), Event.STATUS_CHANGED, file.status(), next, error, file.correlationId(), actor);
    return get(file.id());
  }

  H2hFile retryLater(H2hFile file, H2hError error, Instant next, long actor) {
    var changes = new LinkedHashMap<String, Object>();
    changes.put("error_code", error.name());
    changes.put("attempts", file.attempts() + 1);
    changes.put("next_attempt_at", utc(next));
    update(file, changes);
    event(
        file.id(),
        Event.RETRY_SCHEDULED,
        file.status(),
        file.status(),
        error,
        file.correlationId(),
        actor);
    return get(file.id());
  }

  void duplicate(H2hFile file, long actor) {
    event(
        file.id(),
        Event.DUPLICATE_RECEIVED,
        file.status(),
        file.status(),
        null,
        file.correlationId(),
        actor);
  }

  /**
   * Makes answers to the same file take turns, so that two files with the same answer cannot both
   * miss the other. The update changes nothing: depending on the isolation level it waits for the
   * other step, or fails and leaves this file for the next run.
   */
  void takeTurn(long answeredFileId) {
    jdbc.update(
        "UPDATE m_banorte_h2h_file SET updated_at = updated_at WHERE id = ?", answeredFileId);
  }

  void addRecord(ResponseRecord entry) {
    var row = new LinkedHashMap<String, Object>();
    row.put("file_id", entry.fileId());
    row.put("line_number", entry.line());
    row.put("answered_file_id", entry.answeredFileId());
    row.put("batch_reference", entry.batchReference());
    row.put("internal_reference", entry.internalReference());
    row.put("external_reference", entry.externalReference());
    row.put("result_code", entry.resultCode());
    row.put("meaning", entry.meaning().name());
    row.put("outcome", entry.outcome().name());
    row.put("amount", entry.amount());
    row.put("currency_code", entry.currencyCode());
    if (entry.entry() != null) {
      row.put("statement_reference", entry.entry().statementReference());
      row.put("entry_reference", entry.entry().entryReference());
      row.put("account_reference", entry.entry().accountReference());
      row.put("direction", name(entry.entry().direction()));
      row.put("operation_date", entry.entry().operationDate());
      row.put("value_date", entry.entry().valueDate());
      row.put("operation_code", entry.entry().operationCode());
      row.put("booked", entry.entry().booked());
    }
    insert("m_banorte_h2h_response_record", row);
  }

  /** Whether an earlier record of the same family already gave exactly this answer. */
  boolean isRepeated(long answeredFileId, String family, ResponseRecord entry) {
    return !jdbc.queryForList(
            "SELECT r.id FROM m_banorte_h2h_response_record r JOIN m_banorte_h2h_file f ON f.id ="
                + " r.file_id WHERE r.answered_file_id = ? AND r.internal_reference = ? AND"
                + " COALESCE(r.result_code, '') = ? AND COALESCE(r.external_reference, '') = ? AND"
                + " f.family = ? AND r.outcome = 'MATCHED' LIMIT 1",
            Long.class,
            answeredFileId,
            entry.internalReference(),
            Objects.requireNonNullElse(entry.resultCode(), ""),
            Objects.requireNonNullElse(entry.externalReference(), ""),
            family)
        .isEmpty();
  }

  List<ResponseRecord> records(long fileId) {
    return jdbc.query(
        "SELECT * FROM m_banorte_h2h_response_record WHERE file_id = ? ORDER BY line_number",
        RECORD,
        fileId);
  }

  private Optional<H2hFile> first(String condition, Object... arguments) {
    return jdbc
        .query("SELECT * FROM m_banorte_h2h_file WHERE " + condition, FILE, arguments)
        .stream()
        .findFirst();
  }

  private void update(H2hFile file, Map<String, Object> changes) {
    var arguments = new ArrayList<>(changes.values());
    arguments.add(utc(now()));
    arguments.add(file.id());
    arguments.add(file.version());
    int updated =
        jdbc.update(
            "UPDATE m_banorte_h2h_file SET "
                + String.join(" = ?, ", changes.keySet())
                + " = ?, updated_at = ?, version = version + 1 WHERE id = ? AND version = ?",
            arguments.toArray());
    if (updated != 1) throw new IllegalStateException("The exchange file changed meanwhile.");
  }

  private void event(
      long fileId,
      Event type,
      H2hFileStatus from,
      H2hFileStatus to,
      H2hError error,
      String correlationId,
      long actor) {
    var row = new LinkedHashMap<String, Object>();
    row.put("file_id", fileId);
    row.put("event_type", type.name());
    row.put("from_status", from == null ? null : from.name());
    row.put("to_status", to.name());
    row.put("error_code", error == null ? null : error.name());
    row.put("correlation_id", correlationId);
    row.put("actor_id", actor);
    row.put("recorded_at", utc(now()));
    insert("m_banorte_h2h_file_event", row);
  }

  private long insert(String table, Map<String, Object> row) {
    var sql =
        "INSERT INTO "
            + table
            + "("
            + String.join(", ", row.keySet())
            + ") VALUES ("
            + String.join(", ", java.util.Collections.nCopies(row.size(), "?"))
            + ")";
    var key = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          var statement = connection.prepareStatement(sql, new String[] {"id"});
          int i = 1;
          for (Object value : row.values()) statement.setObject(i++, value);
          return statement;
        },
        key);
    return Objects.requireNonNull(key.getKey()).longValue();
  }

  /** Null for a record that states nothing about an account. */
  private static StatementEntry entry(ResultSet rs) throws SQLException {
    boolean booked = rs.getBoolean("booked");
    if (rs.wasNull()) return null;
    String direction = rs.getString("direction");
    return new StatementEntry(
        rs.getString("statement_reference"),
        rs.getString("entry_reference"),
        rs.getString("account_reference"),
        direction == null ? null : TreasuryDirection.valueOf(direction),
        rs.getObject("operation_date", LocalDate.class),
        rs.getObject("value_date", LocalDate.class),
        rs.getString("operation_code"),
        booked);
  }

  private static String name(Enum<?> value) {
    return value == null ? null : value.name();
  }

  /** Timestamps are stored as UTC without a zone. */
  private static LocalDateTime utc(Instant instant) {
    return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    var value = rs.getObject(column, LocalDateTime.class);
    return value == null ? null : value.toInstant(ZoneOffset.UTC);
  }
}
