/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.apache.fineract.treasury.service.TreasuryReportData.Metric;
import org.apache.fineract.treasury.service.TreasuryReportData.Report;
import org.apache.fineract.treasury.service.TreasuryReportData.Row;
import org.apache.fineract.treasury.service.TreasuryReportData.Unavailable;
import org.junit.jupiter.api.Test;

/** Whether the reports say what was recorded, and only to those who may know. */
class TreasuryReportsIntegrationTest extends TreasuryReportSupport {
  @Test
  void theSummaryAgreesWithEveryRecordAndMixesNothing() {
    businessDay();
    as(analyst);
    var summary = reports.summary(TODAYS);
    assertEquals(TODAY, summary.fromDate());
    assertEquals(TODAY, summary.toDate());
    // Worked out by hand from the movements that businessDay() lists.
    assertEquals(
        List.of(
            "MXN CREDIT_ACCESSORY OUTGOING 1 90",
            "MXN CUSTOMER INCOMING 2 125.75",
            "MXN CUSTOMER OUTGOING 6 158",
            "MXN ENTITY INCOMING 1 500.12",
            "MXN ENTITY OUTGOING 3 211.25",
            "MXN UNCLASSIFIED OUTGOING 1 5",
            "USD CUSTOMER OUTGOING 1 7.25"),
        totals(summary.totals()).stream().sorted().toList());
    assertEquals(15, summary.transactions());
    assertEquals(1, summary.discardedDrafts());

    assertEquals(
        List.of("MXN CUSTOMER 2 125.75", "MXN ENTITY 1 500.12"), figure(summary, Metric.INCOMING));
    assertEquals(
        List.of(
            "MXN CREDIT_ACCESSORY 1 90",
            "MXN CUSTOMER 6 158",
            "MXN ENTITY 3 211.25",
            "MXN UNCLASSIFIED 1 5",
            "USD CUSTOMER 1 7.25"),
        figure(summary, Metric.OUTGOING));
    assertEquals(
        List.of("MXN CUSTOMER 8 283.75", "USD CUSTOMER 1 7.25"), figure(summary, Metric.CUSTOMER));
    assertEquals(List.of("MXN ENTITY 4 711.37"), figure(summary, Metric.ENTITY));
    assertEquals(List.of("MXN CREDIT_ACCESSORY 1 90"), figure(summary, Metric.CREDIT_ACCESSORY));
    assertEquals(List.of("MXN UNCLASSIFIED 1 5"), figure(summary, Metric.UNCLASSIFIED));
    assertEquals(List.of("MXN CUSTOMER 1 75.5"), figure(summary, Metric.STP_INCOMING));
    assertEquals(List.of("MXN CUSTOMER 1 25"), figure(summary, Metric.STP_OUTGOING));
    assertEquals(List.of("MXN CUSTOMER 4 85"), figure(summary, Metric.AUTHORIZED));
    assertEquals(
        List.of(
            "MXN CREDIT_ACCESSORY 1 90",
            "MXN CUSTOMER 2 73",
            "MXN ENTITY 3 211.25",
            "USD CUSTOMER 1 7.25"),
        figure(summary, Metric.PENDING_AUTHORIZATION));
    assertEquals(List.of("MXN CUSTOMER 2 55"), figure(summary, Metric.PENDING_RESPONSE));
    assertEquals(List.of("MXN CUSTOMER 1 10"), figure(summary, Metric.SETTLED));
    assertEquals(List.of("MXN CUSTOMER 1 10"), figure(summary, Metric.RECONCILED));
    assertEquals(List.of("MXN CUSTOMER 1 20"), figure(summary, Metric.REJECTED));
    assertEquals(List.of("MXN CUSTOMER 1 50.25"), figure(summary, Metric.DISCREPANCY));
    assertEquals(List.of(), figure(summary, Metric.FAILED));

    assertEquals(1, summary.unmatchedBankRecords().records());
    assertEquals(
        List.of(),
        summary.unmatchedBankRecords().amounts(),
        "the bank did not say the currency, so nobody can add the amount to anything");
    assertNull(summary.unmatchedStatements(), "nobody counts lines of statements yet");
    assertEquals(List.of(Unavailable.STATEMENT_LINES_NOT_COUNTED), summary.unavailable());

    // The same figures from the tables, without the classes under test.
    assertEquals(
        jdbc.queryForList(
            "SELECT currency_code || ' ' || classification || ' ' || direction || ' ' || COUNT(*)"
                + " || ' ' || TRIM_SCALE(SUM(amount)) FROM m_treasury_transaction WHERE"
                + " transaction_type NOT IN ('PAYROLL', 'OTHER_ADMINISTRATIVE') AND"
                + " processing_status <> 'CANCELLED' GROUP BY currency_code, classification,"
                + " direction ORDER BY 1",
            String.class),
        totals(summary.totals()).stream().sorted().toList());
  }

  @Test
  void eachReportHasItsMovementsAndTogetherTheyHaveAll() {
    var day = businessDay();
    as(analyst);
    Map<Report, List<String>> expected =
        Map.ofEntries(
            Map.entry(Report.REFERENCED_DEPOSITS, List.of("50.25")),
            Map.entry(Report.CUSTOMER_WITHDRAWALS, List.of("10", "20", "30", "40", "7.25", "33")),
            Map.entry(Report.CREDIT_DISBURSEMENTS, List.of()),
            Map.entry(Report.OPERATING_INCOME, List.of("500.12")),
            Map.entry(Report.OPERATING_EXPENSES, List.of("80.75")),
            Map.entry(Report.SUPPLIER_AND_SERVICE_PAYMENTS, List.of("60", "70.5")),
            Map.entry(Report.INTERNAL_MOVEMENTS, List.of()),
            Map.entry(Report.CREDIT_ACCESSORIES, List.of("90")),
            Map.entry(Report.STP_INCOMING, List.of("75.5")),
            Map.entry(Report.STP_OUTGOING, List.of("25")),
            Map.entry(
                Report.BANORTE_HOST_TO_HOST,
                List.of("10", "20", "30", "40", "7.25", "60", "70.5", "80.75", "90", "33")));
    assertEquals(EnumSet.allOf(Report.class), expected.keySet());
    expected.forEach(
        (report, amounts) ->
            assertEquals(
                amounts.stream().sorted().toList(),
                amounts(q -> q.report = report).stream().sorted().toList(),
                report::name));

    var row = rows(q -> q.report = Report.CREDIT_ACCESSORIES).getFirst();
    assertEquals(day.folio, row.accessoryFolio());
    assertEquals(NORTH_CLIENT, row.clientId());
    assertEquals(NORTH_LOAN, row.loanId());
    assertEquals("North", row.officeName());
    assertEquals(TreasuryClassification.CREDIT_ACCESSORY, row.classification());
    var received = rows(q -> q.report = Report.STP_INCOMING).getFirst();
    assertEquals("T-1", received.trackingReference());
    assertEquals(TreasuryProcessingStatus.ACCEPTED, received.processingStatus());
    var sent = rows(q -> q.report = Report.STP_OUTGOING).getFirst();
    assertEquals(tracking(day.transfer, 0), sent.trackingReference());
    assertEquals(day.transfer.internalReference(), sent.batchReference());
    assertNull(rows(q -> q.report = Report.OPERATING_INCOME).getFirst().batchReference());
  }

  @Test
  void filtersNarrowTheRowsAndTheSummaryAlike() {
    var day = businessDay();
    as(analyst);
    Map<String, Consumer<Question>> filters =
        Map.ofEntries(
            Map.entry("90", q -> q.classification = TreasuryClassification.CREDIT_ACCESSORY),
            Map.entry("70.5", q -> q.type = TreasuryTransactionType.SERVICE_PAYMENT),
            Map.entry("7.25", q -> q.currency = "USD"),
            Map.entry("33", q -> q.office = SOUTH),
            Map.entry("20", q -> q.processing = TreasuryProcessingStatus.REJECTED),
            Map.entry("50.25", q -> q.reconciliation = TreasuryReconciliationStatus.DISCREPANCY),
            Map.entry("40", q -> q.reference = day.pending.internalReference().toLowerCase()),
            Map.entry("10", q -> q.externalReference = "BNK-1"),
            Map.entry("75.5", q -> q.externalReference = "T-1"),
            Map.entry("25", q -> q.externalReference = tracking(day.transfer, 0)),
            Map.entry("8888", q -> q.processing = TreasuryProcessingStatus.CANCELLED));
    filters.forEach(
        (amount, filter) -> {
          assertEquals(List.of(amount), amounts(filter));
          var summary = reports.summary(Question.of(filter));
          assertEquals(1, summary.transactions(), amount);
          assertEquals(amount, plain(summary.totals().getFirst().amount()));
        });
    assertEquals(List.of("90"), amounts(q -> q.folio = day.folio));
    assertEquals(List.of(), amounts(q -> q.folio = "ACC-UNKNOWN"));
    assertEquals(
        2,
        rows(q -> {
              q.channel = TreasuryChannel.STP;
              q.authorization = null;
            })
            .size());
    assertEquals(
        List.of("25"),
        amounts(
            q -> {
              q.authorization = TreasuryAuthorizationStatus.AUTHORIZED;
              q.channel = TreasuryChannel.STP;
              q.direction = TreasuryDirection.OUTGOING;
            }));
    // Percent and underscore have no meaning of their own.
    assertEquals(List.of(), amounts(q -> q.reference = "_"));
    invalid("reference", () -> rows(q -> q.reference = "%"));
  }

  @Test
  void thePeriodIsBusinessDatesAndBounded() {
    as(maker);
    transactions.record(withdrawal(key(), "1"));
    newDay(TODAY.plusDays(1));
    transactions.record(southern("2"));
    as(analyst);
    assertEquals(List.of("2"), amounts(q -> {}));
    assertEquals(List.of("1"), amounts(q -> q.to = TODAY));
    assertEquals(List.of("1", "2"), amounts(q -> q.from = TODAY));
    assertEquals(
        List.of(), amounts(q -> q.from = q.to = TODAY.minusDays(1)), "nothing is not an error");
    var empty = reports.summary(Question.of(q -> q.to = TODAY.minusDays(1)));
    assertEquals(0, empty.transactions());
    assertEquals(List.of(), empty.totals());
    assertNull(empty.unmatchedBankRecords(), "no file ever came");
    assertTrue(empty.unavailable().contains(Unavailable.NO_BANK_FILES));

    invalid("fromDate", () -> rows(q -> q.from = TODAY.plusDays(2)));
    limit(2, null);
    assertEquals(2, rows(q -> q.from = TODAY).size());
    invalid("toDate", () -> rows(q -> q.from = TODAY.minusDays(1)));
  }

  @Test
  void pagesAreStableAndSortedByTheServer() {
    as(maker);
    for (int i = 0; i < 7; i++) transactions.record(withdrawal(key(), "5"));
    as(analyst);
    var seen = new ArrayList<Long>();
    for (int offset = 0; offset < 9; offset += 3) {
      var page = reports.transactions(TODAYS, new Window(offset, 3, "amount", "DESC"));
      assertEquals(7, page.getTotalFilteredRecords());
      page.getPageItems().stream().map(Row::id).forEach(seen::add);
    }
    assertEquals(7, seen.size());
    assertEquals(7, seen.stream().distinct().count(), "equal amounts must not repeat or vanish");
    for (String field : reports.options().orderBy())
      assertEquals(
          7, reports.transactions(TODAYS, new Window(0, 200, field, "ASC")).getPageItems().size());
    invalid("orderBy", () -> reports.transactions(TODAYS, new Window(0, 10, "client_id", null)));
    invalid("pagination", () -> reports.transactions(TODAYS, new Window(0, 201, null, null)));
  }

  @Test
  void payrollIsNeitherShownNorCountedNorFound() {
    businessDay();
    as(analyst);
    assertEquals(1, count("m_treasury_transaction WHERE classification = 'ADMINISTRATIVE'"));
    assertFalse(amounts(q -> {}).contains("9999"));
    invalid(
        "classification",
        () -> rows(q -> q.classification = TreasuryClassification.ADMINISTRATIVE));
    invalid("transactionType", () -> rows(q -> q.type = TreasuryTransactionType.PAYROLL));
    var options = reports.options();
    assertFalse(options.classifications().contains(TreasuryClassification.ADMINISTRATIVE));
    assertFalse(options.transactionTypes().contains(TreasuryTransactionType.PAYROLL));
  }

  @Test
  void usersSeeTheirOfficesAndOnlyCustomersTheyMayRead() {
    var day = businessDay();
    as(branch);
    assertTrue(rows(q -> {}).stream().allMatch(row -> row.officeId() == NORTH));
    var summary = reports.summary(TODAYS);
    assertEquals(
        List.of(
            "MXN CREDIT_ACCESSORY OUTGOING 1 90",
            "MXN CUSTOMER INCOMING 2 125.75",
            "MXN CUSTOMER OUTGOING 5 125",
            "MXN UNCLASSIFIED OUTGOING 1 5",
            "USD CUSTOMER OUTGOING 1 7.25"),
        totals(summary.totals()).stream().sorted().toList());
    assertNull(summary.unmatchedBankRecords());
    assertTrue(summary.unavailable().contains(Unavailable.HEAD_OFFICE_ONLY));
    assertThrows(RuntimeException.class, () -> rows(q -> q.office = SOUTH));
    assertThrows(RuntimeException.class, () -> rows(q -> q.office = HEAD_OFFICE));
    refused("head.office.required", () -> reports.day(TODAY));
    assertEquals(
        List.of("North"), reports.options().offices().stream().map(o -> o.name()).toList());

    as(reader);
    var masked = rows(q -> q.type = TreasuryTransactionType.CREDIT_ACCESSORY).getFirst();
    assertTrue(masked.masked());
    assertNull(masked.clientId());
    assertNull(masked.loanId());
    assertNull(masked.accessoryFolio());
    denied(() -> rows(q -> q.folio = day.folio));
    assertFalse(reports.options().canReadClients());

    as(user(9, HEAD_OFFICE, ".", TreasuryAccess.EXPORT_REPORT));
    denied(() -> reports.summary(TODAYS));
    denied(() -> reports.transactions(TODAYS, PAGE));
    denied(() -> reports.day(TODAY));
    denied(() -> reports.options());
  }

  @Test
  void aTenantSeesOnlyItsOwnMovements() {
    var day = businessDay();
    tenant("two");
    as(analyst);
    assertEquals(0, reports.summary(TODAYS).transactions());
    assertEquals(List.of(), rows(q -> q.from = TODAY.minusDays(30)));
    assertEquals(List.of(), amounts(q -> q.reference = day.pending.internalReference()));
    assertNull(reports.summary(TODAYS).unmatchedBankRecords());
  }

  /** A day is not finished while the bank and the records differ, whatever else is done. */
  @Test
  void theDayReportShowsWhatIsOutstandingAndClosesNothing() {
    as(analyst);
    var empty = reports.day(TODAY);
    assertEquals(DayStatus.COMPLETED, empty.status());
    assertNull(empty.recorded(), "the end of day has not run");

    var day = businessDay();
    as(analyst);
    String before = records();
    var report = reports.day(TODAY);
    assertEquals(
        List.of(
            DayStatus.PENDING_AUTHORIZATION,
            DayStatus.PENDING_BANK_RESPONSE,
            DayStatus.COMPLETED_WITH_EXCEPTIONS,
            DayStatus.RECONCILIATION_REQUIRED),
        report.conditions());
    assertEquals(15, report.movements().transactions());
    assertEquals(0, report.earlier().transactions());
    assertNull(report.earlier().oldestBusinessDate());
    assertEquals(before, records());
    assertEquals(TODAY, TreasuryAccess.today());

    time("22:00");
    attempt(Job.END_OF_DAY);
    newDay(TODAY.plusDays(1));
    as(analyst);
    assertEquals(DayStatus.PENDING_AUTHORIZATION, reports.day(TODAY).recorded().status());
    var next = reports.day(TODAY.plusDays(1));
    assertEquals(
        List.of(DayStatus.COMPLETED_WITH_EXCEPTIONS),
        next.conditions(),
        "nothing happened today, but earlier batches are still open");
    assertTrue(next.figures().earlierBatchesOpen() > 0);
    assertEquals(0, next.movements().transactions());
    var earlier = next.earlier();
    assertEquals(TODAY, earlier.oldestBusinessDate());
    // All but the reconciled 10 and the rejected 20.
    assertEquals(13, earlier.transactions());
    assertEquals(
        List.of(
            Metric.PENDING_AUTHORIZATION,
            Metric.PENDING_RESPONSE,
            Metric.PENDING_RECONCILIATION,
            Metric.DISCREPANCY),
        earlier.figures().stream().map(f -> f.metric()).toList());
    invalid("businessDate", () -> reports.day(TODAY.plusDays(2)));
    invalid("businessDate", () -> reports.day(null));
    assertNotNull(day);
  }

  @Test
  void aDiscrepancyAloneKeepsTheDayOpen() {
    as(maker);
    // A draft that no batch takes is not payable, so nothing else can be outstanding for it.
    var deposit =
        transactions.record(incoming("CORE", "DEPOSIT", TreasuryChannel.BANORTE, "BANK-1"));
    as(operator);
    transactions.reconcile(
        deposit.id(), deposit.version(), TreasuryReconciliationStatus.DISCREPANCY, "Differs");
    as(analyst);
    assertEquals(List.of(DayStatus.RECONCILIATION_REQUIRED), reports.day(TODAY).conditions());
    time("22:00");
    attempt(Job.END_OF_DAY);
    as(analyst);
    assertEquals(DayStatus.RECONCILIATION_REQUIRED, reports.day(TODAY).recorded().status());
  }

  @Test
  void anInstitutionWithoutConfigurationHasNoDayStatus() {
    tenant("two");
    as(analyst);
    var report = reports.day(TODAY);
    assertNull(report.status());
    assertNull(report.figures());
    assertEquals(0, report.movements().transactions());
  }

  @Test
  void theOptionsAreWhatTheFiltersAccept() {
    as(analyst);
    var options = reports.options();
    assertEquals(TODAY, options.businessDate());
    assertEquals(List.of("MXN", "USD"), options.currencies());
    assertEquals(Arrays.asList(Report.values()), options.reports());
    assertEquals(3, options.offices().size());
    assertTrue(options.canExport());
    assertTrue(options.canReadInstitution());
    assertEquals(366, options.maximumDays());
    assertEquals(50_000, options.maximumExportedTransactions());
  }
}
