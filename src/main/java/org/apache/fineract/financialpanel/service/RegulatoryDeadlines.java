/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.DeadlineData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.DeadlineStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.RecipientSubmission;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.Submission;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.SubmissionStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.Submissions;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.C0441Submission;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Deadline;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Fulfilment;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Recipient;

/**
 * States of the regulatory deadlines on the business date of the tenant. A null list of evidence
 * means that no source answered, which is never the same as nothing being submitted.
 */
final class RegulatoryDeadlines {

  static final String NOT_DEFINED = "NOT_DEFINED";
  static final String DUE_DATE_NOT_DEFINED = "DUE_DATE_NOT_DEFINED";
  static final String APPLICABILITY_NOT_DEFINED = "APPLICABILITY_NOT_DEFINED";
  static final String BEFORE_EFFECTIVE_DATE = "BEFORE_EFFECTIVE_DATE";
  static final String PERIOD_NOT_STARTED = "PERIOD_NOT_STARTED";
  static final String EVIDENCE_SOURCE_UNAVAILABLE = "EVIDENCE_SOURCE_UNAVAILABLE";

  private static final List<String> CODES =
      IntStream.rangeClosed(1, 6).mapToObj(number -> "R" + number).toList();

  private RegulatoryDeadlines() {}

  /** R1 to R6, always all of them, so one that nobody defined is visible as such. */
  static List<DeadlineData> deadlines(final List<Deadline> defined, final LocalDate businessDate) {
    final Map<String, Deadline> byCode = new HashMap<>();
    if (defined != null) {
      defined.stream()
          .filter(Objects::nonNull)
          .filter(deadline -> deadline.code() != null)
          .forEach(deadline -> byCode.putIfAbsent(deadline.code(), deadline));
    }
    return CODES.stream().map(code -> deadline(code, byCode.get(code), businessDate)).toList();
  }

  private static DeadlineData deadline(
      final String code, final Deadline deadline, final LocalDate businessDate) {
    if (deadline == null) {
      return new DeadlineData(
          code, DeadlineStatus.UNKNOWN, NOT_DEFINED, null, null, null, null, null, false);
    }
    final LocalDate fulfilledOn = Fulfilment.provenOn(deadline.fulfilment(), businessDate);
    final LocalDate dueOn = deadline.dueOn();
    final DeadlineStatus status;
    String reason = null;
    if (Boolean.FALSE.equals(deadline.applicable())) {
      status = DeadlineStatus.NOT_APPLICABLE;
    } else if (deadline.applicable() == null) {
      status = DeadlineStatus.UNKNOWN;
      reason = APPLICABILITY_NOT_DEFINED;
    } else if (dueOn == null) {
      status = DeadlineStatus.UNKNOWN;
      reason = DUE_DATE_NOT_DEFINED;
    } else if (fulfilledOn != null) {
      status =
          fulfilledOn.isAfter(dueOn)
              ? DeadlineStatus.FULFILLED_LATE
              : DeadlineStatus.FULFILLED_ON_TIME;
    } else if (businessDate.isAfter(dueOn)) {
      status = DeadlineStatus.OVERDUE;
    } else {
      status = businessDate.isEqual(dueOn) ? DeadlineStatus.DUE : DeadlineStatus.UPCOMING;
    }
    return new DeadlineData(
        code,
        status,
        reason,
        deadline.description(),
        deadline.obligation(),
        deadline.responsibleRole(),
        dueOn,
        fulfilledOn,
        fulfilledOn != null);
  }

  /**
   * The C-0441 submission of one quarter (R7). It is made once both the CNBV and the Supervisory
   * Committee of the Federation have a receipt dated after the quarter ended.
   */
  static Submission submission(
      final RegulatoryQuarter quarter,
      final List<C0441Submission> receipts,
      final LocalDate businessDate) {
    if (quarter.compareTo(RegulatoryQuarter.FIRST_C0441) < 0) {
      return new Submission(
          SubmissionStatus.NOT_YET_APPLICABLE, BEFORE_EFFECTIVE_DATE, null, List.of());
    }
    if (businessDate.isBefore(quarter.from())) {
      return new Submission(
          SubmissionStatus.NOT_YET_APPLICABLE, PERIOD_NOT_STARTED, quarter.dueOn(), List.of());
    }
    if (!businessDate.isAfter(quarter.to())) {
      return new Submission(SubmissionStatus.PERIOD_OPEN, null, quarter.dueOn(), List.of());
    }
    if (receipts == null) {
      return new Submission(
          SubmissionStatus.EVIDENCE_UNAVAILABLE,
          EVIDENCE_SOURCE_UNAVAILABLE,
          quarter.dueOn(),
          List.of());
    }
    final List<RecipientSubmission> recipients = new ArrayList<>();
    for (Recipient recipient : Recipient.values()) {
      final LocalDate submittedOn = submittedOn(quarter, recipient, receipts, businessDate);
      recipients.add(
          new RecipientSubmission(
              recipient.name(),
              submittedOn,
              submittedOn == null ? null : !submittedOn.isAfter(quarter.dueOn())));
    }
    final SubmissionStatus status;
    if (recipients.stream().allMatch(item -> item.submittedOn() != null)) {
      status =
          recipients.stream().allMatch(RecipientSubmission::onTime)
              ? SubmissionStatus.SUBMITTED_ON_TIME
              : SubmissionStatus.SUBMITTED_LATE;
    } else {
      status =
          businessDate.isAfter(quarter.dueOn())
              ? SubmissionStatus.OVERDUE
              : SubmissionStatus.SUBMISSION_PENDING;
    }
    return new Submission(status, null, quarter.dueOn(), List.copyOf(recipients));
  }

  /** The first valid receipt; one dated before the quarter ended cannot cover it. */
  private static LocalDate submittedOn(
      final RegulatoryQuarter quarter,
      final Recipient recipient,
      final List<C0441Submission> receipts,
      final LocalDate businessDate) {
    return receipts.stream()
        .filter(Objects::nonNull)
        .filter(item -> quarter.toString().equals(item.quarter()) && recipient == item.recipient())
        .map(item -> Fulfilment.provenOn(item.fulfilment(), businessDate))
        .filter(Objects::nonNull)
        .filter(on -> on.isAfter(quarter.to()))
        .min(LocalDate::compareTo)
        .orElse(null);
  }

  /** Every quarter from the first C-0441 one whose deadline has passed. */
  static Submissions submissions(
      final List<C0441Submission> receipts, final LocalDate businessDate) {
    long due = 0;
    long onTime = 0;
    RegulatoryQuarter quarter = RegulatoryQuarter.FIRST_C0441;
    while (businessDate.isAfter(quarter.dueOn())) {
      due++;
      if (submission(quarter, receipts, businessDate).status()
          == SubmissionStatus.SUBMITTED_ON_TIME) {
        onTime++;
      }
      quarter = quarter.next();
    }
    final RegulatoryQuarter next = RegulatoryQuarter.nextSubmission(businessDate);
    return new Submissions(due, receipts == null ? null : onTime, next.toString(), next.dueOn());
  }
}
