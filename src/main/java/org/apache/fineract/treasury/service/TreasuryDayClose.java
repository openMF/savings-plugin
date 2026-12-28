/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayFigures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;
import org.apache.fineract.treasury.service.TreasuryProcessingData.MovementTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingData.StatementFigures;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * Writes down how a business date stands. It changes nothing: not the business date, not a cash
 * register and not a payment.
 */
@Component
@RequiredArgsConstructor
class TreasuryDayClose {
  static final RowMapper<DaySummary> MAPPER =
      (rs, row) -> {
        var stored = CreditProductJson.JSON.fromJson(rs.getString("summary_json"), Stored.class);
        return new DaySummary(
            rs.getLong("id"),
            rs.getLong("execution_id"),
            TreasuryJdbc.date(rs, "business_date"),
            DayStatus.valueOf(rs.getString("status")),
            stored.conditions(),
            stored.figures(),
            TreasuryJdbc.instant(rs, "created_at"));
      };

  private final TreasurySteps steps;
  private final TreasuryRuns runs;
  private final TreasuryDailyPreparation preparation;
  private final JdbcTemplate jdbc;

  private record Stored(List<DayStatus> conditions, DayFigures figures) {}

  void summarize(TreasuryRun run) {
    var status =
        steps.commit(
            () -> {
              var figures = figures(run.configuration(), run.businessDate);
              var conditions = conditions(figures, run.failure != null);
              jdbc.update(
                  "INSERT INTO m_treasury_day_summary(execution_id, business_date, status,"
                      + " summary_json, created_at) VALUES (?, ?, ?, ?, ?)",
                  run.id,
                  run.businessDate,
                  conditions.getFirst().name(),
                  CreditProductJson.JSON.toJson(new Stored(conditions, figures)),
                  steps.utc());
              return conditions.getFirst();
            });
    runs.report(run, Stage.DAY_SUMMARY, Result.SUCCEEDED, Subject.NONE, 0, status.name());
  }

  /** Everything that applies, most urgent first. A day is completed only when nothing else does. */
  static List<DayStatus> conditions(DayFigures day, boolean failed) {
    List<DayStatus> conditions = new ArrayList<>();
    if (failed || any(day, TreasuryDayClose::isUnsent)) conditions.add(DayStatus.FAILED_PROCESSING);
    if (any(day, TreasuryDayClose::isUnsigned)) conditions.add(DayStatus.PENDING_AUTHORIZATION);
    if (any(day, TreasuryDayClose::isUnanswered)) conditions.add(DayStatus.PENDING_BANK_RESPONSE);
    if (day.rejectedMovements() > 0
        || day.notBatched() > 0
        || day.openIssues() > 0
        || day.earlierBatchesOpen() > 0) conditions.add(DayStatus.COMPLETED_WITH_EXCEPTIONS);
    if (day.toReconcile() > 0
        || (day.statements() != null && day.statements().open() > 0)
        || day.externalMovements().stream()
            .anyMatch(movement -> movement.processingStatus() == TreasuryProcessingStatus.DRAFT))
      conditions.add(DayStatus.RECONCILIATION_REQUIRED);
    return conditions.isEmpty() ? List.of(DayStatus.COMPLETED) : List.copyOf(conditions);
  }

  private static boolean any(DayFigures day, Predicate<BatchTotal> condition) {
    return day.batches().stream().anyMatch(condition);
  }

  private static boolean isUnsigned(BatchTotal batch) {
    return switch (batch.authorizationStatus()) {
      case UNSUBMITTED, PENDING_CHECKER, PENDING_EXCEPTION -> true;
      default -> false;
    };
  }

  /** Signed, but it did not leave on its day, or its file was given up. */
  private static boolean isUnsent(BatchTotal batch) {
    return batch.authorizationStatus() == TreasuryAuthorizationStatus.AUTHORIZED
        && switch (batch.processingStatus()) {
          case DRAFT, READY_FOR_TRANSMISSION, FAILED -> true;
          default -> false;
        };
  }

  private static boolean isUnanswered(BatchTotal batch) {
    return switch (batch.processingStatus()) {
      case TRANSMITTING, TRANSMITTED, ACKNOWLEDGED, UNCERTAIN -> true;
      default -> false;
    };
  }

  /** Counts the business date as it stands at this moment, and writes nothing. */
  DayFigures figures(TreasuryConfiguration configuration, LocalDate day) {
    return new DayFigures(
        jdbc.query(
            "SELECT service_code, classification, channel, currency_code, processing_status,"
                + " authorization_status, COUNT(*) AS batches, SUM(transaction_count) AS"
                + " transactions, SUM(total_amount) AS amount FROM m_treasury_batch WHERE"
                + " business_date = ? GROUP BY service_code, classification, channel,"
                + " currency_code, processing_status, authorization_status ORDER BY service_code,"
                + " currency_code, processing_status, authorization_status",
            (rs, row) ->
                new BatchTotal(
                    rs.getString("service_code"),
                    TreasuryClassification.valueOf(rs.getString("classification")),
                    TreasuryChannel.valueOf(rs.getString("channel")),
                    rs.getString("currency_code"),
                    TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                    TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
                    rs.getInt("batches"),
                    rs.getInt("transactions"),
                    rs.getBigDecimal("amount")),
            day),
        jdbc.query(
            "SELECT channel, classification, transaction_type, currency_code, processing_status,"
                + " COUNT(*) AS transactions, SUM(amount) AS amount FROM m_treasury_transaction"
                + " WHERE business_date = ? AND execution_mode = 'EXTERNAL' GROUP BY channel,"
                + " classification, transaction_type, currency_code, processing_status ORDER BY"
                + " channel, classification, transaction_type, currency_code, processing_status",
            (rs, row) ->
                new MovementTotal(
                    TreasuryChannel.valueOf(rs.getString("channel")),
                    TreasuryClassification.valueOf(rs.getString("classification")),
                    rs.getString("transaction_type"),
                    rs.getString("currency_code"),
                    TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                    rs.getInt("transactions"),
                    rs.getBigDecimal("amount")),
            day),
        preparation.waiting(configuration, day, true),
        preparation.waiting(configuration, day, false),
        count(
            "m_treasury_batch_item i JOIN m_treasury_batch b ON b.id = i.batch_id WHERE"
                + " b.business_date = ? AND"
                + TreasuryProcessingMonitor.REFUSED,
            day),
        count("m_treasury_processing_issue WHERE status <> 'CLOSED'"),
        count(
            "m_treasury_batch b WHERE b.business_date < ? AND (b.processing_status IN ('DRAFT',"
                + " 'READY_FOR_TRANSMISSION') OR"
                + TreasuryProcessingMonitor.PENDING_RESPONSE
                + ")",
            day),
        count(
            "m_treasury_transaction t WHERE"
                + TreasuryProcessingMonitor.TO_RECONCILE
                + " AND ((t.business_date = ? AND (t.execution_mode = 'EXTERNAL' OR"
                + " t.reconciliation_status = 'DISCREPANCY')) OR EXISTS (SELECT 1 FROM"
                + " m_treasury_batch_item i JOIN m_treasury_batch b ON b.id = i.batch_id WHERE"
                + " i.active_transaction_id = t.id AND b.business_date = ?))",
            day,
            day),
        new StatementFigures(
            entries("x.status = 'MATCHED'", day),
            entries("x.status IN ('RECEIVED', 'UNMATCHED', 'SUGGESTED', 'DISCREPANCY')", day),
            entries("x.status = 'DISCREPANCY'", day),
            count(
                "m_treasury_transaction t LEFT JOIN m_treasury_batch_item i ON"
                    + " i.active_transaction_id = t.id LEFT JOIN m_treasury_batch b ON b.id ="
                    + " i.batch_id WHERE t.processing_status <> 'SETTLED' AND"
                    + " COALESCE(b.business_date, t.business_date) = ? AND EXISTS (SELECT 1 FROM"
                    + " m_treasury_statement_record m WHERE m.active_transaction_id = t.id)",
                day)));
  }

  private int entries(String condition, LocalDate day) {
    return count(
        "m_treasury_statement_record x WHERE "
            + condition
            + " AND COALESCE(x.operation_date, x.business_date) = ?",
        day);
  }

  private int count(String from, Object... arguments) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class, arguments);
  }
}
