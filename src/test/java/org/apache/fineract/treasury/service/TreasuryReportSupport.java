/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import liquibase.Contexts;
import liquibase.LabelExpression;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryReportData.Amount;
import org.apache.fineract.treasury.service.TreasuryReportData.Filter;
import org.apache.fineract.treasury.service.TreasuryReportData.Metric;
import org.apache.fineract.treasury.service.TreasuryReportData.Report;
import org.apache.fineract.treasury.service.TreasuryReportData.Row;
import org.apache.fineract.treasury.service.TreasuryReportData.Summary;
import org.apache.fineract.treasury.service.TreasuryReportData.Total;
import org.apache.fineract.treasury.service.TreasuryReportData.Worksheet;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * Reports over a business date with every kind of movement. All of them came about through the
 * services that record movements, never by writing into the tables.
 */
abstract class TreasuryReportSupport extends StpSupport {
  static final String REPORTING =
      "db/changelog/tenant/module/savings/parts/134-treasury-reporting.xml";
  static final Window PAGE = new Window(0, 200, "reference", "ASC");

  /** The head office with everything a report can show, and the same without customers. */
  AppUser analyst, reader;

  /** The branch in the north with every right that concerns reports. */
  AppUser branch;

  /** What happens while a file is written, between its summary and each of its sheets. */
  Runnable beforeSheet = () -> {};

  TreasuryReports reports;
  TreasuryReportExport exports;
  TreasuryAuditLog log;

  @BeforeEach
  void reporting() throws Exception {
    for (var source : sources.values())
      withLiquibase(
          source, REPORTING, liquibase -> liquibase.update(new Contexts(), new LabelExpression()));
    analyst =
        user(
            4,
            HEAD_OFFICE,
            ".",
            TreasuryAccess.READ,
            TreasuryAccess.EXPORT_REPORT,
            TreasuryAuthorizationInbox.READ_CLIENT);
    reader = user(4, HEAD_OFFICE, ".", TreasuryAccess.READ, TreasuryAccess.EXPORT_REPORT);
    branch =
        user(
            5,
            NORTH,
            ".2.",
            TreasuryAccess.READ,
            TreasuryAccess.EXPORT_REPORT,
            TreasuryAuthorizationInbox.READ_CLIENT);
    limit(null, null);
  }

  /** The report services of a server with these limits. */
  void limit(Integer days, Integer transactionsPerFile) {
    var settings = new TreasuryReportProperties(days, transactionsPerFile);
    var dayClose =
        new TreasuryDayClose(
            steps, runs, new TreasuryDailyPreparation(steps, runs, batches, jdbc), jdbc);
    reports =
        transactional(
            new TreasuryReports(access, configurations, dayClose, settings, jdbc) {
              @Override
              void each(Scope scope, Worksheet sheet, Consumer<Row> consumer) {
                beforeSheet.run();
                super.each(scope, sheet, consumer);
              }
            });
    exports =
        new TreasuryReportExport(
            access,
            reports,
            settings,
            audit,
            jdbc,
            transaction.getTransactionManager(),
            new DataSourceTransactionManager(jdbc.getDataSource()));
    log = transactional(new TreasuryAuditLog(access, settings, jdbc));
  }

  /** What {@link #businessDay} recorded. */
  static final class BusinessDay {
    TreasuryBatch sent;
    TreasuryBatch transfer;
    TreasuryTransaction reconciled, rejected, unanswered, discrepancy, dollars, pending;
    String folio;
  }

  /**
   * Movements of 23 December 2026, by owner:
   *
   * <ul>
   *   <li>customers in the north: withdrawals of 10 (reconciled), 20 (rejected), 30 (no answer), 40
   *       (in a batch without signatures) and USD 7.25, a deposit of 50.25, STP in of 75.50 and STP
   *       out of 25;
   *   <li>customers in the south: a withdrawal of 33;
   *   <li>the institution: income of 500.12, a supplier of 60, a service of 70.50 and an expense of
   *       80.75, all in the head office;
   *   <li>expenses of credits: 90 for a folio;
   *   <li>nobody yet: 5 that no rule covers. The deposit differs from what the bank reported.
   * </ul>
   *
   * A payroll of 9999 and a discarded withdrawal of 8888 must not appear.
   */
  BusinessDay businessDay() {
    enableStp(Map.of("hostToHost.enabled", true));
    var day = new BusinessDay();
    as(maker);
    day.sent = batchOf("CUSTOMER_PAYMENTS", record("10", "20", "30"));
    sign(day.sent);
    agent();
    answer(
        "a1.RES",
        fileOf(day.sent),
        reference(day.sent, 0) + "|BNK-1|YA|10",
        reference(day.sent, 1) + "|BNK-2|NO|20",
        "=1+1|BNK-9|YA|77.70");
    agent();
    as(operator);
    batches.recordItemResult(
        day.sent.id(),
        batches.items(day.sent.id()).get(0).transactionId(),
        new ItemResult(TreasuryProcessingStatus.SETTLED, "BNK-1", "YA", null));
    var paid = transactionOf(day.sent, 0);
    day.reconciled =
        transactions.reconcile(
            paid.id(), paid.version(), TreasuryReconciliationStatus.RECONCILED, null);
    day.rejected = transactionOf(day.sent, 1);
    day.unanswered = transactionOf(day.sent, 2);

    as(maker);
    day.pending = transactions.record(withdrawal(key(), "40"));
    batchOf("CUSTOMER_PAYMENTS", List.of(day.pending));
    day.dollars = transactions.record(customer(key(), "7.25", "USD", "BANORTE-CUSTOMERS-USD"));
    var discarded = transactions.record(withdrawal(key(), "8888"));
    transactions.advance(
        discarded.id(),
        discarded.version(),
        TreasuryProcessingStatus.CANCELLED,
        null,
        "Recorded twice");
    transactions.record(entity("ERP", "SUPPLIER", "60"));
    transactions.record(entity("ERP", "SERVICE", "70.50"));
    transactions.record(entity("ERP", "EXPENSE", "80.75"));
    transactions.record(
        external("ERP", "INCOME", HEAD_OFFICE, TreasuryDirection.INCOMING, "500.12"));
    transactions.record(external("HR", "PAYROLL", HEAD_OFFICE, TreasuryDirection.OUTGOING, "9999"));
    transactions.record(external("CORE", "MYSTERY", NORTH, TreasuryDirection.OUTGOING, "5"));
    var deposit =
        transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "=BANK+1"));
    day.folio = accessories.generate(accessory(key(), "90")).folio();
    transactions.record(accessoryPayment(day.folio, "90"));
    as(south);
    transactions.record(southern("33"));
    as(operator);
    day.discrepancy =
        transactions.reconcile(
            deposit.id(),
            deposit.version(),
            TreasuryReconciliationStatus.DISCREPANCY,
            "The statement says 50.52");

    notice(deposit("D-1", "T-1", "75.50", NORTH_CLABE));
    as(maker);
    day.transfer = signed("25");
    agent();
    return day;
  }

  private List<TreasuryTransaction> record(String... amounts) {
    List<TreasuryTransaction> all = new ArrayList<>();
    for (String amount : amounts) {
      var movement = transactions.record(withdrawal(key(), amount));
      ready(movement.id(), TODAY, "08:00");
      all.add(movement);
    }
    return all;
  }

  NewTransaction external(
      String system, String category, long office, TreasuryDirection direction, String amount) {
    return new NewTransaction(
        system,
        category,
        key(),
        office,
        TreasuryAccess.today(),
        direction,
        TreasuryChannel.INTERNAL,
        TreasuryExecutionMode.EXTERNAL,
        "MXN",
        money(amount),
        null,
        null,
        null,
        "BANORTE-OPERATING",
        "SUPPLIER-1",
        null);
  }

  NewTransaction southern(String amount) {
    return new NewTransaction(
        "CORE",
        "WITHDRAWAL",
        key(),
        SOUTH,
        TreasuryAccess.today(),
        TreasuryDirection.OUTGOING,
        TreasuryChannel.BANORTE,
        TreasuryExecutionMode.HOST_TO_HOST,
        "MXN",
        money(amount),
        SOUTH_CLIENT,
        null,
        null,
        "BANORTE-CUSTOMERS",
        "BENEFICIARY-SOUTH-1",
        null);
  }

  /** Every filter open, and the current business date. */
  static final Filter TODAYS = Question.of(question -> {});

  /** A filter with a few of its fields set. */
  static final class Question {
    LocalDate from, to;
    Report report;
    TreasuryClassification classification;
    TreasuryTransactionType type;
    TreasuryChannel channel;
    TreasuryDirection direction;
    String currency, reference, externalReference, folio;
    Long office;
    TreasuryAuthorizationStatus authorization;
    TreasuryProcessingStatus processing;
    TreasuryReconciliationStatus reconciliation;

    static Filter of(Consumer<Question> change) {
      var question = new Question();
      change.accept(question);
      return new Filter(
          question.from,
          question.to,
          question.report,
          question.classification,
          question.type,
          question.channel,
          question.direction,
          question.currency,
          question.office,
          question.authorization,
          question.processing,
          question.reconciliation,
          question.reference,
          question.externalReference,
          question.folio);
    }
  }

  List<Row> rows(Consumer<Question> change) {
    return reports.transactions(Question.of(change), PAGE).getPageItems();
  }

  /** Amounts of the movements that a filter leaves, in the order of their references. */
  List<String> amounts(Consumer<Question> change) {
    return rows(change).stream().map(row -> plain(row.amount())).toList();
  }

  static String plain(BigDecimal amount) {
    return amount.stripTrailingZeros().toPlainString();
  }

  static List<String> totals(List<Total> totals) {
    return totals.stream()
        .map(
            total ->
                total.currencyCode()
                    + " "
                    + total.classification()
                    + " "
                    + total.direction()
                    + " "
                    + total.transactions()
                    + " "
                    + plain(total.amount()))
        .toList();
  }

  static List<String> figure(Summary summary, Metric metric) {
    var figure =
        summary.figures().stream().filter(f -> f.metric() == metric).findFirst().orElseThrow();
    assertEquals(
        figure.transactions(), figure.amounts().stream().mapToLong(Amount::transactions).sum());
    return figure.amounts().stream()
        .map(
            amount ->
                amount.currencyCode()
                    + " "
                    + amount.classification()
                    + " "
                    + amount.transactions()
                    + " "
                    + plain(amount.amount()))
        .toList();
  }

  /** The texts that a spreadsheet program shows, by row. */
  static List<List<String>> cells(XSSFWorkbook book, String sheet) {
    var format = new DataFormatter(Locale.ROOT);
    List<List<String>> rows = new ArrayList<>();
    for (var row : book.getSheet(sheet)) {
      List<String> texts = new ArrayList<>();
      for (int i = 0; i < row.getLastCellNum(); i++)
        texts.add(format.formatCellValue(row.getCell(i)));
      rows.add(texts);
    }
    return rows;
  }

  static XSSFWorkbook open(byte[] file) {
    try {
      return new XSSFWorkbook(new ByteArrayInputStream(file));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /** Everything but the audit history, to show that a report changes none of it. */
  String records() {
    var all = new StringBuilder();
    jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND"
                + " table_type = 'BASE TABLE' AND table_name <> 'm_treasury_audit_event' ORDER BY"
                + " table_name",
            String.class)
        .forEach(
            table ->
                all.append(table)
                    .append(jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1")));
    return all.toString();
  }
}
