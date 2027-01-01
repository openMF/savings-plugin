/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.AccessData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;

/**
 * Where each document of the file of one credit application resides, never the document. The counts
 * leave out optional documents and those of later stages. accessLog lists the latest queries of
 * this file made through Mifos and is null when there was no file to consult.
 */
public record CreditOriginationFileIndexData(
    Long creditApplicationId,
    String applicationId,
    FileIndexStatus status,
    Integer indexedCount,
    Integer requiredCount,
    Integer missingCount,
    List<Entry> entries,
    List<AccessData> accessLog,
    CreditOriginationSyncData crmSync) {

  public CreditOriginationFileIndexData withAccessLog(final List<AccessData> log) {
    return new CreditOriginationFileIndexData(
        creditApplicationId,
        applicationId,
        status,
        indexedCount,
        requiredCount,
        missingCount,
        entries,
        log,
        crmSync);
  }

  /**
   * stage is the first one that needs the document. certification is null while there is no
   * document to certify.
   */
  public record Entry(
      CreditFileDocument document,
      String stage,
      FileSystem system,
      String externalId,
      String custodian,
      EntryStatus status,
      Certification certification) {}

  /** MISSING is a document that needs a NOM-151 certificate and is known to have none. */
  public enum CertificationStatus {
    CERTIFIED,
    MISSING,
    NOT_APPLICABLE,
    UNKNOWN
  }

  /**
   * The NOM-151 certificate of one document, never inferred from its external ID. reason is a
   * stable code, set when the status needs one.
   */
  public record Certification(
      CertificationStatus status, String reason, String reference, OffsetDateTime certifiedOn) {}

  /**
   * What a board shows without opening the file. The counts and missingDocuments are null while the
   * status is UNKNOWN.
   */
  public record Summary(
      FileIndexStatus status,
      Integer indexedCount,
      Integer requiredCount,
      Integer missingCount,
      List<CreditFileDocument> missingDocuments) {}
}
