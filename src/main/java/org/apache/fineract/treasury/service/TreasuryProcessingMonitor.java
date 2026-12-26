/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BankAnswer;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchDetail;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchProgress;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Figures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Integration;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Issue;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.LineTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Schedule;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingData.StageOutcome;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side of the treasury jobs, for head office users with READ_TREASURY. Everything comes from
 * what the jobs and the exchange recorded; there is no connection to the bank's portal.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TreasuryProcessingMonitor {
  // Conditions on a batch b or a movement t, shared with the jobs so that both count the same.
  static final String PENDING_AUTHORIZATION =
      " b.processing_status = 'DRAFT' AND b.authorization_status IN ('UNSUBMITTED',"
          + " 'PENDING_CHECKER', 'PENDING_EXCEPTION')";
  static final String AWAITING_TRANSMISSION =
      " b.authorization_status = 'AUTHORIZED' AND b.processing_status IN ('DRAFT',"
          + " 'READY_FOR_TRANSMISSION')";
  static final String PENDING_RESPONSE =
      " b.processing_status IN ('TRANSMITTING', 'TRANSMITTED', 'ACKNOWLEDGED', 'UNCERTAIN')";
  static final String TO_RECONCILE =
      " t.processing_status IN ('ACCEPTED', 'SETTLED') AND t.reconciliation_status <>"
          + " 'RECONCILED'";

  private static final String OUTCOMES =
      " FROM m_treasury_job_outcome x LEFT JOIN m_treasury_batch b ON b.id = x.batch_id WHERE";
  private static final String BATCHES =
      " FROM m_treasury_batch b LEFT JOIN m_treasury_daily_batch d ON d.batch_id = b.id LEFT JOIN"
          + " m_banorte_h2h_file f ON f.batch_reference = b.internal_reference LEFT JOIN"
          + " m_treasury_processing_issue i ON i.id = (SELECT MAX(l.id) FROM"
          + " m_treasury_processing_issue l WHERE l.batch_id = b.id AND l.kind <> 'RECORD') WHERE"
          + " 1 = 1";
  private static final String ISSUES =
      " FROM m_treasury_processing_issue x LEFT JOIN m_treasury_batch b ON b.id = x.batch_id LEFT"
          + " JOIN m_banorte_h2h_response_record r ON x.kind = 'RECORD' AND r.id = x.resource_id"
          + " WHERE 1 = 1";

  private static final String SELECT_BATCH =
      "SELECT b.*, d.batch_id AS daily_batch_id, f.id AS file_id, f.file_name, f.status AS"
          + " file_status, f.error_code AS file_error_code, f.attempts AS file_attempts,"
          + " f.next_attempt_at AS file_next_attempt_at, i.id AS issue_id, i.status AS"
          + " issue_status, i.error_code AS issue_error_code";

  private static final String SELECT_ISSUE =
      "SELECT x.*, b.internal_reference AS batch_reference, b.service_code, b.business_date,"
          + " r.line_number, r.internal_reference AS movement_reference, r.external_reference,"
          + " r.result_code, r.meaning, r.outcome, r.amount, r.currency_code";

  private static final Map<String, String> RUN_ORDER =
      Map.of(
          "startedAt", "x.started_at",
          "businessDate", "x.business_date",
          "job", "x.job_type",
          "status", "x.status");
  private static final Map<String, String> BATCH_ORDER =
      Map.of(
          "createdAt", "b.created_at",
          "businessDate", "b.business_date",
          "reference", "b.internal_reference",
          "serviceCode", "b.service_code",
          "currencyCode", "b.currency_code",
          "classification", "b.classification",
          "amount", "b.total_amount",
          "processingStatus", "b.processing_status",
          "authorizationStatus", "b.authorization_status");
  private static final Map<String, String> DAY_ORDER =
      Map.of("businessDate", "x.business_date", "status", "x.status", "createdAt", "x.created_at");
  private static final Map<String, String> ISSUE_ORDER =
      Map.of(
          "updatedAt", "x.updated_at",
          "createdAt", "x.created_at",
          "status", "x.status",
          "errorCode", "x.error_code",
          "nextAttemptAt", "x.next_attempt_at");

  private static final RowMapper<StageOutcome> OUTCOME =
      (rs, row) ->
          new StageOutcome(
              rs.getLong("id"),
              Stage.valueOf(rs.getString("stage")),
              Result.valueOf(rs.getString("result")),
              rs.getString("service_code"),
              TreasuryJdbc.nullableLong(rs, "batch_id"),
              rs.getString("internal_reference"),
              TreasuryJdbc.nullableLong(rs, "file_id"),
              rs.getInt("transactions"),
              rs.getString("error_code"),
              TreasuryJdbc.instant(rs, "recorded_at"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryExchange exchange;
  private final TreasurySteps steps;
  private final JdbcTemplate jdbc;

  /**
   * Null filters match everything. Those about a batch select runs that worked on such a batch, and
   * issues about one.
   *
   * @param orderBy one of the documented fields of each list; the newest first when null
   * @param sortOrder {@code ASC} or {@code DESC}; {@code DESC} when null
   */
  public record Filter(
      LocalDate businessDate,
      String serviceCode,
      TreasuryChannel channel,
      String currencyCode,
      TreasuryClassification classification,
      int offset,
      int limit,
      String orderBy,
      String sortOrder) {}

  public Status status() {
    access.authorizeInstitution(TreasuryAccess.READ);
    var active = configurations.active().map(TreasuryConfigurationVersion::configuration);
    var running =
        jdbc.query(
            "SELECT * FROM m_treasury_job_execution WHERE status = 'RUNNING'", TreasuryRuns.MAPPER);
    return new Status(
        integration(active.orElse(null)),
        List.of(
            schedule(Job.AGENT_CYCLE, TreasuryProcessingJobConfig.AGENT_SHORT_NAME),
            schedule(Job.END_OF_DAY, TreasuryProcessingJobConfig.END_OF_DAY_SHORT_NAME)),
        running.isEmpty() ? null : running.getFirst(),
        active.isEmpty()
            ? new Figures(null, null, null, null, null, null, null, null, null, null, null, null)
            : figures());
  }

  public Page<Run> runs(Filter filter, Job job, RunStatus status) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var where =
        new Conditions(" FROM m_treasury_job_execution x WHERE 1 = 1")
            .and("x.business_date = ?", filter.businessDate())
            .and("x.job_type = ?", TreasuryJdbc.name(job))
            .and("x.status = ?", TreasuryJdbc.name(status));
    var batch = new Conditions("").batch(filter);
    if (!batch.arguments.isEmpty()) {
      where.sql.append(
          " AND EXISTS (SELECT 1 FROM m_treasury_job_outcome o JOIN m_treasury_batch b ON b.id ="
              + " o.batch_id WHERE o.execution_id = x.id"
              + batch.sql
              + ")");
      where.arguments.addAll(batch.arguments);
    }
    return page("SELECT x.*", where, filter, RUN_ORDER, "startedAt", "x.id", TreasuryRuns.MAPPER);
  }

  public Run run(long id) {
    access.authorizeInstitution(TreasuryAccess.READ);
    return jdbc
        .query("SELECT * FROM m_treasury_job_execution WHERE id = ?", TreasuryRuns.MAPPER, id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("processing run", id));
  }

  /** What a run did, in the order in which it happened. */
  public Page<StageOutcome> outcomes(long runId, int offset, int limit) {
    run(runId);
    requirePage(offset, limit);
    int total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_treasury_job_outcome WHERE execution_id = ?",
            Integer.class,
            runId);
    return new Page<>(
        jdbc.query(
            "SELECT x.*, b.internal_reference"
                + OUTCOMES
                + " x.execution_id = ? ORDER BY x.id LIMIT ? OFFSET ?",
            OUTCOME,
            runId,
            limit,
            offset),
        total);
  }

  /**
   * @param daily true for the batches of the daily preparation, false for the others
   */
  public Page<BatchProgress> batches(
      Filter filter,
      TreasuryProcessingStatus processingStatus,
      TreasuryAuthorizationStatus authorizationStatus,
      Boolean daily) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var where =
        new Conditions(BATCHES)
            .and("b.business_date = ?", filter.businessDate())
            .batch(filter)
            .and("b.processing_status = ?", TreasuryJdbc.name(processingStatus))
            .and("b.authorization_status = ?", TreasuryJdbc.name(authorizationStatus));
    if (daily != null)
      where.sql.append(daily ? " AND d.batch_id IS NOT NULL" : " AND d.batch_id IS NULL");
    return page(
        SELECT_BATCH,
        where,
        filter,
        BATCH_ORDER,
        "createdAt",
        "b.id",
        TreasuryProcessingMonitor::batch);
  }

  public BatchDetail batch(long id) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var batch =
        jdbc
            .query(SELECT_BATCH + BATCHES + " AND b.id = ?", TreasuryProcessingMonitor::batch, id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new TreasuryErrors.NotFound("batch", id));
    return new BatchDetail(
        batch,
        jdbc.query(
            "SELECT processing_status, result_code, COUNT(*) AS transactions, SUM(amount) AS amount"
                + " FROM m_treasury_batch_item WHERE batch_id = ? GROUP BY processing_status,"
                + " result_code ORDER BY processing_status, result_code",
            (rs, row) ->
                new LineTotal(
                    TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                    rs.getString("result_code"),
                    rs.getInt("transactions"),
                    rs.getBigDecimal("amount")),
            id),
        jdbc.query(
            "SELECT x.*, b.internal_reference" + OUTCOMES + " x.batch_id = ? ORDER BY x.id LIMIT ?",
            OUTCOME,
            id,
            TreasuryInput.MAXIMUM_PAGE));
  }

  /** The latest summary of each business date. */
  public Page<DaySummary> days(Filter filter, DayStatus status) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var where =
        new Conditions(
                " FROM m_treasury_day_summary x WHERE x.id = (SELECT MAX(l.id) FROM"
                    + " m_treasury_day_summary l WHERE l.business_date = x.business_date)")
            .and("x.business_date = ?", filter.businessDate())
            .and("x.status = ?", TreasuryJdbc.name(status));
    return page(
        "SELECT x.*", where, filter, DAY_ORDER, "businessDate", "x.id", TreasuryDayClose.MAPPER);
  }

  /** Every summary of one business date, the latest first. */
  public List<DaySummary> day(LocalDate businessDate) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var summaries =
        jdbc.query(
            "SELECT * FROM m_treasury_day_summary WHERE business_date = ? ORDER BY id DESC LIMIT ?",
            TreasuryDayClose.MAPPER,
            businessDate,
            TreasuryInput.MAXIMUM_PAGE);
    if (summaries.isEmpty()) throw new TreasuryErrors.NotFound("day summary", businessDate);
    return summaries;
  }

  public Page<Issue> issues(Filter filter, IssueStatus status, IssueKind kind) {
    access.authorizeInstitution(TreasuryAccess.READ);
    var where =
        new Conditions(ISSUES)
            .and("b.business_date = ?", filter.businessDate())
            .batch(filter)
            .and("x.status = ?", TreasuryJdbc.name(status))
            .and("x.kind = ?", TreasuryJdbc.name(kind));
    return page(
        SELECT_ISSUE,
        where,
        filter,
        ISSUE_ORDER,
        "updatedAt",
        "x.id",
        TreasuryProcessingMonitor::issue);
  }

  public Issue issue(long id) {
    access.authorizeInstitution(TreasuryAccess.READ);
    return jdbc
        .query(SELECT_ISSUE + ISSUES + " AND x.id = ?", TreasuryProcessingMonitor::issue, id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("processing issue", id));
  }

  private Integration integration(TreasuryConfiguration configuration) {
    if (configuration == null)
      return new Integration(
          false, false, null, null, null, null, null, null, List.of("NOT_CONFIGURED"));
    String problem = exchange.problem(configuration);
    var daily = configuration.dailyBatch();
    return new Integration(
        configuration.treasuryEnabled(),
        daily.enabled(),
        configuration.hostToHost().environment().name(),
        configuration.hostToHost().agentIntervalMinutes(),
        daily.cutoffTime(),
        daily.authorizationDeadline(),
        daily.transmissionTime(),
        configuration.businessTimezone(),
        problem == null ? List.of() : List.of(problem));
  }

  private Schedule schedule(Job job, String shortName) {
    var planned =
        jdbc.query(
            "SELECT is_active, cron_expression, next_run_time, (SELECT COUNT(*) FROM"
                + " scheduler_detail s WHERE s.is_suspended = true) AS suspended FROM job WHERE"
                + " short_name = ?",
            (rs, row) -> {
              boolean active = rs.getBoolean("is_active") && rs.getInt("suspended") == 0;
              var next = rs.getTimestamp("next_run_time");
              // The native scheduler leaves old values in place while a job does not run.
              boolean known = active && next != null && next.toInstant().isAfter(steps.now());
              return new Schedule(
                  job,
                  active,
                  rs.getString("cron_expression"),
                  known ? next.toInstant() : null,
                  latest(job, ""),
                  latest(job, " AND status IN ('COMPLETED', 'COMPLETED_WITH_EXCEPTIONS')"));
            },
            shortName);
    return planned.isEmpty()
        ? new Schedule(job, false, null, null, latest(job, ""), null)
        : planned.getFirst();
  }

  private Run latest(Job job, String condition) {
    var runs =
        jdbc.query(
            "SELECT * FROM m_treasury_job_execution WHERE job_type = ?"
                + condition
                + " ORDER BY id DESC LIMIT 1",
            TreasuryRuns.MAPPER,
            job.name());
    return runs.isEmpty() ? null : runs.getFirst();
  }

  private Figures figures() {
    var today = TreasuryAccess.today();
    String batches = "m_treasury_batch b WHERE b.business_date = ? AND";
    // Without an exchange, no files is an answer only if there once was one.
    boolean files = exchange.isInstalled() || count("m_banorte_h2h_file") > 0;
    return new Figures(
        count(batches + PENDING_AUTHORIZATION, today),
        count(batches + AWAITING_TRANSMISSION, today),
        count(
            "m_treasury_batch b WHERE b.business_date < ? AND b.processing_status IN ('DRAFT',"
                + " 'READY_FOR_TRANSMISSION')",
            today),
        files
            ? count(
                "m_banorte_h2h_file f WHERE f.direction = 'OUTBOUND' AND f.status = 'PUBLISHED'"
                    + " AND f.business_date = ?",
                today)
            : null,
        files ? count("m_treasury_batch b WHERE" + PENDING_RESPONSE) : null,
        files ? count("m_treasury_batch b WHERE b.processing_status = 'UNCERTAIN'") : null,
        count(batches + " b.processing_status = 'REJECTED'", today),
        count(batches + " b.processing_status = 'FAILED'", today),
        count(
            "m_treasury_batch_item i JOIN m_treasury_batch b ON b.id = i.batch_id WHERE"
                + " b.business_date = ? AND i.processing_status = 'REJECTED'",
            today),
        count("m_treasury_processing_issue WHERE status = 'WAITING'"),
        count("m_treasury_processing_issue WHERE status = 'OPEN'"),
        count("m_treasury_transaction t WHERE" + TO_RECONCILE));
  }

  private int count(String from, Object... arguments) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class, arguments);
  }

  private static BatchProgress batch(ResultSet rs, int row) throws SQLException {
    return new BatchProgress(
        rs.getLong("id"),
        rs.getString("internal_reference"),
        TreasuryJdbc.date(rs, "business_date"),
        rs.getString("service_code"),
        TreasuryClassification.valueOf(rs.getString("classification")),
        TreasuryChannel.valueOf(rs.getString("channel")),
        rs.getString("currency_code"),
        rs.getInt("transaction_count"),
        rs.getBigDecimal("total_amount"),
        rs.getLong("configuration_version"),
        rs.getString("layout_version"),
        TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
        TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
        TreasuryJdbc.nullableLong(rs, "daily_batch_id") != null,
        TreasuryJdbc.nullableLong(rs, "file_id"),
        rs.getString("file_name"),
        rs.getString("file_status"),
        rs.getString("file_error_code"),
        rs.getObject("file_attempts", Integer.class),
        TreasuryJdbc.instant(rs, "file_next_attempt_at"),
        TreasuryJdbc.nullableLong(rs, "issue_id"),
        TreasuryJdbc.nullableEnum(IssueStatus.class, rs.getString("issue_status")),
        rs.getString("issue_error_code"),
        rs.getLong("version"));
  }

  private static Issue issue(ResultSet rs, int row) throws SQLException {
    var kind = IssueKind.valueOf(rs.getString("kind"));
    var status = IssueStatus.valueOf(rs.getString("status"));
    var batchId = TreasuryJdbc.nullableLong(rs, "batch_id");
    String code = rs.getString("error_code");
    return new Issue(
        rs.getLong("id"),
        kind,
        batchId,
        rs.getString("batch_reference"),
        TreasuryJdbc.nullableLong(rs, "file_id"),
        rs.getString("service_code"),
        TreasuryJdbc.date(rs, "business_date"),
        code,
        status,
        rs.getInt("attempts"),
        TreasuryJdbc.instant(rs, "next_attempt_at"),
        status != IssueStatus.CLOSED && TreasuryIssues.isRetryable(kind, batchId, code),
        kind != IssueKind.RECORD
            ? null
            : new BankAnswer(
                rs.getInt("line_number"),
                rs.getString("movement_reference"),
                rs.getString("external_reference"),
                rs.getString("result_code"),
                rs.getString("meaning"),
                rs.getString("outcome"),
                rs.getBigDecimal("amount"),
                rs.getString("currency_code")),
        rs.getLong("execution_id"),
        TreasuryJdbc.instant(rs, "created_at"),
        TreasuryJdbc.instant(rs, "updated_at"),
        TreasuryJdbc.nullableEnum(Resolution.class, rs.getString("resolution")),
        rs.getString("reason"),
        TreasuryJdbc.nullableLong(rs, "closed_by"),
        TreasuryJdbc.instant(rs, "closed_at"),
        rs.getLong("version"));
  }

  private <T> Page<T> page(
      String select,
      Conditions where,
      Filter filter,
      Map<String, String> fields,
      String newest,
      String id,
      RowMapper<T> mapper) {
    requirePage(filter.offset(), filter.limit());
    String column = fields.get(filter.orderBy() == null ? newest : filter.orderBy());
    if (column == null)
      throw invalid("orderBy", "Use one of " + fields.keySet().stream().sorted().toList() + ".");
    String direction =
        filter.sortOrder() == null ? "DESC" : filter.sortOrder().toUpperCase(Locale.ROOT);
    if (!direction.equals("ASC") && !direction.equals("DESC"))
      throw invalid("sortOrder", "Use ASC or DESC.");
    int total =
        jdbc.queryForObject(
            "SELECT COUNT(*)" + where.sql, Integer.class, where.arguments.toArray());
    where.arguments.add(filter.limit());
    where.arguments.add(filter.offset());
    // The id makes the order total, so that nothing is repeated or skipped between pages.
    String order = " ORDER BY " + column + " " + direction + ", " + id + " " + direction;
    return new Page<>(
        jdbc.query(
            select + where.sql + order + " LIMIT ? OFFSET ?", mapper, where.arguments.toArray()),
        total);
  }

  private static void requirePage(int offset, int limit) {
    if (offset < 0 || limit < 1 || limit > TreasuryInput.MAXIMUM_PAGE)
      throw invalid(
          "pagination", "Use offset >= 0 and limit 1-" + TreasuryInput.MAXIMUM_PAGE + ".");
  }

  /** A FROM and WHERE clause that grows with the filters in use. */
  private static final class Conditions {
    private final StringBuilder sql;
    private final List<Object> arguments = new ArrayList<>();

    private Conditions(String from) {
      sql = new StringBuilder(from);
    }

    private Conditions and(String condition, Object value) {
      if (value != null) {
        sql.append(" AND ").append(condition);
        arguments.add(value);
      }
      return this;
    }

    private Conditions batch(Filter filter) {
      return and("b.service_code = ?", filter.serviceCode())
          .and("b.channel = ?", TreasuryJdbc.name(filter.channel()))
          .and("b.currency_code = ?", filter.currencyCode())
          .and("b.classification = ?", TreasuryJdbc.name(filter.classification()));
    }
  }
}
