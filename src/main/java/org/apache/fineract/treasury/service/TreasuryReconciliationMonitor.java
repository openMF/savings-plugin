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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Event;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Candidate;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Movement;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.MovementDetail;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.MovementFigure;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordDetail;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordFigure;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementSource;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Summary;
import org.apache.fineract.treasury.service.TreasurySettlement.Evidence;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side of the reconciliation, for users with READ_TREASURY. Movements follow the user's
 * offices. An entry belongs to an account of the institution, so a branch sees only those that
 * concern its own movements; the rest is for the head office.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TreasuryReconciliationMonitor {
  /** A movement and, while it is being paid, its batch, whose day is the one the bank books. */
  private static final String MOVEMENTS =
      " FROM m_treasury_transaction x LEFT JOIN m_treasury_batch_item i ON i.active_transaction_id ="
          + " x.id LEFT JOIN m_treasury_batch b ON b.id = i.batch_id WHERE"
          + TreasuryAccess.VISIBLE;

  /** Movements that did not take place are nobody's to reconcile. */
  private static final String ALIVE =
      "x.processing_status NOT IN ('REJECTED', 'FAILED', 'CANCELLED')";

  private static final String DUE = "COALESCE(b.business_date, x.business_date)";
  private static final String BOOKED_ON = "COALESCE(x.operation_date, x.business_date)";

  private static final String ENTRIES =
      TreasuryStatements.FROM
          + "(1 = ? OR EXISTS (SELECT 1 FROM m_office o WHERE o.id = t.office_id AND o.hierarchy"
          + " LIKE ?))";

  private static final Map<String, String> RECORD_ORDER =
      Map.of(
          "receivedAt", "x.received_at",
          "operationDate", "x.operation_date",
          "amount", "x.amount",
          "status", "x.status",
          "source", "x.source",
          "accountReference", "x.account_reference");

  private static final Map<String, String> MOVEMENT_ORDER =
      Map.of(
          "createdAt", "x.created_at",
          "businessDate", DUE,
          "reference", "x.internal_reference",
          "amount", "x.amount",
          "currencyCode", "x.currency_code",
          "classification", "x.classification",
          "processingStatus", "x.processing_status",
          "reconciliationStatus", "x.reconciliation_status");

  private static final TreasuryConfiguration NOTHING_APPROVED =
      new TreasuryConfiguration(
          null, null, null, null, null, null, null, null, null, null, null, null, null);

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryStatements statements;
  private final TreasurySettlement settlements;
  private final TreasuryAuthorizationInbox inbox;
  private final JdbcTemplate jdbc;

  /**
   * Filters of entries and of movements. Null filters match everything, and a list ignores those
   * that do not apply to it.
   *
   * @param businessDate day of the operation on the statement, or day on which a movement was due
   * @param accountReference configured name of the institution's account
   * @param officeId office of the movement
   * @param reference reference of the institution
   * @param externalReference reference of the bank, or tracking reference
   */
  public record Filter(
      LocalDate businessDate,
      TreasuryChannel channel,
      String accountReference,
      Long officeId,
      TreasuryTransactionType transactionType,
      TreasuryClassification classification,
      TreasuryDirection direction,
      String currencyCode,
      String reference,
      String externalReference) {}

  /**
   * @param businessDate today when null
   */
  public Summary summary(LocalDate businessDate) {
    access.authorize(TreasuryAccess.READ);
    var day = businessDate == null ? TreasuryAccess.today() : businessDate;
    var movements =
        jdbc.query(
            "SELECT x.classification, x.channel, x.direction, x.currency_code,"
                + " x.reconciliation_status, COUNT(*) AS transactions, SUM(x.amount) AS amount"
                + MOVEMENTS
                + " AND "
                + ALIVE
                + " AND "
                + DUE
                + " = ? GROUP BY x.classification, x.channel, x.direction, x.currency_code,"
                + " x.reconciliation_status ORDER BY x.classification, x.channel, x.direction,"
                + " x.currency_code, x.reconciliation_status",
            (rs, row) ->
                new MovementFigure(
                    TreasuryClassification.valueOf(rs.getString("classification")),
                    TreasuryChannel.valueOf(rs.getString("channel")),
                    TreasuryDirection.valueOf(rs.getString("direction")),
                    rs.getString("currency_code"),
                    TreasuryReconciliationStatus.valueOf(rs.getString("reconciliation_status")),
                    rs.getInt("transactions"),
                    rs.getBigDecimal("amount")),
            access.hierarchy(),
            day);
    var records =
        jdbc.query(
            "SELECT x.channel, x.account_reference, x.direction, x.currency_code, x.status,"
                + " COUNT(*) AS records, SUM(x.amount) AS amount"
                + ENTRIES
                + " AND "
                + BOOKED_ON
                + " = ? GROUP BY x.channel, x.account_reference, x.direction, x.currency_code,"
                + " x.status ORDER BY x.channel, x.account_reference, x.direction,"
                + " x.currency_code, x.status",
            (rs, row) ->
                new RecordFigure(
                    TreasuryChannel.valueOf(rs.getString("channel")),
                    rs.getString("account_reference"),
                    TreasuryJdbc.nullableEnum(TreasuryDirection.class, rs.getString("direction")),
                    rs.getString("currency_code"),
                    RecordStatus.valueOf(rs.getString("status")),
                    rs.getInt("records"),
                    rs.getBigDecimal("amount")),
            institution(),
            access.hierarchy(),
            day);
    Integer waiting =
        jdbc.queryForObject(
            "SELECT COUNT(*)"
                + MOVEMENTS
                + " AND x.processing_status <> 'SETTLED' AND "
                + DUE
                + " = ? AND EXISTS (SELECT 1 FROM m_treasury_statement_record m WHERE"
                + " m.active_transaction_id = x.id)",
            Integer.class,
            access.hierarchy(),
            day);
    var configuration = configuration();
    return new Summary(
        day,
        movements,
        records,
        waiting,
        configuration.reconciliation().settlementRule(),
        settlements.problem(configuration, null));
  }

  /**
   * @param reason why an entry has its status, or null
   */
  public Page<StatementRecord> records(
      Filter filter, StatementSource source, RecordStatus status, Finding reason, Window window) {
    access.authorize(TreasuryAccess.READ);
    return new TreasuryQuery(ENTRIES, institution(), access.hierarchy())
        .and(BOOKED_ON + " = ?", filter.businessDate())
        .and("x.channel = ?", TreasuryJdbc.name(filter.channel()))
        .and("x.account_reference = ?", filter.accountReference())
        .and("t.office_id = ?", filter.officeId())
        .and("t.transaction_type = ?", TreasuryJdbc.name(filter.transactionType()))
        .and("t.classification = ?", TreasuryJdbc.name(filter.classification()))
        .and("x.direction = ?", TreasuryJdbc.name(filter.direction()))
        .and("x.currency_code = ?", filter.currencyCode())
        .and("? IN (x.internal_reference, t.internal_reference)", filter.reference())
        .and("x.external_reference = ?", filter.externalReference())
        .and("x.source = ?", TreasuryJdbc.name(source))
        .and("x.status = ?", TreasuryJdbc.name(status))
        .and("x.reason_code = ?", TreasuryJdbc.name(reason))
        .page(
            jdbc,
            TreasuryStatements.SELECT,
            window,
            RECORD_ORDER,
            "receivedAt",
            "x.id",
            TreasuryStatements.MAPPER);
  }

  /** An entry with its movement and, while it is open, the movements it could belong to. */
  public RecordDetail record(long id) {
    access.authorize(TreasuryAccess.READ);
    var entry = entry(id);
    return new RecordDetail(
        entry,
        entry.transactionId() == null
            ? null
            : movements(" AND x.id = ?", entry.transactionId()).stream().findFirst().orElse(null),
        candidates(entry));
  }

  /** Every decision about an entry, oldest first. */
  public List<Event> history(long id, long afterId, int limit) {
    access.authorize(TreasuryAccess.READ);
    entry(id);
    return inbox.statementHistory(id, afterId, limit);
  }

  /** Movements that took place, or still can, with what keeps each from being settled. */
  public Page<Movement> transactions(
      Filter filter,
      TreasuryProcessingStatus processing,
      TreasuryReconciliationStatus reconciliation,
      Window window) {
    access.authorize(TreasuryAccess.READ);
    var configuration = configuration();
    return new TreasuryQuery(MOVEMENTS + " AND " + ALIVE, access.hierarchy())
        .and(DUE + " = ?", filter.businessDate())
        .and("x.channel = ?", TreasuryJdbc.name(filter.channel()))
        .and(
            "? IN (b.account_reference, x.source_account_reference,"
                + " x.destination_account_reference)",
            filter.accountReference())
        .and("x.office_id = ?", filter.officeId())
        .and("x.transaction_type = ?", TreasuryJdbc.name(filter.transactionType()))
        .and("x.classification = ?", TreasuryJdbc.name(filter.classification()))
        .and("x.direction = ?", TreasuryJdbc.name(filter.direction()))
        .and("x.currency_code = ?", filter.currencyCode())
        .and("x.internal_reference = ?", filter.reference())
        .and("x.external_reference = ?", filter.externalReference())
        .and("x.processing_status = ?", TreasuryJdbc.name(processing))
        .and("x.reconciliation_status = ?", TreasuryJdbc.name(reconciliation))
        .page(
            jdbc,
            "SELECT x.*" + TreasurySettlement.EVIDENCE,
            window,
            MOVEMENT_ORDER,
            "createdAt",
            "x.id",
            (rs, row) -> movement(rs, row, configuration));
  }

  public MovementDetail transaction(long id) {
    access.authorize(TreasuryAccess.READ);
    var movement =
        movements(" AND x.id = ?", id).stream()
            .findFirst()
            .orElseThrow(() -> new TreasuryErrors.NotFound("transaction", id));
    return new MovementDetail(
        movement,
        jdbc.query(
            TreasuryStatements.SELECT
                + TreasuryStatements.FROM
                + "x.transaction_id = ? ORDER BY x.id",
            TreasuryStatements.MAPPER,
            id),
        settlements.find(id));
  }

  private StatementRecord entry(long id) {
    return jdbc
        .query(
            TreasuryStatements.SELECT + ENTRIES + " AND x.id = ?",
            TreasuryStatements.MAPPER,
            institution(),
            access.hierarchy(),
            id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("statement record", id));
  }

  /** Those with a common reference first, then those that merely look alike. */
  private List<Candidate> candidates(StatementRecord entry) {
    boolean open =
        switch (entry.status()) {
          case UNMATCHED, SUGGESTED, DISCREPANCY -> true;
          case RECEIVED, MATCHED, DUPLICATE, EXPLAINED -> false;
        };
    if (!open || institution() == 0) return List.of();
    var configuration = configuration();
    Map<Long, TreasuryMatching.Candidate> found = new LinkedHashMap<>();
    for (var candidate : statements.referenced(entry))
      found.put(candidate.movement().id(), candidate);
    for (var candidate : statements.similar(entry))
      found.putIfAbsent(candidate.movement().id(), candidate);
    return found.values().stream()
        .map(
            candidate -> {
              var findings = TreasuryMatching.compare(entry, candidate, configuration);
              return new Candidate(
                  inbox.masked(candidate.movement()),
                  candidate.isReferenced(),
                  candidate.rejected(),
                  findings,
                  TreasuryMatching.isConfirmable(findings));
            })
        .toList();
  }

  private List<Movement> movements(String condition, Object argument) {
    var configuration = configuration();
    return jdbc.query(
        "SELECT x.*" + TreasurySettlement.EVIDENCE + MOVEMENTS + condition,
        (rs, row) -> movement(rs, row, configuration),
        access.hierarchy(),
        argument);
  }

  private Movement movement(ResultSet rs, int row, TreasuryConfiguration configuration)
      throws SQLException {
    var movement = JdbcTreasuryTransactionStore.MAPPER.mapRow(rs, row);
    var evidence = Evidence.of(rs);
    return new Movement(
        inbox.masked(movement),
        evidence.matches(),
        settlements.blockers(movement, evidence, configuration));
  }

  private TreasuryConfiguration configuration() {
    return configurations
        .active()
        .map(TreasuryConfigurationVersion::configuration)
        .orElse(NOTHING_APPROVED);
  }

  /** 1 for users who see the accounts of the institution, and 0 for those of a branch. */
  private int institution() {
    return ".%".equals(access.hierarchy()) ? 1 : 0;
  }
}
