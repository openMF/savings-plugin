/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Retention;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CertificationSummary;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditEvent;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFile;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.CertificationTotals;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.Completeness;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.RetentionTotals;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Count;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;

/**
 * Counts the regulatory result that each file already carries; it evaluates no rule. A count that
 * depends on evidence nobody reported is null, because zero would claim that it was checked.
 */
final class RegulatoryFileCounter {

  private final RegulatoryQuarter quarter;
  private final Map<CreditStatus, Long> byStatus = new EnumMap<>(CreditStatus.class);

  private long files;
  private long complete;
  private long incomplete;
  private long missingItems;
  private long unknownIndex;

  private final Map<RetentionStatus, Long> retention = new EnumMap<>(RetentionStatus.class);
  private long onHold;
  private long noHold;
  private long extended;

  private long certified;
  private long withoutCertificate;
  private long exempt;
  private long unknownCertificate;
  private long filesWithoutIndex;

  private long applicable;
  private long dataComplete;
  private long dataIncomplete;
  private long applicabilityUnknown;
  private long eventDateUnknown;

  RegulatoryFileCounter(final RegulatoryQuarter quarter) {
    this.quarter = quarter;
  }

  void accept(final CreditFile file) {
    final CreditRegulatoryFileData data = file.data();
    files++;
    byStatus.merge(data.creditStatus(), 1L, Long::sum);
    switch (data.fileIndex().status()) {
      case COMPLETE -> complete++;
      case MISSING_ITEMS -> {
        incomplete++;
        missingItems += data.fileIndex().missingCount();
      }
      case UNKNOWN -> unknownIndex++;
    }
    count(data.retention());
    count(data.certification());
    file.creditEvents().forEach(event -> count(event, data.disbursedOn()));
  }

  private void count(final Retention item) {
    retention.merge(item.status(), 1L, Long::sum);
    if (Boolean.TRUE.equals(item.legalHold())) {
      onHold++;
    } else if (Boolean.FALSE.equals(item.legalHold())) {
      noHold++;
    }
    if (Boolean.TRUE.equals(item.extended())) {
      extended++;
    }
  }

  private void count(final CertificationSummary item) {
    if (item.certified() == null) {
      filesWithoutIndex++;
      return;
    }
    certified += item.certified();
    withoutCertificate += item.missing();
    exempt += item.notApplicable();
    unknownCertificate += item.unknown();
  }

  private void count(final CreditEvent event, final LocalDate disbursedOn) {
    if (event.occurredOn() == null) {
      // An application without a credit has no event; a credit whose date is unknown does.
      if (disbursedOn != null && !Boolean.FALSE.equals(event.applicable())) {
        eventDateUnknown++;
      }
      return;
    }
    if (!quarter.contains(event.occurredOn())) {
      return;
    }
    if (event.applicable() == null) {
      applicabilityUnknown++;
    } else if (event.applicable()) {
      applicable++;
      if (event.status() == C0441Status.COMPLETE) {
        dataComplete++;
      } else if (event.status() == C0441Status.INCOMPLETE) {
        dataIncomplete++;
      }
    }
  }

  long files() {
    return files;
  }

  List<Count> byCreditStatus() {
    final List<Count> counts = new ArrayList<>();
    for (CreditStatus status : CreditStatus.values()) {
      counts.add(new Count(status.name(), byStatus.getOrDefault(status, 0L)));
    }
    return List.copyOf(counts);
  }

  Completeness completeness() {
    final boolean known = reported(complete + incomplete, unknownIndex);
    return new Completeness(
        files,
        known ? complete : null,
        known ? incomplete : null,
        known ? missingItems : null,
        unknownIndex);
  }

  RetentionTotals retention() {
    final long holdUnknown = files - onHold - noHold;
    final boolean holdKnown = reported(onHold + noHold, holdUnknown);
    return new RetentionTotals(
        total(RetentionStatus.ACTIVE),
        // The end of a period is only known together with the absence of a hold.
        holdKnown ? total(RetentionStatus.PERIOD_ENDED) : null,
        total(RetentionStatus.NOT_STARTED),
        total(RetentionStatus.UNKNOWN),
        holdKnown ? onHold : null,
        holdKnown ? extended : null,
        holdUnknown);
  }

  private long total(final RetentionStatus status) {
    return retention.getOrDefault(status, 0L);
  }

  CertificationTotals certification() {
    final boolean indexed = reported(files - filesWithoutIndex, filesWithoutIndex);
    final boolean known = indexed && reported(certified + withoutCertificate, unknownCertificate);
    return new CertificationTotals(
        known ? certified : null,
        known ? withoutCertificate : null,
        indexed ? exempt : null,
        indexed ? unknownCertificate : null,
        filesWithoutIndex);
  }

  C0441Totals c0441() {
    final long unknown = applicable - dataComplete - dataIncomplete;
    final boolean known = reported(dataComplete + dataIncomplete, unknown + applicabilityUnknown);
    return new C0441Totals(
        applicable,
        known ? dataComplete : null,
        known ? dataIncomplete : null,
        unknown,
        applicabilityUnknown,
        eventDateUnknown);
  }

  /** Whether any file has the evidence, or there is nothing to have evidence of. */
  private static boolean reported(final long known, final long unknown) {
    return known > 0 || unknown == 0;
  }

  record C0441Totals(
      long applicable,
      Long complete,
      Long incomplete,
      long dataUnknown,
      long applicabilityUnknown,
      long eventDateUnknown) {}
}
