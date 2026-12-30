/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryData;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexSummaryData;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;

/** The completeness rules shared by the dashboard summary and the file index endpoint. */
final class AcquisitionFileIndexAssembler {

  static final AcquisitionFileIndexData UNKNOWN =
      new AcquisitionFileIndexData(null, FileIndexStatus.UNKNOWN, null, null, null, null, null);

  private AcquisitionFileIndexAssembler() {}

  static FileIndexSummaryData summary(final Snapshot snapshot, final LegalForm legalForm) {
    final var index = assemble(snapshot, legalForm);
    return new FileIndexSummaryData(
        index.status(), index.indexedCount(), index.requiredCount(), index.missingCount());
  }

  /** A document of the deposit file that the source left out is listed as well, as not indexed. */
  static AcquisitionFileIndexData assemble(final Snapshot snapshot, final LegalForm legalForm) {
    if (snapshot.fileIndex() == null) {
      return new AcquisitionFileIndexData(
          snapshot.applicationId(), FileIndexStatus.UNKNOWN, null, null, null, null, null);
    }
    // A lost Opportunity or an unmapped CRM state has no stage to compare the documents with.
    final AcquisitionStageCode current = snapshot.state() == null ? null : snapshot.state().stage();
    final List<EntryData> entries =
        Arrays.stream(DocumentType.values())
            .flatMap(document -> entries(document, snapshot.fileIndex()))
            .map(entry -> entryData(entry, current, legalForm))
            .toList();
    if (current == null) {
      return new AcquisitionFileIndexData(
          snapshot.applicationId(), FileIndexStatus.UNKNOWN, null, null, null, entries, null);
    }

    final List<EntryStatus> applicable =
        entries.stream()
            .filter(entry -> entry.stage().compareTo(current) <= 0)
            .filter(entry -> !Boolean.FALSE.equals(entry.document().requiredFor(legalForm)))
            .map(EntryData::status)
            .toList();
    final int indexed = count(applicable, EntryStatus.INDEXED);
    final int missing = count(applicable, EntryStatus.MISSING);
    final FileIndexStatus status;
    if (missing > 0) {
      status = FileIndexStatus.MISSING_ITEMS;
    } else {
      status = indexed == applicable.size() ? FileIndexStatus.COMPLETE : FileIndexStatus.UNKNOWN;
    }
    return new AcquisitionFileIndexData(
        snapshot.applicationId(), status, indexed, applicable.size(), missing, entries, null);
  }

  private static int count(final List<EntryStatus> statuses, final EntryStatus status) {
    return Math.toIntExact(statuses.stream().filter(status::equals).count());
  }

  private static Stream<FileIndexEntry> entries(
      final DocumentType document, final List<FileIndexEntry> index) {
    final List<FileIndexEntry> supplied =
        index.stream().filter(entry -> document == entry.document()).toList();
    return supplied.isEmpty()
        ? Stream.of(new FileIndexEntry(document, null, null, null))
        : supplied.stream();
  }

  private static EntryData entryData(
      final FileIndexEntry entry, final AcquisitionStageCode current, final LegalForm legalForm) {
    final DocumentType document = entry.document();
    final Boolean required = document.requiredFor(legalForm);
    final EntryStatus status;
    if (entry.system() != null && StringUtils.isNoneBlank(entry.externalId(), entry.custodian())) {
      status = EntryStatus.INDEXED;
    } else if (Boolean.FALSE.equals(required)) {
      status = EntryStatus.OPTIONAL;
    } else if (current != null && document.stage().compareTo(current) > 0) {
      status = EntryStatus.NOT_YET_REQUIRED;
    } else {
      status = current == null || required == null ? EntryStatus.UNKNOWN : EntryStatus.MISSING;
    }
    return new EntryData(
        document,
        document.stage(),
        entry.system(),
        PersonalIdentifiers.mask(StringUtils.trimToNull(entry.externalId())),
        StringUtils.trimToNull(entry.custodian()),
        status);
  }
}
