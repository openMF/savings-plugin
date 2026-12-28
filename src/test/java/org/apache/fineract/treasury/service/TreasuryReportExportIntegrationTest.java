/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryReportData.Worksheet;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/** The spreadsheet as somebody opens it, compared with the database. */
class TreasuryReportExportIntegrationTest extends TreasuryReportSupport {
  private static final int REFERENCE = column("Internal reference"),
      EXTERNAL = column("External reference"),
      TYPE = column("Transaction type"),
      CLASSIFICATION = column("Classification"),
      CURRENCY = column("Currency"),
      AMOUNT = column("Amount"),
      CLIENT = column("Client ID"),
      FOLIO = column("Credit accessory folio");

  @Test
  void theFileHasTheMovementsOfTheReportInTheirSheets() throws Exception {
    var day = businessDay();
    as(analyst);
    var document = exports.export(TODAYS);
    assertEquals("treasury-report-2026-12-23-to-2026-12-23.xlsx", document.fileName());
    assertEquals(15, document.transactions());
    try (var book = open(document.content())) {
      assertEquals(
          List.of(
              "Summary",
              "Withdrawals",
              "Income",
              "Services",
              "Credit Accessories",
              "STP",
              "Other Movements",
              "Discrepancies",
              "Unmatched Bank Records"),
          IntStream.range(0, book.getNumberOfSheets()).mapToObj(book::getSheetName).toList());
      assertEquals(
          List.of("10.00", "20.00", "25.00", "30.00", "33.00", "40.00", "7.25"),
          amounts(book, "Withdrawals"));
      assertEquals(List.of("50.25", "500.12", "75.50"), amounts(book, "Income"));
      assertEquals(List.of("60.00", "70.50", "80.75"), amounts(book, "Services"));
      assertEquals(List.of("90.00"), amounts(book, "Credit Accessories"));
      assertEquals(List.of("25.00", "75.50"), amounts(book, "STP"));
      assertEquals(List.of("5.00"), amounts(book, "Other Movements"));
      assertEquals(List.of("50.25"), amounts(book, "Discrepancies"));

      // One row in full, with every cell of its own kind.
      var row = cells(book, "Credit Accessories").get(1);
      var paid = transactions(day.folio);
      assertEquals(
          List.of(
              paid,
              "",
              "",
              "2026-12-23",
              "CREDIT_ACCESSORY",
              "CREDIT_ACCESSORY",
              "North",
              "BANORTE",
              "OUTGOING",
              "MXN",
              "90.00",
              "UNSUBMITTED",
              "DRAFT",
              "PENDING",
              "",
              "10",
              "100",
              day.folio),
          row);
      var amount = book.getSheet("Credit Accessories").getRow(1).getCell(AMOUNT);
      assertEquals(CellType.NUMERIC, amount.getCellType());

      // What the bank sent cannot run in the spreadsheet of whoever opens it.
      assertEquals("'=BANK+1", cells(book, "Discrepancies").get(1).get(EXTERNAL));
      var record = cells(book, "Unmatched Bank Records").get(1);
      assertEquals("a1.RES", record.get(0));
      assertEquals("'=1+1", record.get(3));
      assertEquals("77.70", record.get(8));
      for (var sheet : book)
        for (var line : sheet)
          for (var cell : line) assertNotEquals(CellType.FORMULA, cell.getCellType());
    }
  }

  /** From the cells of the file on one side, and from the table on the other. */
  @Test
  void theSheetsAddUpToTheTotalsAndTheTotalsToTheDatabase() throws Exception {
    businessDay();
    as(analyst);
    try (var book = open(exports.export(TODAYS).content())) {
      Map<String, BigDecimal> sheets = new TreeMap<>();
      long rows = 0;
      for (var worksheet : Worksheet.values()) {
        if (worksheet.isRepetition()) continue;
        for (var row : cells(book, worksheet.title).stream().skip(1).toList()) {
          assertTrue(worksheet.types.contains(TreasuryTransactionType.valueOf(row.get(TYPE))));
          sheets.merge(
              row.get(CURRENCY) + " " + row.get(CLASSIFICATION),
              new BigDecimal(row.get(AMOUNT)),
              BigDecimal::add);
          rows++;
        }
      }
      Map<String, BigDecimal> database = new TreeMap<>();
      jdbc.query(
          "SELECT currency_code, classification, SUM(amount) AS amount FROM m_treasury_transaction"
              + " WHERE processing_status <> 'CANCELLED' AND classification <> 'ADMINISTRATIVE'"
              + " GROUP BY currency_code, classification",
          rs -> {
            database.put(rs.getString(1) + " " + rs.getString(2), rs.getBigDecimal(3).setScale(2));
          });
      assertEquals(database, sheets);
      assertEquals(15, rows);

      var summary = cells(book, "Summary");
      assertTrue(summary.contains(List.of("Movements", "15")), summary::toString);
      assertTrue(summary.contains(List.of("First business date", "2026-12-23")));
      assertTrue(summary.contains(List.of("Discarded drafts left out", "1")));
      Map<String, BigDecimal> stated = new TreeMap<>();
      int from =
          summary.indexOf(
              List.of("Currency", "Classification", "Direction", "Movements", "Amount"));
      for (var line : summary.subList(from + 1, summary.size())) {
        if (line.size() < 5) break;
        stated.merge(line.get(0) + " " + line.get(1), new BigDecimal(line.get(4)), BigDecimal::add);
      }
      assertEquals(database, stated);
      assertTrue(
          summary.contains(
              List.of("STP", "CUSTOMER", "OUTGOING", "MXN", "1", "25.00", "Repeats other sheets")));
      assertTrue(
          summary.contains(List.of("Services", "ENTITY", "OUTGOING", "MXN", "3", "211.25", "Yes")));
    }
  }

  @Test
  void theFileHasTheRowsOfTheFilterAndOfTheUser() throws Exception {
    var day = businessDay();
    as(analyst);
    var filtered = Question.of(q -> q.channel = TreasuryChannel.STP);
    try (var book = open(exports.export(filtered).content())) {
      assertEquals(List.of("25.00"), amounts(book, "Withdrawals"));
      assertEquals(List.of("75.50"), amounts(book, "Income"));
      assertEquals(List.of(), amounts(book, "Services"));
      assertTrue(cells(book, "Summary").contains(List.of("channel", "STP")));
    }
    as(branch);
    try (var book = open(exports.export(TODAYS).content())) {
      assertNull(book.getSheet("Unmatched Bank Records"));
      assertFalse(amounts(book, "Withdrawals").contains("33.00"));
      assertEquals(List.of(), amounts(book, "Services"), "the head office pays its suppliers");
    }
    as(reader);
    try (var book = open(exports.export(TODAYS).content())) {
      for (var worksheet : Worksheet.values())
        for (var row : cells(book, worksheet.title).stream().skip(1).toList()) {
          assertTrue(row.size() <= CLIENT || row.get(CLIENT).isEmpty(), row::toString);
          assertTrue(row.size() <= FOLIO || row.get(FOLIO).isEmpty(), row::toString);
        }
      assertFalse(text(book).contains(day.folio));
    }
  }

  @Test
  void theFileNamesNoAccountPersonOrPayroll() throws Exception {
    businessDay();
    as(analyst);
    try (var book = open(exports.export(TODAYS).content())) {
      String text = text(book);
      for (String secret :
          new String[] {
            NORTH_CLABE,
            BENEFICIARY,
            "000000020",
            "Synthetic",
            "BENEFICIARY-",
            "BANORTE-CUSTOMERS",
            "PAYROLL",
            "9999",
            "8888",
            STP_PROFILE,
            "banorte-h2h"
          }) assertFalse(text.contains(secret), secret);
      var properties = book.getProperties().getCoreProperties();
      assertNull(properties.getLastModifiedByUser());
    }
  }

  @Test
  void onlyThePermissionLetsAFileOut() {
    businessDay();
    for (var actor :
        List.of(
            user(4, HEAD_OFFICE, ".", TreasuryAccess.READ),
            user(4, HEAD_OFFICE, ".", TreasuryAccess.EXPORT_REPORT),
            user(4, HEAD_OFFICE, "."))) {
      as(actor);
      denied(() -> exports.export(TODAYS));
    }
    as(reader);
    denied(() -> exports.export(Question.of(q -> q.folio = "ACC-1")));
    invalid(
        "classification",
        () ->
            exports.export(
                Question.of(q -> q.classification = TreasuryClassification.ADMINISTRATIVE)));
    assertEquals(0, count("m_treasury_audit_event WHERE event_type = 'REPORT_EXPORTED'"));
  }

  @Test
  void anExportChangesNothingAndLeavesAnEvent() {
    var day = businessDay();
    as(analyst);
    String before = records();
    int events = count("m_treasury_audit_event");
    var document =
        exports.export(
            Question.of(
                q -> {
                  q.classification = TreasuryClassification.CREDIT_ACCESSORY;
                  q.folio = day.folio;
                }));
    assertEquals(before, records());
    assertEquals(events + 1, count("m_treasury_audit_event"));
    var event = audit.history(Resource.REPORT, 0, 0, 10).getFirst();
    assertEquals(Type.REPORT_EXPORTED, event.type());
    assertEquals(4, event.actorId());
    assertEquals(document.fileName(), event.resourceReference());
    assertEquals(SecureFiles.sha256(document.content()), event.contentHash());
    var details = JsonParser.parseString(event.detailsJson()).getAsJsonObject();
    assertEquals(1, details.get("transactions").getAsInt());
    assertEquals(
        "CREDIT_ACCESSORY", details.getAsJsonObject("filters").get("classification").getAsString());
    assertFalse(event.toString().contains(day.folio));
  }

  @Test
  void aReportOverTheLimitIsRefusedAndNeverCutOff() throws Exception {
    as(maker);
    for (int i = 0; i < 4; i++) transactions.record(withdrawal(key(), "5"));
    as(analyst);
    limit(null, 3);
    refused("export.too.large", () -> exports.export(TODAYS));
    limit(null, 4);
    try (var book = open(exports.export(TODAYS).content())) {
      assertEquals(4, amounts(book, "Withdrawals").size());
    }
  }

  /** At the weaker isolation level, each statement would otherwise see what others just wrote. */
  @Test
  void theFileShowsOneMomentWhateverIsRecordedMeanwhile() throws Exception {
    isolation("read committed");
    as(maker);
    transactions.record(withdrawal(key(), "5"));
    as(analyst);
    beforeSheet =
        () -> {
          var other =
              assertDoesNotThrow(
                  () ->
                      together(maker, List.of(() -> transactions.record(withdrawal(key(), "6")))));
          assertInstanceOf(TreasuryTransaction.class, other.getFirst());
        };
    try (var book = open(exports.export(TODAYS).content())) {
      assertEquals(List.of("5.00"), amounts(book, "Withdrawals"));
      assertTrue(cells(book, "Summary").contains(List.of("Movements", "1")));
    }
    assertEquals(1 + Worksheet.values().length, count("m_treasury_transaction"));
  }

  @Test
  void openBankRecordsNeverBlockAFileOfMovements() throws Exception {
    enableStp(Map.of("hostToHost.enabled", true));
    var batch = authorized("10");
    agent();
    answer("a1.RES", fileOf(batch), "OTHER-1|BNK-1|YA|1", "OTHER-2|BNK-2|YA|2");
    agent();
    as(analyst);
    limit(null, 1);
    try (var book = open(exports.export(TODAYS).content())) {
      assertEquals(List.of("10.00"), amounts(book, "Withdrawals"));
      assertNull(book.getSheet("Unmatched Bank Records"));
      assertTrue(
          cells(book, "Summary")
              .contains(
                  List.of("Unmatched Bank Records", "", "", "", "2", "", "Too many to list here")));
    }
  }

  @Test
  void anEmptyReportIsAFileToo() throws Exception {
    as(analyst);
    try (var book = open(exports.export(TODAYS).content())) {
      assertEquals(1, cells(book, "Withdrawals").size(), "only the names of the columns");
      assertTrue(cells(book, "Summary").contains(List.of("Movements", "0")));
    }
  }

  /** Copies of one movement, because recording this many one by one would take minutes. */
  @Test
  void aLargeReportIsCompleteAndExact() throws Exception {
    as(maker);
    var original = transactions.record(withdrawal(key(), "5"));
    jdbc.update(
        "INSERT INTO m_treasury_transaction(internal_reference, source_system, source_category,"
            + " idempotency_key, request_hash, office_id, business_date, transaction_type,"
            + " classification, direction, channel, execution_mode, currency_code, amount,"
            + " client_id, source_account_reference, destination_account_reference,"
            + " processing_status, authorization_status, reconciliation_status, created_by,"
            + " updated_by, created_at, updated_at, version, external_reference) SELECT"
            + " 'BULK-' || LPAD(n::text, 8, '0'), source_system,"
            + " source_category, 'BULK-' || n, request_hash, office_id, business_date,"
            + " transaction_type, classification, direction, channel, execution_mode,"
            + " currency_code, CASE WHEN n = 1 THEN 9999999999999.99 ELSE n / 100.0 END,"
            + " client_id, source_account_reference, destination_account_reference,"
            + " processing_status, authorization_status, reconciliation_status, created_by,"
            + " updated_by, created_at, updated_at, version, '=' || n FROM"
            + " m_treasury_transaction CROSS JOIN generate_series(1, 30000) n WHERE id = ?",
        original.id());
    as(analyst);
    var document = exports.export(TODAYS);
    assertEquals(30_001, document.transactions());
    assertTrue(document.content().length < 5_000_000, () -> "" + document.content().length);
    try (var book = open(document.content())) {
      var rows = cells(book, "Withdrawals").stream().skip(1).toList();
      assertEquals(30_001, rows.size());
      assertEquals(30_001, rows.stream().map(row -> row.get(REFERENCE)).distinct().count());
      var sum =
          rows.stream().map(r -> amount(r.get(AMOUNT))).reduce(BigDecimal.ZERO, BigDecimal::add);
      assertEquals(
          0,
          jdbc.queryForObject("SELECT SUM(amount) FROM m_treasury_transaction", BigDecimal.class)
              .compareTo(sum));
      assertTrue(rows.stream().skip(1).allMatch(row -> row.get(EXTERNAL).startsWith("'=")));
    }
  }

  private String transactions(String folio) {
    return jdbc.queryForObject(
        "SELECT t.internal_reference FROM m_treasury_transaction t JOIN"
            + " m_treasury_credit_accessory c ON c.id = t.accessory_id WHERE c.folio = ?",
        String.class,
        folio);
  }

  private static int column(String name) {
    return TreasuryReportExport.COLUMNS.indexOf(name);
  }

  /** As texts, so that they do not depend on the order of the movements. */
  private static List<String> amounts(XSSFWorkbook book, String sheet) {
    var rows = cells(book, sheet);
    assertEquals(TreasuryReportExport.COLUMNS, rows.getFirst());
    return rows.stream().skip(1).map(row -> row.get(AMOUNT)).sorted().toList();
  }

  private static BigDecimal amount(String shown) {
    return new BigDecimal(shown.replace(",", ""));
  }

  private static String text(XSSFWorkbook book) {
    var all = new StringBuilder();
    IntStream.range(0, book.getNumberOfSheets())
        .forEach(i -> all.append(cells(book, book.getSheetName(i))).append('\n'));
    return all.toString();
  }
}
