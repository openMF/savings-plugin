/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Summary;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Retention;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;

/**
 * The regulatory state of the file of one credit (WEB-1841), without its index: opening that is
 * logged and has its own endpoint. fileKey is LOAN-{loanId}, or CRM-{applicationId} while there is
 * no loan. opportunityStatusOn is only set when the CRM timeline records it. crmStatus is
 * AVAILABLE, STALE, MISSING or UNAVAILABLE.
 */
public record CreditRegulatoryFileData(
    String fileKey,
    String applicationId,
    String applicationType,
    Long loanId,
    Long clientId,
    String loanAccountNo,
    String customerName,
    String customerProfile,
    String maskedIdHash,
    Long officeId,
    String officeName,
    Long productId,
    String productName,
    String opportunityStatus,
    OffsetDateTime opportunityStatusOn,
    CreditStatus creditStatus,
    String loanStatus,
    LocalDate disbursedOn,
    Summary fileIndex,
    CertificationSummary certification,
    Retention retention,
    CreditEvent creditEvent,
    String crmStatus) {

  public CreditRegulatoryFileData withCreditEvent(final CreditEvent event) {
    return new CreditRegulatoryFileData(
        fileKey,
        applicationId,
        applicationType,
        loanId,
        clientId,
        loanAccountNo,
        customerName,
        customerProfile,
        maskedIdHash,
        officeId,
        officeName,
        productId,
        productName,
        opportunityStatus,
        opportunityStatusOn,
        creditStatus,
        loanStatus,
        disbursedOn,
        fileIndex,
        certification,
        retention,
        event,
        crmStatus);
  }

  /**
   * WON is a won Opportunity that Mifos X has not disbursed; SETTLED needs a loan closed with its
   * obligations met. NOT_GRANTED is only listed under a legal hold.
   */
  public enum CreditStatus {
    IN_ORIGINATION,
    WON,
    ACTIVE,
    SETTLED,
    OVERPAID,
    WRITTEN_OFF,
    RESCHEDULED,
    NOT_GRANTED
  }

  /**
   * NOM-151 certificates of the documents in the index. status is MISSING when any document lacks
   * one, UNKNOWN when any other is not known, and the counts are null while there is no index.
   */
  public record CertificationSummary(
      CertificationStatus status,
      Integer certified,
      Integer missing,
      Integer notApplicable,
      Integer unknown) {}

  /**
   * The credit issued, renewed or restructured by one application, with its C-0441 result.
   * occurredOn is null until Mifos X records the credit.
   */
  public record CreditEvent(
      String applicationId,
      String type,
      LocalDate occurredOn,
      C0441Status status,
      Boolean applicable,
      Boolean dataComplete,
      String reason) {}
}
