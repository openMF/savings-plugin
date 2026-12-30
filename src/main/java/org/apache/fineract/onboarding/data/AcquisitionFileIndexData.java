/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.AccessData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;

/**
 * Where each document of the Opportunity of one deposit account resides, never the document. The
 * counts leave out optional documents and those of later stages. accessLog is null when no file
 * could be consulted.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AcquisitionFileIndexData(
    String applicationId,
    FileIndexStatus status,
    Integer indexedCount,
    Integer requiredCount,
    Integer missingCount,
    List<EntryData> entries,
    List<AccessData> accessLog) {

  public AcquisitionFileIndexData withAccessLog(final List<AccessData> log) {
    return new AcquisitionFileIndexData(
        applicationId, status, indexedCount, requiredCount, missingCount, entries, log);
  }

  public enum EntryStatus {
    INDEXED,
    MISSING,
    NOT_YET_REQUIRED,
    OPTIONAL,
    UNKNOWN
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record EntryData(
      DocumentType document,
      AcquisitionStageCode stage,
      FileSystem system,
      String externalId,
      String custodian,
      EntryStatus status) {}
}
