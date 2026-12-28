/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryReportData.Cell;
import org.apache.fineract.treasury.service.TreasuryReportData.Filter;
import org.apache.fineract.treasury.service.TreasuryReportData.Row;
import org.apache.fineract.treasury.service.TreasuryReportData.Summary;
import org.apache.fineract.treasury.service.TreasuryReportData.Worksheet;
import org.apache.fineract.treasury.service.TreasuryReports.Scope;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A treasury report as a spreadsheet with a sheet per kind of movement, for users with
 * EXPORT_TREASURY_REPORT and READ_TREASURY. The rows are exactly those of the report under the same
 * filters. It changes no record of money; that a file left the system is an audit event.
 */
@Service
public class TreasuryReportExport {
  /** Sheet of what the bank reported and fits no movement. Only the head office gets it. */
  static final String BANK_RECORDS = "Unmatched Bank Records";

  static final String SUMMARY = "Summary";

  static final List<String> COLUMNS =
      List.of(
          "Internal reference",
          "External reference",
          "Tracking reference",
          "Business date",
          "Transaction type",
          "Classification",
          "Branch",
          "Channel",
          "Direction",
          "Currency",
          "Amount",
          "Authorization status",
          "Processing status",
          "Reconciliation status",
          "Batch reference",
          "Client ID",
          "Loan ID",
          "Credit accessory folio");

  private static final Set<String> PERIOD = Set.of("fromDate", "toDate");

  private static final int[] WIDTHS = {
    26, 26, 26, 13, 28, 18, 22, 11, 11, 10, 20, 20, 24, 20, 26, 12, 12, 24
  };

  private final TreasuryAccess access;
  private final TreasuryReports reports;
  private final TreasuryReportProperties settings;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate snapshot;
  private final TransactionTemplate change;

  TreasuryReportExport(
      TreasuryAccess access,
      TreasuryReports reports,
      TreasuryReportProperties settings,
      TreasuryAuditTrail audit,
      JdbcTemplate jdbc,
      PlatformTransactionManager manager,
      @Qualifier("jdbcTransactionManager") PlatformTransactionManager snapshots) {
    this.access = access;
    this.reports = reports;
    this.settings = settings;
    this.audit = audit;
    this.jdbc = jdbc;
    // All sheets and totals must show the same moment, whatever is recorded while they are written.
    // The transaction manager of JPA, which is the default, cannot promise that.
    snapshot = new TransactionTemplate(snapshots);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    change = new TransactionTemplate(manager);
  }

  /**
   * @param transactions movements in the file, each counted once
   */
  public record Document(String fileName, byte[] content, long transactions) {}

  public Document export(Filter filter) {
    access.authorize(TreasuryAccess.EXPORT_REPORT);
    var document = snapshot.execute(status -> write(reports.scope(filter)));
    // Without its audit event the file is not handed over.
    change.executeWithoutResult(status -> audit.record(event(filter, document)));
    return document;
  }

  private Document write(Scope scope) {
    var all = reports.cells(scope);
    var cells = TreasuryReports.reported(scope, all);
    long movements = TreasuryReports.count(cells);
    if (movements > settings.maximumExportedTransactions())
      throw refused(
          "export.too.large",
          "The report has "
              + movements
              + " movements and a file takes at most "
              + settings.maximumExportedTransactions()
              + ". Use a shorter period or more filters.");
    var summary = reports.summary(scope, all);
    // No filter reduces these, so too many of them must not stand in the way of the movements.
    var records = summary.unmatchedBankRecords();
    boolean listed = records != null && records.records() <= settings.maximumExportedTransactions();
    try (var book = new TreasuryWorkbook()) {
      summarize(book, scope, summary, cells, listed);
      for (var sheet : Worksheet.values()) write(book, scope, sheet, cells);
      if (listed) writeBankRecords(book);
      return new Document(
          "treasury-report-"
              + scope.filter().fromDate()
              + "-to-"
              + scope.filter().toDate()
              + ".xlsx",
          book.toBytes(),
          movements);
    }
  }

  private static void summarize(
      TreasuryWorkbook book, Scope scope, Summary summary, List<Cell> cells, boolean listed) {
    var sheet = book.sheet(SUMMARY, 32, 26, 20, 14, 14, 24);
    sheet.heading("Treasury report");
    sheet.row("First business date", summary.fromDate());
    sheet.row("Last business date", summary.toDate());
    sheet.row("Generated at (UTC)", summary.generatedAt());
    sheet.row("Movements", summary.transactions());
    sheet.row("Discarded drafts left out", summary.discardedDrafts());

    sheet.row().heading("Applied filters");
    var filters = filters(scope.filter());
    if (filters.isEmpty()) sheet.row("None");
    filters.forEach(sheet::row);

    sheet.row().heading("Totals: every movement once");
    sheet.heading("Currency", "Classification", "Direction", "Movements", "Amount");
    for (var total : summary.totals())
      sheet.row(
          total.currencyCode(),
          total.classification(),
          total.direction(),
          total.transactions(),
          total.amount());

    sheet.row().heading("Sheets");
    sheet.heading(
        "Sheet", "Classification", "Direction", "Currency", "Movements", "Amount", "In the totals");
    for (var worksheet : Worksheet.values()) {
      var totals = TreasuryReports.totals(content(worksheet, cells));
      String counted = worksheet.isRepetition() ? "Repeats other sheets" : "Yes";
      if (totals.isEmpty()) sheet.row(worksheet.title, null, null, null, 0, null, counted);
      for (var total : totals)
        sheet.row(
            worksheet.title,
            total.classification(),
            total.direction(),
            total.currencyCode(),
            total.transactions(),
            total.amount(),
            counted);
    }
    if (summary.unmatchedBankRecords() != null)
      sheet.row(
          BANK_RECORDS,
          null,
          null,
          null,
          summary.unmatchedBankRecords().records(),
          null,
          listed ? "No: not movements" : "Too many to list here");

    sheet.row().heading("Status figures: they overlap and must not be added up");
    sheet.heading("Figure", "Classification", "Currency", "Movements", "Amount");
    for (var figure : summary.figures()) {
      if (figure.amounts().isEmpty()) sheet.row(figure.metric(), null, null, 0);
      for (var amount : figure.amounts())
        sheet.row(
            figure.metric(),
            amount.classification(),
            amount.currencyCode(),
            amount.transactions(),
            amount.amount());
    }

    sheet.row().heading("Notes");
    sheet.row("Currencies, customer funds and funds of the institution are never added up.");
    sheet.row(
        "An amount with more than 15 significant digits is a text, because a spreadsheet would"
            + " round the number. Its digits are exact.");
    sheet.row("An apostrophe before a text keeps it from being read as a formula.");
    sheet.row("Payroll and other administrative movements are not part of treasury reports.");
    sheet.row("Lines of bank statements that fit no movement are not counted here.");
    if (scope.masked())
      sheet.row("Customers, loans and folios were withheld: the user may not read clients.");
  }

  private void write(TreasuryWorkbook book, Scope scope, Worksheet worksheet, List<Cell> cells) {
    var sheet = book.sheet(worksheet.title, WIDTHS);
    sheet.heading(COLUMNS.toArray());
    long[] rows = {0};
    BigDecimal[] sum = {BigDecimal.ZERO};
    reports.each(
        scope,
        worksheet,
        row -> {
          sheet.row(values(row));
          rows[0]++;
          sum[0] = sum[0].add(row.amount());
        });
    sheet.asTable(COLUMNS.size());
    // The database added up the summary and this code wrote the rows: they must agree. The sum
    // mixes currencies, so it is a checksum and is shown nowhere.
    var expected = content(worksheet, cells);
    if (rows[0] != TreasuryReports.count(expected)
        || sum[0].compareTo(
                expected.stream().map(Cell::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
            != 0)
      throw new IllegalStateException(
          "The sheet " + worksheet.title + " does not agree with the totals of the report.");
  }

  private static Object[] values(Row row) {
    return new Object[] {
      row.reference(),
      row.externalReference(),
      row.trackingReference(),
      row.businessDate(),
      row.transactionType(),
      row.classification(),
      row.officeName(),
      row.channel(),
      row.direction(),
      row.currencyCode(),
      row.amount(),
      row.authorizationStatus(),
      row.processingStatus(),
      row.reconciliationStatus(),
      row.batchReference(),
      row.clientId(),
      row.loanId(),
      row.accessoryFolio()
    };
  }

  private void writeBankRecords(TreasuryWorkbook book) {
    var sheet = book.sheet(BANK_RECORDS, 34, 8, 26, 26, 26, 14, 18, 14, 20, 10);
    sheet.heading(
        "File",
        "Line",
        "Batch reference",
        "Stated reference",
        "External reference",
        "Result code",
        "Meaning",
        "Match",
        "Amount",
        "Currency");
    jdbc.query(
        "SELECT r.*, (SELECT f.file_name FROM m_banorte_h2h_file f WHERE f.id = r.file_id) AS"
            + " file_name"
            + TreasuryReports.UNMATCHED_RECORDS
            + " ORDER BY r.id",
        rs -> {
          sheet.row(
              rs.getString("file_name"),
              rs.getInt("line_number"),
              rs.getString("batch_reference"),
              rs.getString("internal_reference"),
              rs.getString("external_reference"),
              rs.getString("result_code"),
              rs.getString("meaning"),
              rs.getString("outcome"),
              rs.getBigDecimal("amount"),
              rs.getString("currency_code"));
        });
    sheet.asTable(10);
  }

  private static List<Cell> content(Worksheet worksheet, List<Cell> cells) {
    return cells.stream().filter(worksheet.content).toList();
  }

  private Entry event(Filter filter, Document document) {
    var filters = filters(filter);
    // The audit history is also read by users who may not see folios.
    filters.computeIfPresent("folio", (name, folio) -> "withheld");
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("filters", filters);
    details.put("transactions", document.transactions());
    return Entry.builder()
        .type(Type.REPORT_EXPORTED)
        .resource(Resource.REPORT)
        .resourceId(0)
        .reference(document.fileName())
        .officeId(access.officeId())
        .contentHash(SecureFiles.sha256(document.content()))
        .details(details)
        .build();
  }

  /** The filters in use besides the period, which is always stated. */
  private static Map<String, String> filters(Filter filter) {
    Map<String, String> filters = new LinkedHashMap<>();
    CreditProductJson.JSON
        .toJsonTree(filter)
        .getAsJsonObject()
        .asMap()
        .forEach(
            (name, value) -> {
              if (!value.isJsonNull() && !PERIOD.contains(name))
                filters.put(name, value.getAsString());
            });
    return filters;
  }
}
