/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.AccessoryTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Attention;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BankAnswer;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchDetail;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchProgress;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ClosedDay;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ConnectionState;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ConnectionStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Counterpart;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Figures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Integration;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Issue;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.LineTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Operations;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Schedule;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingData.StageOutcome;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Status;
import org.apache.fineract.treasury.service.TreasuryProcessingData.StpStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.StpSubject;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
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
  static final String AWAITING_ANSWER =
      " o.status IN ('SUBMITTED', 'UNKNOWN') AND i.processing_status IN ('TRANSMITTED',"
          + " 'UNCERTAIN', 'ACKNOWLEDGED')";

  /** Movements i of a batch b that were not paid. A file fails as a whole, an order on its own. */
  static final String REFUSED =
      " (i.processing_status = 'REJECTED' OR (b.channel = 'STP' AND i.processing_status ="
          + " 'FAILED'))";

  /** A discrepancy has to be settled whatever became of the movement, even a discarded one. */
  static final String TO_RECONCILE =
      " (t.reconciliation_status = 'DISCREPANCY' OR (t.processing_status IN ('ACCEPTED',"
          + " 'SETTLED') AND t.reconciliation_status <> 'RECONCILED'))";

  private static final String OUTCOMES =
      " FROM m_treasury_job_outcome x LEFT JOIN m_treasury_batch b ON b.id = x.batch_id WHERE";
  private static final String BATCHES =
      " FROM m_treasury_batch b LEFT JOIN m_treasury_daily_batch d ON d.batch_id = b.id LEFT JOIN"
          + " m_banorte_h2h_file f ON f.batch_reference = b.internal_reference LEFT JOIN"
          + " m_treasury_processing_issue i ON i.id = (SELECT MAX(l.id) FROM"
          + " m_treasury_processing_issue l WHERE l.batch_id = b.id AND l.kind NOT IN ('RECORD',"
          + " 'STP_EVENT')) WHERE 1 = 1";
  private static final String ISSUES =
      " FROM m_treasury_processing_issue x LEFT JOIN m_treasury_batch b ON b.id = x.batch_id LEFT"
          + " JOIN m_banorte_h2h_response_record r ON x.kind = 'RECORD' AND r.id = x.resource_id"
          + " LEFT JOIN m_treasury_stp_event e ON x.kind = 'STP_EVENT' AND e.id = x.resource_id"
          + " LEFT JOIN m_treasury_stp_order o ON o.id = CASE WHEN x.kind = 'STP_ORDER' THEN"
          + " x.resource_id ELSE e.order_id END LEFT JOIN m_treasury_transaction m ON m.id ="
          + " COALESCE(e.transaction_id, o.transaction_id) WHERE 1 = 1";

  private static final String SELECT_BATCH =
      "SELECT b.*, d.batch_id AS daily_batch_id, f.id AS file_id, f.file_name, f.status AS"
          + " file_status, f.error_code AS file_error_code, f.attempts AS file_attempts,"
          + " f.next_attempt_at AS file_next_attempt_at, i.id AS issue_id, i.status AS"
          + " issue_status, i.error_code AS issue_error_code";

  private static final String SELECT_ISSUE =
      "SELECT x.*, b.internal_reference AS batch_reference, b.service_code,"
          + " COALESCE(b.business_date, e.business_date) AS business_date, r.line_number,"
          + " r.internal_reference AS movement_reference, r.external_reference, r.result_code,"
          + " r.meaning, r.outcome, r.amount, r.currency_code, m.id AS transaction_id,"
          + " m.internal_reference AS stp_movement, COALESCE(o.tracking_reference,"
          + " e.tracking_reference) AS tracking_reference, COALESCE(e.provider_reference,"
          + " o.provider_reference) AS provider_reference, COALESCE(e.provider_status,"
          + " o.provider_status) AS provider_status, e.kind AS event_kind, e.meaning AS"
          + " event_meaning, COALESCE(e.amount, m.amount) AS stp_amount, COALESCE(e.currency_code,"
          + " m.currency_code) AS stp_currency";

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
  private final StpIntegrationService stp;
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
      String sortOrder) {
    private TreasuryQuery.Window window() {
      return new TreasuryQuery.Window(offset, limit, orderBy, sortOrder);
    }
  }

  public Status status() {
    access.authorizeInstitution(TreasuryAccess.READ);
    var active = configurations.active().map(TreasuryConfigurationVersion::configuration);
    var running =
        jdbc.query(
            "SELECT * FROM m_treasury_job_execution WHERE status = 'RUNNING'", TreasuryRuns.MAPPER);
    var figures =
        active.isEmpty()
            ? new Figures(null, null, null, null, null, null, null, null, null, null, null, null)
            : figures();
    return new Status(
        integration(active.orElse(null)),
        List.of(
            schedule(Job.AGENT_CYCLE, TreasuryProcessingJobConfig.AGENT_SHORT_NAME),
            schedule(Job.END_OF_DAY, TreasuryProcessingJobConfig.END_OF_DAY_SHORT_NAME)),
        running.isEmpty() ? null : running.getFirst(),
        figures,
        active.map(this::stp).orElse(null),
        operations(active.orElse(null), figures));
  }

  public Page<Run> runs(Filter filter, Job job, RunStatus status) {
    access.authorizeInstitution(TreasuryAccess.READ);
    return new TreasuryQuery(" FROM m_treasury_job_execution x WHERE 1 = 1")
        .and("x.business_date = ?", filter.businessDate())
        .and("x.job_type = ?", TreasuryJdbc.name(job))
        .and("x.status = ?", TreasuryJdbc.name(status))
        .andExists(
            " FROM m_treasury_job_outcome o JOIN m_treasury_batch b ON b.id = o.batch_id WHERE"
                + " o.execution_id = x.id",
            ofBatch(new TreasuryQuery(""), filter))
        .page(
            jdbc,
            "SELECT x.*",
            filter.window(),
            RUN_ORDER,
            "startedAt",
            "x.id",
            TreasuryRuns.MAPPER);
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
    TreasuryQuery.requirePage(offset, limit);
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
        ofBatch(new TreasuryQuery(BATCHES), filter)
            .and("b.business_date = ?", filter.businessDate())
            .and("b.processing_status = ?", TreasuryJdbc.name(processingStatus))
            .and("b.authorization_status = ?", TreasuryJdbc.name(authorizationStatus));
    if (daily != null) where.and(daily ? "d.batch_id IS NOT NULL" : "d.batch_id IS NULL");
    return where.page(
        jdbc,
        SELECT_BATCH,
        filter.window(),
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
    return new TreasuryQuery(
            " FROM m_treasury_day_summary x WHERE x.id = (SELECT MAX(l.id) FROM"
                + " m_treasury_day_summary l WHERE l.business_date = x.business_date)")
        .and("x.business_date = ?", filter.businessDate())
        .and("x.status = ?", TreasuryJdbc.name(status))
        .page(
            jdbc,
            "SELECT x.*",
            filter.window(),
            DAY_ORDER,
            "businessDate",
            "x.id",
            TreasuryDayClose.MAPPER);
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
    // A deposit has no batch, so what is known about it comes from its event and its movement.
    return new TreasuryQuery(ISSUES)
        .and("COALESCE(b.business_date, e.business_date) = ?", filter.businessDate())
        .and("b.service_code = ?", filter.serviceCode())
        .and(
            "COALESCE(b.channel, CASE WHEN x.kind = 'STP_EVENT' THEN 'STP' END) = ?",
            TreasuryJdbc.name(filter.channel()))
        .and(
            "COALESCE(b.currency_code, m.currency_code, e.currency_code) = ?",
            filter.currencyCode())
        .and(
            "COALESCE(b.classification, m.classification) = ?",
            TreasuryJdbc.name(filter.classification()))
        .and("x.status = ?", TreasuryJdbc.name(status))
        .and("x.kind = ?", TreasuryJdbc.name(kind))
        .page(
            jdbc,
            SELECT_ISSUE,
            filter.window(),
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

  private StpStatus stp(TreasuryConfiguration configuration) {
    String problem = stp.problem(configuration);
    var settings = configuration.stp();
    String orders =
        "m_treasury_stp_order o JOIN m_treasury_batch_item i ON i.batch_id = o.batch_id AND"
            + " i.transaction_id = o.transaction_id WHERE";
    return new StpStatus(
        configuration.stpEnabled(),
        settings.environment().name(),
        settings.contractVersion(),
        problem == null ? List.of() : List.of(problem),
        count("m_treasury_stp_order WHERE status = 'PENDING'"),
        count(orders + AWAITING_ANSWER),
        count("m_treasury_stp_order WHERE status = 'UNKNOWN'"),
        count("m_treasury_stp_event WHERE status = 'RECEIVED'"),
        count(
            "m_treasury_transaction WHERE channel = 'STP' AND direction = 'INCOMING' AND"
                + " classification = 'UNCLASSIFIED' AND processing_status <> 'CANCELLED'"));
  }

  private Operations operations(TreasuryConfiguration configuration, Figures figures) {
    boolean files = count("m_banorte_h2h_file") > 0;
    int discrepancies = count("m_treasury_transaction WHERE reconciliation_status = 'DISCREPANCY'");
    var failed = latest("status IN ('FAILED', 'INTERRUPTED')");
    var days =
        jdbc.query(
            "SELECT business_date, status, created_at FROM m_treasury_day_summary ORDER BY"
                + " business_date DESC, id DESC LIMIT 1",
            (rs, row) ->
                new ClosedDay(
                    TreasuryJdbc.date(rs, "business_date"),
                    DayStatus.valueOf(rs.getString("status")),
                    TreasuryJdbc.instant(rs, "created_at")));
    return new Operations(
        List.of(bankConnection(configuration), stpConnection(configuration)),
        attention(figures, discrepancies),
        jdbc.query(
            "SELECT job_type, status, COUNT(*) AS runs FROM m_treasury_job_execution WHERE"
                + " business_date = ? GROUP BY job_type, status ORDER BY job_type, status",
            (rs, row) ->
                new RunTotal(
                    Job.valueOf(rs.getString("job_type")),
                    RunStatus.valueOf(rs.getString("status")),
                    rs.getInt("runs")),
            TreasuryAccess.today()),
        failed,
        days.isEmpty() ? null : days.getFirst(),
        discrepancies,
        files
            ? jdbc.queryForObject(
                "SELECT COUNT(*)" + TreasuryReports.UNMATCHED_RECORDS, Integer.class)
            : null,
        null,
        moment("SELECT MAX(last_checked_at) AS moment FROM m_treasury_stp_order"),
        jdbc.query(
            "SELECT c.status, t.processing_status, COUNT(*) AS folios FROM"
                + " m_treasury_credit_accessory c LEFT JOIN m_treasury_transaction t ON"
                + " t.accessory_id = c.id GROUP BY c.status, t.processing_status ORDER BY c.status,"
                + " t.processing_status",
            (rs, row) ->
                new AccessoryTotal(
                    CreditAccessoryReference.Status.valueOf(rs.getString("status")),
                    TreasuryJdbc.nullableEnum(
                        TreasuryProcessingStatus.class, rs.getString("processing_status")),
                    rs.getInt("folios"))));
  }

  private static List<Attention> attention(Figures figures, int discrepancies) {
    Map<Attention, Integer> waiting = new EnumMap<>(Attention.class);
    waiting.put(Attention.PENDING_AUTHORIZATION, figures.pendingAuthorizationBatches());
    waiting.put(Attention.PENDING_RESPONSE, figures.pendingBankResponses());
    waiting.put(Attention.UNCERTAIN_TRANSMISSION, figures.unknownOutcomes());
    waiting.put(Attention.RECOVERY_REQUIRED, figures.requiringReview());
    waiting.put(Attention.PENDING_RECONCILIATION, figures.readyForReconciliation());
    waiting.put(Attention.DISCREPANCY, discrepancies);
    return waiting.entrySet().stream()
        .filter(entry -> entry.getValue() != null && entry.getValue() > 0)
        .map(Map.Entry::getKey)
        .toList();
  }

  private ConnectionStatus bankConnection(TreasuryConfiguration configuration) {
    String problem = configuration == null ? null : exchange.problem(configuration);
    if (configuration == null || problem != null)
      return connection(
          Counterpart.BANORTE, configuration, problem, TreasuryExchange.DISABLED, null, null);
    // What another profile did, such as the one for tests, says nothing about this one.
    String profile = exchange.connect(configuration).profile();
    String steps =
        " AS moment FROM m_banorte_h2h_file_event e JOIN m_banorte_h2h_file f ON f.id = e.file_id"
            + " WHERE f.profile_reference = ? AND ";
    return connection(
        Counterpart.BANORTE,
        configuration,
        null,
        TreasuryExchange.DISABLED,
        moment(
            "SELECT MAX(e.recorded_at)"
                + steps
                + "f.direction = 'INBOUND' AND e.to_status ="
                + " 'PARSED'",
            profile),
        moment(
            "SELECT MAX(e.recorded_at)"
                + steps
                + "(e.error_code IS NOT NULL OR e.to_status IN"
                + " ('OUTCOME_UNKNOWN', 'FAILED', 'QUARANTINED'))",
            profile));
  }

  private ConnectionStatus stpConnection(TreasuryConfiguration configuration) {
    String problem = configuration == null ? null : stp.problem(configuration);
    if (configuration == null || problem != null)
      return connection(
          Counterpart.STP, configuration, problem, StpIntegrationService.DISABLED, null, null);
    return connection(
        Counterpart.STP,
        configuration,
        null,
        StpIntegrationService.DISABLED,
        moment(
            "SELECT MAX(received_at) AS moment FROM m_treasury_stp_event WHERE contract_version ="
                + " ?",
            configuration.stp().contractVersion()),
        moment(
            "SELECT MAX(happened_at) AS moment FROM (SELECT recorded_at AS happened_at FROM"
                + " m_treasury_job_outcome WHERE error_code = ? UNION ALL SELECT claimed_at FROM"
                + " m_treasury_stp_order WHERE status = 'UNKNOWN') f",
            StpDispatch.NO_ANSWER));
  }

  private static ConnectionStatus connection(
      Counterpart counterpart,
      TreasuryConfiguration configuration,
      String problem,
      String disabled,
      Instant answered,
      Instant failed) {
    var state =
        configuration == null
            ? ConnectionState.NOT_CONFIGURED
            : problem != null
                ? problem.equals(disabled) ? ConnectionState.DISABLED : ConnectionState.UNAVAILABLE
                : state(
                    answered,
                    failed,
                    TreasuryRun.at(configuration, TreasuryAccess.today(), "00:00"));
    return new ConnectionStatus(counterpart, state, problem, answered, failed);
  }

  /** What a usable connection proved since a moment. */
  static ConnectionState state(Instant answered, Instant failed, Instant since) {
    if (failed != null && (answered == null || failed.isAfter(answered)))
      return ConnectionState.FAILED;
    return answered == null || answered.isBefore(since)
        ? ConnectionState.CONFIGURED
        : ConnectionState.OPERATIONAL;
  }

  private Instant moment(String sql, Object... arguments) {
    return jdbc.query(sql, rs -> rs.next() ? TreasuryJdbc.instant(rs, "moment") : null, arguments);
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
    return latest("job_type = ?" + condition, job.name());
  }

  private Run latest(String condition, Object... arguments) {
    var runs =
        jdbc.query(
            "SELECT * FROM m_treasury_job_execution WHERE "
                + condition
                + " ORDER BY id DESC LIMIT 1",
            TreasuryRuns.MAPPER,
            arguments);
    return runs.isEmpty() ? null : runs.getFirst();
  }

  private Figures figures() {
    var today = TreasuryAccess.today();
    String batches = "m_treasury_batch b WHERE b.business_date = ? AND";
    // Without an exchange, no files is an answer only if there once was one.
    boolean files = exchange.isInstalled() || count("m_banorte_h2h_file") > 0;
    boolean sent = files || count("m_treasury_stp_order") > 0;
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
        sent ? count("m_treasury_batch b WHERE" + PENDING_RESPONSE) : null,
        sent ? count("m_treasury_batch b WHERE b.processing_status = 'UNCERTAIN'") : null,
        count(batches + " b.processing_status = 'REJECTED'", today),
        count(batches + " b.processing_status = 'FAILED'", today),
        count(
            "m_treasury_batch_item i JOIN m_treasury_batch b ON b.id = i.batch_id WHERE"
                + " b.business_date = ? AND"
                + REFUSED,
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
        kind != IssueKind.STP_ORDER && kind != IssueKind.STP_EVENT
            ? null
            : new StpSubject(
                TreasuryJdbc.nullableLong(rs, "transaction_id"),
                rs.getString("stp_movement"),
                rs.getString("tracking_reference"),
                rs.getString("provider_reference"),
                rs.getString("provider_status"),
                TreasuryJdbc.nullableEnum(Kind.class, rs.getString("event_kind")),
                TreasuryJdbc.nullableEnum(Meaning.class, rs.getString("event_meaning")),
                rs.getBigDecimal("stp_amount"),
                rs.getString("stp_currency")),
        rs.getLong("execution_id"),
        TreasuryJdbc.instant(rs, "created_at"),
        TreasuryJdbc.instant(rs, "updated_at"),
        TreasuryJdbc.nullableEnum(Resolution.class, rs.getString("resolution")),
        rs.getString("reason"),
        TreasuryJdbc.nullableLong(rs, "closed_by"),
        TreasuryJdbc.instant(rs, "closed_at"),
        rs.getLong("version"));
  }

  private static TreasuryQuery ofBatch(TreasuryQuery query, Filter filter) {
    return query
        .and("b.service_code = ?", filter.serviceCode())
        .and("b.channel = ?", TreasuryJdbc.name(filter.channel()))
        .and("b.currency_code = ?", filter.currencyCode())
        .and("b.classification = ?", TreasuryJdbc.name(filter.classification()));
  }
}
