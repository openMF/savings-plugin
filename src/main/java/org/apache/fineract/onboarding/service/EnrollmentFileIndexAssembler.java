/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.util.List;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexSummaryData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.EntryData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Snapshot;

/** The completeness rules shared by the dashboard summary and the file index endpoint. */
final class EnrollmentFileIndexAssembler {

  static final EnrollmentFileIndexData UNKNOWN = unknown(null);

  private EnrollmentFileIndexAssembler() {}

  static FileIndexSummaryData summary(Snapshot snapshot) {
    final var index = assemble(snapshot);
    return new FileIndexSummaryData(
        index.status(), index.indexedCount(), index.requiredCount(), index.missingCount());
  }

  /** An index is COMPLETE only when the source listed the documents and the stage is known. */
  static EnrollmentFileIndexData assemble(Snapshot snapshot) {
    if (snapshot.fileIndex() == null) {
      return UNKNOWN;
    }
    // A lost Opportunity or an unmapped CRM state has no stage to compare the documents with.
    final Stage current = snapshot.state() == null ? null : snapshot.state().stage();
    final List<EntryData> entries =
        snapshot.fileIndex().stream().map(entry -> entry(entry, current)).toList();
    if (current == null || entries.isEmpty()) {
      return unknown(entries);
    }
    final var required =
        snapshot.fileIndex().stream().filter(entry -> requiredAt(entry, current)).toList();
    final int indexed =
        (int) required.stream().filter(EnrollmentFileIndexAssembler::indexed).count();
    final int missing = required.size() - indexed;
    return new EnrollmentFileIndexData(
        missing == 0 ? FileIndexStatus.COMPLETE : FileIndexStatus.MISSING_ITEMS,
        indexed,
        required.size(),
        missing,
        entries,
        null);
  }

  private static EntryData entry(FileIndexEntry entry, Stage current) {
    final EntryStatus status;
    if (indexed(entry)) {
      status = EntryStatus.INDEXED;
    } else if (current == null) {
      status = null;
    } else {
      status = requiredAt(entry, current) ? EntryStatus.MISSING : EntryStatus.NOT_YET_REQUIRED;
    }
    return new EntryData(
        entry.documentType(),
        entry.requiredFrom(),
        entry.system(),
        StringUtils.trimToNull(entry.externalId()),
        StringUtils.trimToNull(entry.custodian()),
        status);
  }

  private static boolean indexed(FileIndexEntry entry) {
    return entry.system() != null && StringUtils.isNoneBlank(entry.externalId(), entry.custodian());
  }

  /** Won is the last stage, so it needs every document. */
  private static boolean requiredAt(FileIndexEntry entry, Stage current) {
    return entry.requiredFrom() == null || entry.requiredFrom().compareTo(current) <= 0;
  }

  private static EnrollmentFileIndexData unknown(List<EntryData> entries) {
    return new EnrollmentFileIndexData(FileIndexStatus.UNKNOWN, null, null, null, entries, null);
  }
}
