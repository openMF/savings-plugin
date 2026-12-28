/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Reports, their spreadsheet and the audit history over HTTP on a real Fineract, whose own
 * libraries write the file. No bank and no STP is installed for this tenant.
 */
class TreasuryReportsHttpIntegrationTest extends TreasuryHttpSupport {
  static final String REPORTS = "/v2/treasury/reports";
  static final String AUDIT = "/v2/treasury/audit";
  static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

  TreasuryReportsHttpIntegrationTest() {
    super("web1704reports");
  }

  @BeforeAll
  void readers() {
    user("analyst", 1, "EXPORT_TREASURY_REPORT", "READ_CLIENT");
    user("reader", 1);
    user("branch", north, "EXPORT_TREASURY_REPORT", "READ_CLIENT");
    role("exporter", 1, List.of("EXPORT_TREASURY_REPORT"));
  }

  @AfterEach
  void noMoneyMoved() {
    assertEquals(accounting, accounting());
  }

  @Test
  void theReportsAndTheFileAgreeWithTheDatabase() throws Exception {
    businessDay();
    String before = records();
    var summary = call("analyst", "GET", REPORTS + "/summary", null, 200);
    assertEquals(8, summary.getInt("transactions"));
    assertEquals(database(), totals(summary.getList("totals")));
    assertEquals(
        Map.of(
            "MXN CUSTOMER INCOMING", new BigDecimal("125.75"),
            "MXN CUSTOMER OUTGOING", new BigDecimal("140.10"),
            "MXN ENTITY INCOMING", new BigDecimal("500.12"),
            "MXN ENTITY OUTGOING", new BigDecimal("140.75"),
            "USD CUSTOMER OUTGOING", new BigDecimal("7.25")),
        totals(summary.getList("totals")));
    assertEquals(1, summary.getInt("figures.find { it.metric == 'AUTHORIZED' }.transactions"));
    assertEquals(
        4, summary.getInt("figures.find { it.metric == 'PENDING_AUTHORIZATION' }.transactions"));
    assertNull(summary.get("unmatchedBankRecords"));
    assertNull(summary.get("unmatchedStatements"));
    assertEquals(
        List.of("STATEMENT_LINES_NOT_COUNTED", "NO_BANK_FILES"), summary.getList("unavailable"));

    var page =
        call(
            "analyst",
            "GET",
            REPORTS + "/transactions?orderBy=amount&sortOrder=DESC&offset=1&limit=2",
            null,
            200);
    assertEquals(8, page.getInt("totalFilteredRecords"));
    assertEquals(List.of(100.1f, 80.75f), page.getList("pageItems.amount"));
    assertEquals(client, page.getLong("pageItems[0].clientId"));
    var filtered =
        call(
            "analyst",
            "GET",
            REPORTS
                + "/transactions?report=SUPPLIER_AND_SERVICE_PAYMENTS&classification=ENTITY"
                + "&channel=BANORTE&direction=OUTGOING&currencyCode=MXN&officeId=1&fromDate="
                + today
                + "&toDate="
                + today
                + "&processingStatus=DRAFT&reconciliationStatus=PENDING",
            null,
            200);
    assertEquals(List.of(60f), filtered.getList("pageItems.amount"));

    var file = raw("analyst", "GET", REPORTS + "/export", null);
    assertEquals(200, file.statusCode(), file::asString);
    assertEquals(XLSX, file.contentType());
    assertEquals(
        "attachment; filename=\"treasury-report-" + today + "-to-" + today + ".xlsx\"",
        file.header("Content-Disposition"));
    assertTrue(file.header("Cache-Control").contains("no-store"));
    assertEquals("nosniff", file.header("X-Content-Type-Options"));
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(file.asByteArray()))) {
      assertEquals(List.of("100.10", "40.00", "7.25"), column(book, "Withdrawals", 10));
      assertEquals(List.of("50.25", "500.12", "75.50"), column(book, "Income", 10));
      assertEquals(List.of("60.00", "80.75"), column(book, "Services", 10));
      assertEquals(List.of("75.50"), column(book, "STP", 10));
      assertEquals(List.of(), column(book, "Discrepancies", 10));
      assertTrue(column(book, "Income", 1).contains("'=BANK+1"), "a text and not a formula");
    }
    assertEquals(before, records(), "reading and exporting change nothing");

    var exported = call("reader", "GET", AUDIT + "?eventType=REPORT_EXPORTED&limit=1", null, 200);
    assertEquals("analyst", exported.getString("pageItems[0].actor.username"));
    assertEquals(8, exported.getInt("pageItems[0].details.transactions"));
    assertEquals(64, exported.getString("pageItems[0].contentHash").length());
  }

  @Test
  void theHistoryAndTheDayTellWhatHappened() {
    long batch = businessDay();
    String reference = value("SELECT internal_reference FROM m_treasury_batch WHERE id = " + batch);
    var history =
        call("reader", "GET", AUDIT + "?resource=BATCH&reference=" + reference, null, 200);
    assertEquals(
        List.of("checker", "maker", "maker"),
        history.getList("pageItems.actor.username"),
        history::prettify);
    assertEquals("AUTHORIZED", history.getString("pageItems[0].newStatus"));
    assertEquals("PENDING_CHECKER", history.getString("pageItems[0].previousStatus"));
    assertEquals("AUTHORIZATION", history.getString("pageItems[0].dimension"));
    assertTrue(
        call("reader", "GET", AUDIT + "/filters", null, 200)
            .getList("actors.username")
            .containsAll(List.of("maker", "checker")));

    var day = call("reader", "GET", REPORTS + "/days/" + today, null, 200);
    assertNotEquals("COMPLETED", day.getString("status"), "the signed batch did not leave");
    assertEquals(8, day.getInt("movements.transactions"));
    assertNull(day.get("recorded"));

    var status = call("supervisor", "GET", PROCESSING + "/status", null, 200);
    String connection = "operations.connections.find { it.counterpart == '%s' }.state";
    assertEquals("UNAVAILABLE", status.getString(connection.formatted("BANORTE")));
    assertEquals("DISABLED", status.getString(connection.formatted("STP")));
    assertEquals(0, status.getInt("operations.openDiscrepancies"));
    assertNull(status.get("operations.unmatchedStatements"));
  }

  @Test
  void eachDoorNeedsItsOwnPermission() {
    businessDay();
    var reads =
        List.of(
            REPORTS + "/summary",
            REPORTS + "/transactions",
            REPORTS + "/filters",
            REPORTS + "/days/" + today,
            REPORTS + "/export",
            AUDIT,
            AUDIT + "/filters");
    for (String path : reads) {
      assertEquals(401, raw(null, "GET", path, null).statusCode(), path);
      call("unauthorized", "GET", path, null, 403);
      call("exporter", "GET", path, null, 403);
      for (String method : List.of("POST", "PUT", "DELETE"))
        assertTrue(
            List.of(404, 405).contains(raw("mifos", method, path, Map.of()).statusCode()),
            method + path);
    }
    call("reader", "GET", REPORTS + "/export", null, 403);
    call("reader", "GET", REPORTS + "/transactions?folio=ACC-1", null, 403);
    assertNull(
        call("reader", "GET", REPORTS + "/transactions?classification=CUSTOMER", null, 200)
            .get("pageItems[0].clientId"));
    assertEquals(false, call("reader", "GET", REPORTS + "/filters", null, 200).get("canExport"));

    // All movements belong to the head office.
    assertEquals(0, call("branch", "GET", REPORTS + "/summary", null, 200).getInt("transactions"));
    call("branch", "GET", REPORTS + "/days/" + today, null, 403);
    call("branch", "GET", REPORTS + "/summary?officeId=1", null, 404);
    assertEquals(0, call("branch", "GET", AUDIT, null, 200).getInt("totalFilteredRecords"));

    var stranger = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    for (String path : List.of(REPORTS + "/summary?toDate=", AUDIT + "?toDate="))
      assertEquals(
          0,
          stranger
              .get(path(path + today + "&fromDate=" + today))
              .then()
              .statusCode(200)
              .extract()
              .jsonPath()
              .getInt(path.startsWith(AUDIT) ? "totalFilteredRecords" : "transactions"),
          "another tenant sees nothing");
  }

  @Test
  void whatIsNotSupportedIsRefusedAndExplained() {
    Map<String, String> wrong = new TreeMap<>();
    wrong.put("fromDate=yesterday", "fromDate");
    wrong.put("fromDate=2026-12-31", "fromDate");
    wrong.put("fromDate=2020-01-01", "toDate");
    wrong.put("classification=ADMINISTRATIVE", "classification");
    wrong.put("transactionType=PAYROLL", "transactionType");
    wrong.put("report=EVERYTHING", "report");
    wrong.put("processingStatus=DONE", "processingStatus");
    wrong.put("reference=%25", "reference");
    for (String path : List.of("/summary", "/transactions", "/export"))
      wrong.forEach(
          (query, field) -> {
            var error = call("analyst", "GET", REPORTS + path + "?" + query, null, 400);
            assertEquals(field, error.getString("errors[0].parameterName"), path + query);
          });
    for (String query : List.of("limit=201", "offset=-1", "orderBy=client_id", "sortOrder=UP"))
      call("analyst", "GET", REPORTS + "/transactions?" + query, null, 400);
    for (String query :
        List.of("eventType=X", "resource=LOAN", "resourceId=1", "dimension=X", "limit=0"))
      call("analyst", "GET", AUDIT + "?" + query, null, 400);
    call("analyst", "GET", REPORTS + "/days/2026-12-31", null, 400);
  }

  /** Records movements of every owner, and signs one of two batches, whose id it returns. */
  private long businessDay() {
    long signed = movement("CORE", "WITHDRAWAL", "100.10", Map.of());
    long waiting = movement("CORE", "WITHDRAWAL", "40", Map.of());
    movement(
        "CORE",
        "WITHDRAWAL",
        "7.25",
        Map.of("currencyCode", "USD", "sourceAccountReference", "BANORTE-CUSTOMERS-USD"));
    movement("CORE", "DEPOSIT", "50.25", external("INCOMING", "BANORTE", "=BANK+1"));
    movement("STP", "INCOMING", "75.50", external("INCOMING", "STP", "T-" + today));
    movement("ERP", "INCOME", "500.12", institution(external("INCOMING", "INTERNAL", null)));
    movement("ERP", "SUPPLIER", "60", institution(Map.of()));
    movement("ERP", "EXPENSE", "80.75", institution(Map.of()));
    movement("HR", "PAYROLL", "9999", institution(external("OUTGOING", "INTERNAL", null)));
    batch("maker", "CUSTOMER_PAYMENTS", List.of(waiting), 200);
    long batch = batch("maker", "CUSTOMER_PAYMENTS", List.of(signed), 200).getLong("id");
    long request = submit("maker", new Draft(batch, null, null), null).getLong("request.id");
    decide("checker", REQUESTS, request, "approve", "Reviewed", 200);
    return batch;
  }

  private static Map<String, Object> external(String direction, String channel, String bank) {
    Map<String, Object> changes = new HashMap<>();
    changes.put("executionMode", "EXTERNAL");
    changes.put("direction", direction);
    changes.put("channel", channel);
    changes.put("externalReference", bank);
    return changes;
  }

  private static Map<String, Object> institution(Map<String, Object> more) {
    Map<String, Object> changes = new HashMap<>(more);
    changes.put("clientId", null);
    changes.put("sourceAccountReference", "BANORTE-OPERATING");
    return changes;
  }

  private long movement(String system, String category, String amount, Map<String, ?> changes) {
    Map<String, Object> body = new HashMap<>();
    body.put("sourceSystem", system);
    body.put("sourceCategory", category);
    body.put("idempotencyKey", "KEY-" + numbers.incrementAndGet());
    body.put("officeId", 1);
    body.put("businessDate", today);
    body.put("direction", "OUTGOING");
    body.put("channel", "BANORTE");
    body.put("executionMode", "HOST_TO_HOST");
    body.put("currencyCode", "MXN");
    body.put("amount", new BigDecimal(amount));
    body.put("clientId", client);
    body.put("sourceAccountReference", "BANORTE-CUSTOMERS");
    body.put("destinationAccountReference", "BENEFICIARY-1");
    body.putAll(changes);
    return call("maker", "POST", TRANSACTIONS, body, 200).getLong("id");
  }

  /** Totals of the business date straight from the table. */
  private Map<String, BigDecimal> database() {
    Map<String, BigDecimal> totals = new TreeMap<>();
    value(
            "SELECT concat_ws(' ', currency_code, classification, direction) || '=' || SUM(amount)"
                + " FROM m_treasury_transaction WHERE business_date = '"
                + today
                + "' AND classification <> 'ADMINISTRATIVE' AND processing_status <> 'CANCELLED'"
                + " GROUP BY currency_code, classification, direction")
        .lines()
        .map(line -> line.split("="))
        .forEach(line -> totals.put(line[0], new BigDecimal(line[1]).setScale(2)));
    return totals;
  }

  private static Map<String, BigDecimal> totals(List<Map<String, Object>> lines) {
    Map<String, BigDecimal> totals = new TreeMap<>();
    for (var line : lines)
      assertNull(
          totals.put(
              line.get("currencyCode")
                  + " "
                  + line.get("classification")
                  + " "
                  + line.get("direction"),
              new BigDecimal("" + line.get("amount")).setScale(2)));
    return totals;
  }

  /** Digest of every table of treasury but the audit history. */
  private String records() {
    var tables =
        value(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
                    + " AND (table_name LIKE 'm_treasury%' OR table_name LIKE 'm_banorte%') AND"
                    + " table_name <> 'm_treasury_audit_event' ORDER BY 1")
            .lines()
            .toList();
    var digests = new ArrayList<String>();
    for (String table : tables)
      digests.add(
          "(SELECT md5(COALESCE(string_agg(x::text, '|' ORDER BY x::text), '')) FROM "
              + table
              + " x)");
    return value("SELECT concat_ws(',', " + String.join(", ", digests) + ")");
  }

  private static List<String> column(XSSFWorkbook book, String sheet, int column) {
    var format = new DataFormatter(Locale.ROOT);
    List<String> values = new ArrayList<>();
    for (var row : book.getSheet(sheet))
      if (row.getRowNum() > 0) values.add(format.formatCellValue(row.getCell(column)));
    return values.stream().sorted().toList();
  }
}
