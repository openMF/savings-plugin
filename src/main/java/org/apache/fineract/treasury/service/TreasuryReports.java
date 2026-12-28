/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryReportData.Amount;
import org.apache.fineract.treasury.service.TreasuryReportData.BankAmount;
import org.apache.fineract.treasury.service.TreasuryReportData.BankRecords;
import org.apache.fineract.treasury.service.TreasuryReportData.Cell;
import org.apache.fineract.treasury.service.TreasuryReportData.DayReport;
import org.apache.fineract.treasury.service.TreasuryReportData.Figure;
import org.apache.fineract.treasury.service.TreasuryReportData.Filter;
import org.apache.fineract.treasury.service.TreasuryReportData.Metric;
import org.apache.fineract.treasury.service.TreasuryReportData.Office;
import org.apache.fineract.treasury.service.TreasuryReportData.Options;
import org.apache.fineract.treasury.service.TreasuryReportData.Outstanding;
import org.apache.fineract.treasury.service.TreasuryReportData.Report;
import org.apache.fineract.treasury.service.TreasuryReportData.Row;
import org.apache.fineract.treasury.service.TreasuryReportData.Summary;
import org.apache.fineract.treasury.service.TreasuryReportData.Total;
import org.apache.fineract.treasury.service.TreasuryReportData.Unavailable;
import org.apache.fineract.treasury.service.TreasuryReportData.Worksheet;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Treasury reports for users with READ_TREASURY, within their offices. They read the recorded
 * classifications and statuses, decide nothing and change nothing. Payroll and other administrative
 * movements are not part of any of them.
 *
 * <p>Only the public methods open a transaction. The others are parts of a spreadsheet, whose
 * snapshot belongs to another transaction manager.
 */
@Service
@RequiredArgsConstructor
@EnableConfigurationProperties(TreasuryReportProperties.class)
public class TreasuryReports {
  private static final String MOVEMENTS =
      " FROM m_treasury_transaction x WHERE x.classification <> 'ADMINISTRATIVE' AND"
          + TreasuryAccess.VISIBLE;

  // Read per row of a page, so that counting and adding up need no join.
  static final String SELECT_ROW =
      "SELECT x.*, (SELECT f.name FROM m_office f WHERE f.id = x.office_id) AS office_name, (SELECT"
          + " c.folio FROM m_treasury_credit_accessory c WHERE c.id = x.accessory_id) AS folio,"
          + " (SELECT b.internal_reference FROM m_treasury_batch b WHERE b.id = (SELECT"
          + " MAX(i.batch_id) FROM m_treasury_batch_item i WHERE i.transaction_id = x.id)) AS"
          + " batch_reference, COALESCE((SELECT o.tracking_reference FROM m_treasury_stp_order o"
          + " WHERE o.id = (SELECT MAX(l.id) FROM m_treasury_stp_order l WHERE l.transaction_id ="
          + " x.id)), (SELECT e.tracking_reference FROM m_treasury_stp_event e WHERE e.id = (SELECT"
          + " MAX(l.id) FROM m_treasury_stp_event l WHERE l.transaction_id = x.id AND l.kind ="
          + " 'DEPOSIT'))) AS tracking_reference";

  private static final String GROUPS =
      "x.currency_code, x.classification, x.direction, x.transaction_type, x.channel,"
          + " x.execution_mode, x.authorization_status, x.processing_status,"
          + " x.reconciliation_status";

  /** What the bank said that fits no movement, and that nobody has closed yet. */
  static final String UNMATCHED_RECORDS =
      " FROM m_banorte_h2h_response_record r WHERE r.outcome IN ('UNMATCHED', 'MISMATCHED') AND NOT"
          + " EXISTS (SELECT 1 FROM m_treasury_processing_issue p WHERE p.kind = 'RECORD' AND"
          + " p.resource_id = r.id AND p.status = 'CLOSED')";

  private static final Map<String, String> ORDER =
      Map.ofEntries(
          Map.entry("businessDate", "x.business_date"),
          Map.entry("recordedAt", "x.created_at"),
          Map.entry("reference", "x.internal_reference"),
          Map.entry("transactionType", "x.transaction_type"),
          Map.entry("classification", "x.classification"),
          Map.entry("channel", "x.channel"),
          Map.entry("direction", "x.direction"),
          Map.entry("currencyCode", "x.currency_code"),
          Map.entry("amount", "x.amount"),
          Map.entry("authorizationStatus", "x.authorization_status"),
          Map.entry("processingStatus", "x.processing_status"),
          Map.entry("reconciliationStatus", "x.reconciliation_status"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryDayClose dayClose;
  private final TreasuryReportProperties settings;
  private final JdbcTemplate jdbc;

  /**
   * A checked question of the current user.
   *
   * @param filter with both dates stated
   * @param masked whether customers, loans and folios are withheld
   */
  record Scope(Filter filter, boolean masked) {}

  @Transactional(readOnly = true)
  public Summary summary(Filter filter) {
    return summary(scope(filter));
  }

  /** Movements of a report. The newest first unless the window says otherwise. */
  @Transactional(readOnly = true)
  public Page<Row> transactions(Filter filter, Window window) {
    var scope = scope(filter);
    return movements(scope)
        .page(
            jdbc,
            SELECT_ROW,
            window,
            ORDER,
            "recordedAt",
            "x.id",
            (rs, row) -> row(rs, scope.masked()));
  }

  /** How one business date stands at this moment, for users of the head office. */
  @Transactional(readOnly = true)
  public DayReport day(LocalDate businessDate) {
    access.authorizeInstitution(TreasuryAccess.READ);
    TreasuryInput.required("businessDate", businessDate);
    if (businessDate.isAfter(TreasuryAccess.today()))
      throw invalid("businessDate", "It cannot be after the current business date.");
    var figures =
        configurations
            .active()
            .map(TreasuryConfigurationVersion::configuration)
            .map(configuration -> dayClose.figures(configuration, businessDate))
            .orElse(null);
    List<DayStatus> conditions =
        figures == null
            ? List.of()
            : TreasuryDayClose.conditions(figures, lastRunFailed(businessDate));
    return new DayReport(
        businessDate,
        conditions.isEmpty() ? null : conditions.getFirst(),
        conditions,
        figures,
        recorded(businessDate),
        summary(scope(only(businessDate))),
        outstanding(businessDate));
  }

  @Transactional(readOnly = true)
  public Options options() {
    access.authorize(TreasuryAccess.READ);
    return new Options(
        TreasuryAccess.today(),
        List.of(Report.values()),
        Arrays.stream(TreasuryClassification.values()).filter(TreasuryReports::isReported).toList(),
        Arrays.stream(TreasuryTransactionType.values())
            .filter(type -> isReported(type.classification()))
            .toList(),
        List.of(TreasuryChannel.values()),
        List.of(TreasuryDirection.values()),
        List.of(TreasuryAuthorizationStatus.values()),
        List.of(TreasuryProcessingStatus.values()),
        List.of(TreasuryReconciliationStatus.values()),
        jdbc.queryForList("SELECT code FROM m_organisation_currency ORDER BY code", String.class),
        jdbc.query(
            "SELECT id, name FROM m_office WHERE hierarchy LIKE ? ORDER BY name, id",
            (rs, row) -> new Office(rs.getLong("id"), rs.getString("name")),
            access.hierarchy()),
        Arrays.stream(Worksheet.values()).map(sheet -> sheet.title).toList(),
        ORDER.keySet().stream().sorted().toList(),
        settings.maximumDays(),
        TreasuryInput.MAXIMUM_PAGE,
        settings.maximumExportedTransactions(),
        access.can(TreasuryAccess.EXPORT_REPORT),
        access.can(TreasuryAuthorizationInbox.READ_CLIENT),
        access.isInstitution());
  }

  /** Checks what the user may ask, and states the dates that were left open. */
  Scope scope(Filter filter) {
    access.authorize(TreasuryAccess.READ);
    boolean masked = !access.can(TreasuryAuthorizationInbox.READ_CLIENT);
    // Otherwise a filter would tell what the answer withholds.
    if (filter.folio() != null) access.authorize(TreasuryAuthorizationInbox.READ_CLIENT);
    if (filter.officeId() != null) access.requireOffice(filter.officeId());
    if ((filter.classification() != null && !isReported(filter.classification()))
        || (filter.transactionType() != null
            && !isReported(filter.transactionType().classification())))
      throw invalid(
          filter.classification() == null || isReported(filter.classification())
              ? "transactionType"
              : "classification",
          "Payroll and other administrative movements are not part of treasury reports.");
    var today = TreasuryAccess.today();
    var to = filter.toDate() == null ? today : filter.toDate();
    var from = filter.fromDate() != null ? filter.fromDate() : filter.toDate() == null ? today : to;
    if (from.isAfter(to)) throw invalid("fromDate", "It cannot be after toDate.");
    if (ChronoUnit.DAYS.between(from, to) >= settings.maximumDays())
      throw invalid(
          "toDate", "A report covers at most " + settings.maximumDays() + " business dates.");
    return new Scope(
        new Filter(
            from,
            to,
            filter.report(),
            filter.classification(),
            filter.transactionType(),
            filter.channel(),
            filter.direction(),
            filter.currencyCode(),
            filter.officeId(),
            filter.authorizationStatus(),
            filter.processingStatus(),
            filter.reconciliationStatus(),
            filter.reference(),
            filter.externalReference(),
            filter.folio()),
        masked);
  }

  /** Movements of a report by everything they can be grouped by, and discarded drafts as well. */
  List<Cell> cells(Scope scope) {
    return cells(clause(scope));
  }

  Summary summary(Scope scope) {
    return summary(scope, cells(scope));
  }

  Summary summary(Scope scope, List<Cell> all) {
    var cells = reported(scope, all);
    List<Unavailable> unavailable = new ArrayList<>();
    unavailable.add(Unavailable.STATEMENT_LINES_NOT_COUNTED);
    BankRecords records = null;
    if (!access.isInstitution()) unavailable.add(Unavailable.HEAD_OFFICE_ONLY);
    else if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_banorte_h2h_file WHERE direction = 'INBOUND'", Integer.class)
        == 0) unavailable.add(Unavailable.NO_BANK_FILES);
    else records = unmatchedRecords();
    return new Summary(
        scope.filter().fromDate(),
        scope.filter().toDate(),
        generatedAt(),
        count(cells),
        totals(cells),
        figures(cells, Metric.values()),
        count(all) - count(cells),
        records,
        null,
        unavailable);
  }

  /** Drops discarded drafts, unless they are what was asked for. */
  static List<Cell> reported(Scope scope, List<Cell> all) {
    return scope.filter().processingStatus() == TreasuryProcessingStatus.CANCELLED
        ? all
        : all.stream()
            .filter(cell -> cell.processingStatus() != TreasuryProcessingStatus.CANCELLED)
            .toList();
  }

  /**
   * Hands over the movements of one sheet, by business date. It needs a transaction, and nothing
   * else may use its connection meanwhile.
   */
  void each(Scope scope, Worksheet sheet, Consumer<Row> consumer) {
    movements(scope)
        .and(sheet.condition)
        .each(
            jdbc,
            SELECT_ROW,
            " ORDER BY x.business_date, x.id",
            rs -> consumer.accept(row(rs, scope.masked())));
  }

  /** Each line once: the numbers of different currencies or owners are never added up. */
  static List<Total> totals(Collection<Cell> cells) {
    record Key(String currency, TreasuryClassification owner, TreasuryDirection direction) {}
    return sums(
            cells, cell -> new Key(cell.currencyCode(), cell.classification(), cell.direction()))
        .entrySet()
        .stream()
        .map(
            sum ->
                new Total(
                    sum.getKey().currency(),
                    sum.getKey().owner(),
                    sum.getKey().direction(),
                    sum.getValue().transactions,
                    sum.getValue().amount))
        .toList();
  }

  static long count(Collection<Cell> cells) {
    return cells.stream().mapToLong(Cell::transactions).sum();
  }

  private static List<Figure> figures(Collection<Cell> cells, Metric... metrics) {
    return Arrays.stream(metrics)
        .map(
            metric -> {
              var selected = cells.stream().filter(metric.content).toList();
              return new Figure(metric, count(selected), amounts(selected));
            })
        .toList();
  }

  private static List<Amount> amounts(Collection<Cell> cells) {
    record Key(String currency, TreasuryClassification owner) {}
    return sums(cells, cell -> new Key(cell.currencyCode(), cell.classification()))
        .entrySet()
        .stream()
        .map(
            sum ->
                new Amount(
                    sum.getKey().currency(),
                    sum.getKey().owner(),
                    sum.getValue().transactions,
                    sum.getValue().amount))
        .toList();
  }

  private static final class Sum {
    private long transactions;
    private BigDecimal amount = BigDecimal.ZERO;
  }

  /** In the order of the cells, which is that of the query. */
  private static <K> Map<K, Sum> sums(Collection<Cell> cells, Function<Cell, K> key) {
    Map<K, Sum> sums = new LinkedHashMap<>();
    for (var cell : cells) {
      var sum = sums.computeIfAbsent(key.apply(cell), ignored -> new Sum());
      sum.transactions += cell.transactions();
      sum.amount = sum.amount.add(cell.amount());
    }
    return sums;
  }

  private TreasuryQuery movements(Scope scope) {
    var clause = clause(scope);
    return scope.filter().processingStatus() == null
        ? clause.and("x.processing_status <> 'CANCELLED'")
        : clause;
  }

  private TreasuryQuery clause(Scope scope) {
    var filter = scope.filter();
    var clause =
        new TreasuryQuery(MOVEMENTS, access.hierarchy())
            .and("x.business_date >= ?", filter.fromDate())
            .and("x.business_date <= ?", filter.toDate())
            .and("x.classification = ?", TreasuryJdbc.name(filter.classification()))
            .and("x.transaction_type = ?", TreasuryJdbc.name(filter.transactionType()))
            .and("x.channel = ?", TreasuryJdbc.name(filter.channel()))
            .and("x.direction = ?", TreasuryJdbc.name(filter.direction()))
            .and("x.currency_code = ?", filter.currencyCode())
            .and("x.office_id = ?", filter.officeId())
            .and("x.authorization_status = ?", TreasuryJdbc.name(filter.authorizationStatus()))
            .and("x.processing_status = ?", TreasuryJdbc.name(filter.processingStatus()))
            .and("x.reconciliation_status = ?", TreasuryJdbc.name(filter.reconciliationStatus()))
            .and(
                "EXISTS (SELECT 1 FROM m_treasury_credit_accessory c WHERE c.id = x.accessory_id"
                    + " AND c.folio = ?)",
                filter.folio())
            .containing("reference", filter.reference(), "x.internal_reference");
    if (filter.report() != null) clause.and(filter.report().condition);
    String external = filter.externalReference();
    return external == null
        ? clause
        : clause.with(
            "(x.external_reference = ? OR EXISTS (SELECT 1 FROM m_treasury_stp_order o WHERE"
                + " o.transaction_id = x.id AND ? IN (o.tracking_reference, o.provider_reference))"
                + " OR EXISTS (SELECT 1 FROM m_treasury_stp_event e WHERE e.transaction_id = x.id"
                + " AND ? IN (e.tracking_reference, e.provider_reference)))",
            external,
            external,
            external);
  }

  private List<Cell> cells(TreasuryQuery clause) {
    return clause.list(
        jdbc,
        "SELECT " + GROUPS + ", COUNT(*) AS transactions, SUM(x.amount) AS amount",
        " GROUP BY " + GROUPS + " ORDER BY " + GROUPS,
        (rs, row) ->
            new Cell(
                TreasuryTransactionType.valueOf(rs.getString("transaction_type")),
                TreasuryClassification.valueOf(rs.getString("classification")),
                TreasuryDirection.valueOf(rs.getString("direction")),
                TreasuryChannel.valueOf(rs.getString("channel")),
                TreasuryExecutionMode.valueOf(rs.getString("execution_mode")),
                rs.getString("currency_code"),
                TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
                TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                TreasuryReconciliationStatus.valueOf(rs.getString("reconciliation_status")),
                rs.getLong("transactions"),
                rs.getBigDecimal("amount")));
  }

  private BankRecords unmatchedRecords() {
    var amounts =
        jdbc.query(
            "SELECT r.currency_code, COUNT(*) AS records, SUM(r.amount) AS amount"
                + UNMATCHED_RECORDS
                + " GROUP BY r.currency_code ORDER BY r.currency_code",
            (rs, row) ->
                new BankAmount(
                    rs.getString("currency_code"),
                    rs.getLong("records"),
                    rs.getBigDecimal("amount")));
    return new BankRecords(
        amounts.stream().mapToLong(BankAmount::records).sum(),
        amounts.stream()
            .filter(amount -> amount.currencyCode() != null && amount.amount() != null)
            .toList());
  }

  private Outstanding outstanding(LocalDate businessDate) {
    String open =
        "x.reconciliation_status IN ('PENDING', 'SUGGESTED', 'DISCREPANCY') AND"
            + " (x.reconciliation_status = 'DISCREPANCY' OR x.processing_status NOT IN"
            + " ('CANCELLED', 'REJECTED', 'FAILED'))";
    var cells = cells(earlier(businessDate).and(open));
    return new Outstanding(
        cells.isEmpty()
            ? null
            : earlier(businessDate)
                .and(open)
                .list(
                    jdbc,
                    "SELECT MIN(x.business_date) AS oldest",
                    "",
                    (rs, row) -> TreasuryJdbc.date(rs, "oldest"))
                .getFirst(),
        count(cells),
        totals(cells),
        figures(
            cells,
            Metric.PENDING_AUTHORIZATION,
            Metric.PENDING_RESPONSE,
            Metric.PENDING_RECONCILIATION,
            Metric.DISCREPANCY));
  }

  private TreasuryQuery earlier(LocalDate businessDate) {
    return new TreasuryQuery(MOVEMENTS, access.hierarchy())
        .and("x.business_date < ?", businessDate);
  }

  /** A run that broke off leaves the date in doubt until another one ends. */
  private boolean lastRunFailed(LocalDate businessDate) {
    var last =
        jdbc.queryForList(
            "SELECT status FROM m_treasury_job_execution WHERE business_date = ? AND status <>"
                + " 'RUNNING' ORDER BY id DESC LIMIT 1",
            String.class,
            businessDate);
    return !last.isEmpty() && List.of("FAILED", "INTERRUPTED").contains(last.getFirst());
  }

  private DaySummary recorded(LocalDate businessDate) {
    var latest =
        jdbc.query(
            "SELECT * FROM m_treasury_day_summary WHERE business_date = ? ORDER BY id DESC LIMIT 1",
            TreasuryDayClose.MAPPER,
            businessDate);
    return latest.isEmpty() ? null : latest.getFirst();
  }

  static Instant generatedAt() {
    return TreasuryAccess.now().toInstant(ZoneOffset.UTC);
  }

  private static boolean isReported(TreasuryClassification classification) {
    return classification != TreasuryClassification.ADMINISTRATIVE;
  }

  private static Filter only(LocalDate businessDate) {
    return new Filter(
        businessDate,
        businessDate,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static Row row(ResultSet rs, boolean masked) throws SQLException {
    var movement = JdbcTreasuryTransactionStore.MAPPER.mapRow(rs, 0);
    return new Row(
        movement.id(),
        movement.internalReference(),
        movement.externalReference(),
        rs.getString("tracking_reference"),
        movement.businessDate(),
        movement.type(),
        movement.classification(),
        movement.officeId(),
        rs.getString("office_name"),
        movement.channel(),
        movement.direction(),
        movement.executionMode(),
        movement.currencyCode(),
        movement.amount(),
        movement.authorizationStatus(),
        movement.processingStatus(),
        movement.reconciliationStatus(),
        rs.getString("batch_reference"),
        masked ? null : movement.clientId(),
        masked ? null : movement.loanId(),
        masked ? null : rs.getString("folio"),
        movement.createdAt(),
        masked);
  }
}
