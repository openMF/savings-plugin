/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.C0441;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.DeletionBlock;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Item;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Microcredit;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RequirementStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Retention;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.C0441Evidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.RetentionEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;

/**
 * The regulatory rules of one application that never change its score. A value that no approved
 * source publishes stays unknown: nothing is inferred from a product name or from today's date.
 */
final class CreditOriginationRegulatoryAssembler {

  static final LocalDate C0441_EFFECTIVE_FROM = LocalDate.of(2028, 1, 1);
  static final String BEFORE_EFFECTIVE_DATE = "BEFORE_EFFECTIVE_DATE";
  static final int RETENTION_YEARS = 10;
  static final String TERMINATION_SOURCE = "m_loan.closedon_date";

  private static final List<CreditFileDocument> MICROCREDIT_EVIDENCE =
      List.of(
          CreditFileDocument.PAYMENT_CAPACITY_ANALYSIS,
          CreditFileDocument.BUREAU_CONSULTATION,
          CreditFileDocument.VERIFICATION_VISIT);

  private CreditOriginationRegulatoryAssembler() {}

  /**
   * C-0441 applies to commercial credit to legal entities issued, renewed or restructured from
   * 2028. Any one exclusion is enough; without one, every value must be known to apply it.
   * restructuredInPlace is a restructuring that keeps the loan it restructures.
   */
  static C0441 c0441(
      final CreditCustomerProfile profile,
      final CreditClass creditClass,
      final C0441Evidence evidence,
      final LoanLifecycle loan,
      final CreditOriginationStageCode stage,
      final boolean restructuredInPlace) {
    final LocalDate eventDate = eventDate(evidence, loan, restructuredInPlace);
    final String exclusion;
    if (profile != null && profile != CreditCustomerProfile.LEGAL_ENTITY) {
      exclusion = "CUSTOMER_PROFILE";
    } else if (creditClass != null && creditClass != CreditClass.COMMERCIAL) {
      exclusion = "CREDIT_CLASS";
    } else if (eventDate != null && eventDate.isBefore(C0441_EFFECTIVE_FROM)) {
      exclusion = BEFORE_EFFECTIVE_DATE;
    } else {
      exclusion = null;
    }
    if (exclusion != null) {
      return new C0441(
          C0441Status.NOT_APPLICABLE,
          false,
          null,
          exclusion,
          C0441_EFFECTIVE_FROM,
          eventDate,
          null);
    }
    final String unknown;
    if (profile == null) {
      unknown = "CUSTOMER_PROFILE_UNKNOWN";
    } else if (creditClass == null) {
      unknown = "CREDIT_CLASS_UNKNOWN";
    } else {
      unknown = eventDate == null ? "EVENT_DATE_UNKNOWN" : null;
    }
    if (unknown != null) {
      return new C0441(
          C0441Status.UNKNOWN, null, null, unknown, C0441_EFFECTIVE_FROM, eventDate, null);
    }
    final Boolean complete = evidence == null ? null : evidence.dataComplete();
    if (complete == null) {
      return new C0441(
          C0441Status.UNKNOWN,
          true,
          null,
          "DATA_STATUS_UNKNOWN",
          C0441_EFFECTIVE_FROM,
          eventDate,
          null);
    }
    final boolean beforeWon =
        stage != null && stage.compareTo(CreditOriginationStageCode.DISBURSEMENT) < 0;
    return new C0441(
        complete ? C0441Status.COMPLETE : C0441Status.INCOMPLETE,
        true,
        complete,
        complete ? null : "DATA_INCOMPLETE",
        C0441_EFFECTIVE_FROM,
        eventDate,
        !complete && beforeWon ? CreditOriginationRegulatoryData.BLOCKS_WON : null);
  }

  /**
   * The recorded disbursement, else the date the CRM gives, else the expected disbursement. A loan
   * restructured in place keeps its first disbursement in Mifos X, so only the CRM knows when it
   * was restructured.
   */
  private static LocalDate eventDate(
      final C0441Evidence evidence, final LoanLifecycle loan, final boolean restructuredInPlace) {
    if (restructuredInPlace) {
      return evidence == null ? null : evidence.eventDate();
    }
    if (loan != null && loan.disbursedOn() != null) {
      return loan.disbursedOn();
    }
    if (evidence != null && evidence.eventDate() != null) {
      return evidence.eventDate();
    }
    return loan == null ? null : loan.expectedDisbursementOn();
  }

  static Microcredit microcredit(
      final Boolean microcredit, final CreditOriginationFileIndexData index) {
    if (microcredit == null) {
      return new Microcredit(
          RequirementStatus.UNKNOWN, null, "MICROCREDIT_CLASSIFICATION_UNKNOWN", List.of());
    }
    if (!microcredit) {
      return new Microcredit(RequirementStatus.NOT_APPLICABLE, false, null, List.of());
    }
    final List<Item> items = new ArrayList<>();
    for (CreditFileDocument document : MICROCREDIT_EVIDENCE) {
      items.add(new Item(document, status(document, index)));
    }
    final RequirementStatus status;
    if (items.stream().allMatch(item -> item.status() == EntryStatus.INDEXED)) {
      status = RequirementStatus.COMPLETE;
    } else {
      status =
          items.stream().anyMatch(item -> item.status() == EntryStatus.UNKNOWN)
              ? RequirementStatus.UNKNOWN
              : RequirementStatus.INCOMPLETE;
    }
    return new Microcredit(
        status,
        true,
        status == RequirementStatus.UNKNOWN ? "FILE_INDEX_UNKNOWN" : null,
        List.copyOf(items));
  }

  private static EntryStatus status(
      final CreditFileDocument document, final CreditOriginationFileIndexData index) {
    if (index.entries() == null) {
      return EntryStatus.UNKNOWN;
    }
    return index.entries().stream()
        .filter(entry -> entry.document() == document)
        .map(CreditOriginationFileIndexData.Entry::status)
        .reduce((a, b) -> a == EntryStatus.INDEXED ? b : a)
        .orElse(EntryStatus.UNKNOWN);
  }

  /**
   * Only a loan closed with its obligations met proves termination: neither its maturity, a
   * write-off, a rescheduling nor a balance owed to the client does. The ten years are a minimum,
   * so an earlier date of the orchestrator is not used, and without knowing whether there is a
   * legal hold the period is never reported as ended.
   */
  static Retention retention(
      final LoanLifecycle loan, final RetentionEvidence evidence, final LocalDate businessDate) {
    final Boolean hold = evidence == null ? null : evidence.legalHold();
    final boolean onHold = Boolean.TRUE.equals(hold);
    final var holdReason = onHold ? evidence.extensionReason() : null;
    final String notStarted = notTerminated(loan);
    if (notStarted != null) {
      return new Retention(
          RetentionStatus.NOT_STARTED,
          notStarted,
          RETENTION_YEARS,
          null,
          null,
          null,
          hold,
          hold,
          holdReason,
          onHold
              ? DeletionBlock.LEGAL_HOLD
              : granted(loan) ? DeletionBlock.OBLIGATIONS_NOT_TERMINATED : null);
    }
    if (loan.closedOn() == null) {
      return new Retention(
          RetentionStatus.UNKNOWN,
          "TERMINATION_DATE_UNKNOWN",
          RETENTION_YEARS,
          null,
          null,
          null,
          hold,
          hold,
          holdReason,
          onHold ? DeletionBlock.LEGAL_HOLD : DeletionBlock.RETENTION_UNKNOWN);
    }
    final LocalDate minimum = loan.closedOn().plusYears(RETENTION_YEARS);
    final LocalDate calculated = evidence == null ? null : evidence.retainUntil();
    final boolean tooEarly = calculated != null && calculated.isBefore(minimum);
    final LocalDate retainUntil = calculated == null || tooEarly ? minimum : calculated;
    final boolean longer = retainUntil.isAfter(minimum);
    final boolean elapsed = businessDate.isAfter(retainUntil);
    final RetentionStatus status;
    final DeletionBlock block;
    String reason = tooEarly ? "RETAIN_UNTIL_BELOW_MINIMUM" : null;
    if (!elapsed || onHold) {
      status = RetentionStatus.ACTIVE;
      block = onHold ? DeletionBlock.LEGAL_HOLD : DeletionBlock.RETENTION_ACTIVE;
    } else if (hold == null) {
      status = RetentionStatus.UNKNOWN;
      reason = "LEGAL_HOLD_UNKNOWN";
      block = DeletionBlock.LEGAL_HOLD_UNKNOWN;
    } else {
      status = RetentionStatus.PERIOD_ENDED;
      block = null;
    }
    return new Retention(
        status,
        reason,
        RETENTION_YEARS,
        loan.closedOn(),
        TERMINATION_SOURCE,
        retainUntil,
        hold,
        onHold || longer ? Boolean.TRUE : hold,
        onHold || longer ? evidence.extensionReason() : null,
        block);
  }

  /** The ten years follow the obligations, so the file of a granted credit is kept before too. */
  private static boolean granted(final LoanLifecycle loan) {
    return loan != null && loan.disbursedOn() != null;
  }

  /** Why the obligations have not terminated, or null when Mifos X records that they have. */
  private static String notTerminated(final LoanLifecycle loan) {
    if (loan == null) {
      return "NO_LOAN";
    }
    if (loan.status().isClosedObligationsMet()) {
      return null;
    }
    if (loan.status().isRejected() || loan.status().isWithdrawnByClient()) {
      return "NO_CREDIT_GRANTED";
    }
    if (loan.status().isClosedWrittenOff()) {
      return "WRITTEN_OFF";
    }
    return loan.status().isOverpaid() ? "BALANCE_OWED_TO_CLIENT" : "OBLIGATIONS_OUTSTANDING";
  }
}
