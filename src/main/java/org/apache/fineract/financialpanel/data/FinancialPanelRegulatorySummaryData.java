/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Regulatory totals over every credit file the user may see, never a page (WEB-1841). They are kept
 * apart from the operational totals of the panel. A count is null, not zero, when nothing reported
 * the evidence it needs. populationComplete is false while the Twenty CRM cannot list its current
 * or historical Opportunities, because files without a loan in Mifos X are then missing.
 */
public record FinancialPanelRegulatorySummaryData(
    LocalDate businessDate,
    OffsetDateTime generatedAt,
    Long officeId,
    boolean populationComplete,
    long files,
    List<FinancialPanelTasksData.Count> filesByCreditStatus,
    Completeness completeness,
    RetentionTotals retention,
    CertificationTotals certification,
    CnbvTotals cnbv,
    List<DeadlineData> deadlines,
    C0441Report c0441,
    List<FinancialPanelSourceData> sources) {

  /** missingItems is the number of documents missing across the incomplete files. */
  public record Completeness(
      long total, Long complete, Long incomplete, Long missingItems, long unknown) {}

  /**
   * active includes files kept only by a legal hold. A file can be in legalHold or extended and in
   * one of the others; legalHoldUnknown are files whose source does not say.
   */
  public record RetentionTotals(
      long active,
      Long periodEnded,
      long notStarted,
      long unknown,
      Long legalHold,
      Long extended,
      long legalHoldUnknown) {}

  /** Documents in the indexes, except filesWithoutIndex. */
  public record CertificationTotals(
      Long certified, Long missing, Long notApplicable, Long unknown, long filesWithoutIndex) {}

  /**
   * Requests of the CNBV for files the user may see. authorized is false without READ_AUDIT. status
   * is AVAILABLE or UNAVAILABLE. loggedConsultations counts the times a file was opened through
   * Mifos for the CNBV, which does not mean that a request was fulfilled.
   */
  public record CnbvTotals(
      boolean authorized,
      String status,
      Long recorded,
      Long fulfilled,
      Long fulfilledOnTime,
      Long pending,
      Long overdue,
      Long withoutDeadline,
      Long loggedConsultations) {}

  /**
   * One of R1 to R6. reason is NOT_DEFINED while no source defines it. evidenceAvailable says
   * whether a receipt proves its fulfilment.
   */
  public record DeadlineData(
      String code,
      DeadlineStatus status,
      String reason,
      String description,
      String obligation,
      String responsibleRole,
      LocalDate dueOn,
      LocalDate fulfilledOn,
      boolean evidenceAvailable) {}

  public enum DeadlineStatus {
    UPCOMING,
    DUE,
    OVERDUE,
    FULFILLED_ON_TIME,
    FULFILLED_LATE,
    NOT_APPLICABLE,
    UNKNOWN
  }

  /**
   * The C-0441 credits of one quarter: each credit issued, renewed or restructured in it, counted
   * once. applicabilityUnknown are the ones whose customer or credit class is not known.
   * eventDateUnknown are applicable credits of any period without a recorded date.
   */
  public record C0441Report(
      String quarter,
      LocalDate from,
      LocalDate to,
      LocalDate effectiveFrom,
      long applicable,
      Long complete,
      Long incomplete,
      long dataUnknown,
      long applicabilityUnknown,
      long eventDateUnknown,
      Submission submission,
      Submissions submissions) {}

  /** The R7 submission of the selected quarter. reason is a stable code or null. */
  public record Submission(
      SubmissionStatus status,
      String reason,
      LocalDate dueOn,
      List<RecipientSubmission> recipients) {}

  public enum SubmissionStatus {
    NOT_YET_APPLICABLE,
    PERIOD_OPEN,
    SUBMISSION_PENDING,
    SUBMITTED_ON_TIME,
    SUBMITTED_LATE,
    OVERDUE,
    EVIDENCE_UNAVAILABLE
  }

  /** submittedOn is only set when a receipt proves it. */
  public record RecipientSubmission(String recipient, LocalDate submittedOn, Boolean onTime) {}

  /** Quarters whose deadline has passed, how many were submitted on time, and the next deadline. */
  public record Submissions(
      long dueQuarters, Long onTime, String nextQuarter, LocalDate nextDueOn) {}
}
