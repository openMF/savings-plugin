/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;

/**
 * Where each document of an enrollment file resides, never the document. The counts cover only the
 * documents needed at the current stage. accessLog is null when no file could be consulted.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record EnrollmentFileIndexData(
    FileIndexStatus status,
    Integer indexedCount,
    Integer requiredCount,
    Integer missingCount,
    List<EntryData> entries,
    List<AccessData> accessLog) {

  public EnrollmentFileIndexData withAccessLog(List<AccessData> log) {
    return new EnrollmentFileIndexData(
        status, indexedCount, requiredCount, missingCount, entries, log);
  }

  public enum FileSystem {
    DIDIT,
    SYNTAGE,
    CREDIT_BUREAU,
    MIFIEL,
    MIFOS_X,
    REPOSITORY
  }

  public enum EntryStatus {
    INDEXED,
    MISSING,
    NOT_YET_REQUIRED
  }

  /** status is null when it is not known whether the document is needed yet. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record EntryData(
      String documentType,
      Stage stage,
      FileSystem system,
      String externalId,
      String custodian,
      EntryStatus status) {}

  public enum FileResource {
    FILE_INDEX
  }

  /** Who a file is consulted for, as declared when it was opened; never derived from a role. */
  public enum ConsultationCategory {
    CNBV,
    INTERNAL_AUDIT,
    AUTHORIZED_PERSONNEL
  }

  /**
   * One query of the file made through Mifos; other systems keep their own logs. category, reason
   * and requestReference are null when they were not declared, as in every row before WEB-1841.
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record AccessData(
      String accessedAt,
      String user,
      String role,
      FileResource resource,
      ConsultationCategory category,
      String reason,
      String requestReference) {

    public AccessData(String accessedAt, String user, String role, FileResource resource) {
      this(accessedAt, user, role, resource, null, null, null);
    }
  }
}
