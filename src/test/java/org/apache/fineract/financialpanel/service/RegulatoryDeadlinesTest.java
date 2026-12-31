/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.DeadlineData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.DeadlineStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.Submission;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.SubmissionStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.Submissions;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.C0441Submission;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Deadline;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Fulfilment;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Recipient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Quarters, the C-0441 submission (R7) and the deadlines R1 to R6 (WEB-1841). */
class RegulatoryDeadlinesTest {

  private static final RegulatoryQuarter Q1_2028 = RegulatoryQuarter.FIRST_C0441;

  // --- Quarters ------------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
    "2028-Q1, 2028-01-01, 2028-03-31, 2028-04-30",
    "2028-Q2, 2028-04-01, 2028-06-30, 2028-07-31",
    "2028-Q3, 2028-07-01, 2028-09-30, 2028-10-31",
    "2028-Q4, 2028-10-01, 2028-12-31, 2029-01-31"
  })
  void everyQuarterIsDueOnTheLastDayOfTheNextMonth(
      final String text, final LocalDate from, final LocalDate to, final LocalDate dueOn) {
    final RegulatoryQuarter quarter = RegulatoryQuarter.parse(text);

    assertEquals(from, quarter.from());
    assertEquals(to, quarter.to());
    assertEquals(dueOn, quarter.dueOn());
    assertEquals(quarter, RegulatoryQuarter.of(from));
    assertEquals(quarter, RegulatoryQuarter.of(to));
    assertTrue(quarter.contains(from) && quarter.contains(to));
    assertFalse(quarter.contains(from.minusDays(1)) || quarter.contains(to.plusDays(1)));
    assertFalse(quarter.contains(null));
    assertEquals(text, quarter.toString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"2028-Q0", "2028-Q5", "2028Q1", "28-Q1", "2028-01", "1999-Q4", "Q1-2028"})
  void anythingElseIsNotAQuarter(final String text) {
    assertNull(RegulatoryQuarter.parse(text));
  }

  @ParameterizedTest
  @CsvSource({
    "2026-12-31, 2028-Q1",
    "2028-04-30, 2028-Q1",
    "2028-05-01, 2028-Q2",
    "2028-07-31, 2028-Q2",
    "2028-08-01, 2028-Q3",
    "2028-12-31, 2028-Q4",
    "2029-01-31, 2028-Q4",
    "2029-02-01, 2029-Q1"
  })
  void theNextSubmissionFollowsTheDeadlineAndTheYear(final LocalDate today, final String expected) {
    assertEquals(expected, RegulatoryQuarter.nextSubmission(today).toString());
  }

  // --- C-0441 submission (R7) ------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
    "2028-Q1, 2027-12-31, NOT_YET_APPLICABLE",
    "2028-Q1, 2028-01-01, PERIOD_OPEN",
    "2028-Q1, 2028-03-31, PERIOD_OPEN",
    "2028-Q1, 2028-04-01, SUBMISSION_PENDING",
    "2028-Q1, 2028-04-30, SUBMISSION_PENDING",
    "2028-Q1, 2028-05-01, OVERDUE",
    "2028-Q2, 2028-07-31, SUBMISSION_PENDING",
    "2028-Q2, 2028-08-01, OVERDUE",
    "2028-Q3, 2028-10-31, SUBMISSION_PENDING",
    "2028-Q3, 2028-11-01, OVERDUE",
    "2028-Q4, 2028-12-31, PERIOD_OPEN",
    "2028-Q4, 2029-01-31, SUBMISSION_PENDING",
    "2028-Q4, 2029-02-01, OVERDUE"
  })
  void withoutAReceiptTheStateFollowsTheCalendar(
      final String quarter, final LocalDate today, final SubmissionStatus expected) {
    assertEquals(
        expected,
        RegulatoryDeadlines.submission(RegulatoryQuarter.parse(quarter), List.of(), today)
            .status());
  }

  @Test
  void aQuarterBeforeTheFirstOneIsNeverOverdue() {
    final Submission submission =
        RegulatoryDeadlines.submission(
            RegulatoryQuarter.parse("2027-Q4"), List.of(), LocalDate.of(2030, 1, 1));

    assertEquals(SubmissionStatus.NOT_YET_APPLICABLE, submission.status());
    assertEquals("BEFORE_EFFECTIVE_DATE", submission.reason());
    assertNull(submission.dueOn());
  }

  @Test
  void withoutASourceAClosedQuarterIsNeitherSubmittedNorOverdue() {
    final Submission submission =
        RegulatoryDeadlines.submission(Q1_2028, null, LocalDate.of(2028, 6, 1));

    assertEquals(SubmissionStatus.EVIDENCE_UNAVAILABLE, submission.status());
    assertEquals(LocalDate.of(2028, 4, 30), submission.dueOn());
    assertTrue(submission.recipients().isEmpty());
    assertNull(RegulatoryDeadlines.submissions(null, LocalDate.of(2028, 6, 1)).onTime());
  }

  @ParameterizedTest
  @CsvSource({
    "2028-04-30, 2028-04-30, SUBMITTED_ON_TIME",
    "2028-04-01, 2028-05-01, SUBMITTED_LATE",
    "2028-05-02, 2028-05-02, SUBMITTED_LATE",
    "2028-04-10, , OVERDUE",
    // A receipt from before the quarter ended, or in the future, proves nothing.
    "2028-03-31, 2028-04-10, OVERDUE",
    "2028-04-10, 2029-01-01, OVERDUE"
  })
  void theQuarterIsSubmittedOnceBothRecipientsHaveIt(
      final LocalDate cnbv, final LocalDate committee, final SubmissionStatus expected) {
    final List<C0441Submission> receipts = new ArrayList<>();
    receipts.add(receipt("2028-Q1", Recipient.CNBV, cnbv, "ACK-1"));
    if (committee != null) {
      receipts.add(
          receipt("2028-Q1", Recipient.FEDERATION_SUPERVISORY_COMMITTEE, committee, "ACK-2"));
    }

    assertEquals(
        expected,
        RegulatoryDeadlines.submission(Q1_2028, receipts, LocalDate.of(2028, 6, 1)).status());
  }

  @Test
  void aDateWithoutItsReceiptIsNotASubmission() {
    final LocalDate on = LocalDate.of(2028, 4, 10);
    final Submission submission =
        RegulatoryDeadlines.submission(
            Q1_2028,
            List.of(
                receipt("2028-Q1", Recipient.CNBV, on, "ACK-1"),
                receipt("2028-Q1", Recipient.FEDERATION_SUPERVISORY_COMMITTEE, on, " "),
                new C0441Submission("2028-Q1", Recipient.FEDERATION_SUPERVISORY_COMMITTEE, null)),
            LocalDate.of(2028, 4, 20));

    assertEquals(SubmissionStatus.SUBMISSION_PENDING, submission.status());
    assertEquals(on, submission.recipients().get(0).submittedOn());
    assertTrue(submission.recipients().get(0).onTime());
    assertNull(submission.recipients().get(1).submittedOn());
    assertNull(submission.recipients().get(1).onTime());
  }

  @Test
  void onlyQuartersWhoseDeadlinePassedAreCounted() {
    final LocalDate april = LocalDate.of(2028, 4, 20);
    final LocalDate august = LocalDate.of(2028, 8, 3);
    final List<C0441Submission> receipts =
        List.of(
            receipt("2028-Q1", Recipient.CNBV, april, "A"),
            receipt("2028-Q1", Recipient.FEDERATION_SUPERVISORY_COMMITTEE, april, "B"),
            receipt("2028-Q2", Recipient.CNBV, august, "C"),
            receipt("2028-Q2", Recipient.FEDERATION_SUPERVISORY_COMMITTEE, august, "D"));

    assertEquals(
        new Submissions(0, 0L, "2028-Q1", LocalDate.of(2028, 4, 30)),
        RegulatoryDeadlines.submissions(receipts, LocalDate.of(2028, 4, 30)));
    assertEquals(
        new Submissions(3, 1L, "2028-Q4", LocalDate.of(2029, 1, 31)),
        RegulatoryDeadlines.submissions(receipts, LocalDate.of(2029, 1, 15)));
  }

  // --- R1 to R6 --------------------------------------------------------------------------------

  @Test
  void deadlinesThatNobodyDefinedAreShownAsUndefined() {
    final LocalDate today = LocalDate.of(2027, 1, 1);

    for (List<Deadline> defined : Arrays.asList(null, List.<Deadline>of())) {
      final List<DeadlineData> deadlines = RegulatoryDeadlines.deadlines(defined, today);
      assertEquals(
          List.of("R1", "R2", "R3", "R4", "R5", "R6"),
          deadlines.stream().map(DeadlineData::code).toList());
      for (DeadlineData deadline : deadlines) {
        assertEquals(DeadlineStatus.UNKNOWN, deadline.status());
        assertEquals("NOT_DEFINED", deadline.reason());
        assertNull(deadline.dueOn());
        assertNull(deadline.description());
        assertFalse(deadline.evidenceAvailable());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "2027-01-02, true, , , UPCOMING, ",
    "2027-01-01, true, , , DUE, ",
    "2026-12-31, true, , , OVERDUE, ",
    "2026-12-31, true, 2026-12-31, ACK, FULFILLED_ON_TIME, ",
    "2026-12-30, true, 2026-12-31, ACK, FULFILLED_LATE, ",
    "2026-12-30, true, 2026-12-30, , OVERDUE, ",
    "2027-02-01, true, 2027-01-20, ACK, UPCOMING, ",
    "2026-12-30, false, , , NOT_APPLICABLE, ",
    "2026-12-30, , , , UNKNOWN, APPLICABILITY_NOT_DEFINED",
    ", true, , , UNKNOWN, DUE_DATE_NOT_DEFINED"
  })
  void aDefinedDeadlineFollowsItsDateAndItsReceipt(
      final LocalDate dueOn,
      final Boolean applicable,
      final LocalDate fulfilledOn,
      final String reference,
      final DeadlineStatus expected,
      final String reason) {
    final DeadlineData deadline =
        RegulatoryDeadlines.deadlines(
                List.of(
                    new Deadline(
                        "R3",
                        "Synthetic",
                        "Synthetic obligation",
                        "Compliance",
                        dueOn,
                        applicable,
                        new Fulfilment(fulfilledOn, reference))),
                LocalDate.of(2027, 1, 1))
            .get(2);

    assertEquals("R3", deadline.code());
    assertEquals(expected, deadline.status());
    assertEquals(reason, deadline.reason());
    assertEquals("Compliance", deadline.responsibleRole());
  }

  private static C0441Submission receipt(
      final String quarter, final Recipient recipient, final LocalDate on, final String reference) {
    return new C0441Submission(quarter, recipient, new Fulfilment(on, reference));
  }
}
