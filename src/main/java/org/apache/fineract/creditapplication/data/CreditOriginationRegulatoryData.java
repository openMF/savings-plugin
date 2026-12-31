/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;

/**
 * Regulatory rules of one credit application. blocks names the step an unmet rule holds back
 * (PROPOSAL or WON) and is null otherwise; the orchestrator enforces it and Mifos only reports it.
 * reason is a stable code. Only updatedBureau is set on boards other than the individual one.
 */
public record CreditOriginationRegulatoryData(
    UpdatedBureau updatedBureau, C0441 c0441, Microcredit microcredit, Retention retention) {

  public static final String BLOCKS_PROPOSAL = "PROPOSAL";
  public static final String BLOCKS_WON = "WON";

  public enum UpdatedBureauStatus {
    NOT_APPLICABLE,
    SATISFIED,
    MISSING_CONSULTATION,
    MISSING_AUTHORIZATION,
    UNKNOWN
  }

  /**
   * The Credit Bureau query a renewal or restructuring needs after its submission. consultedOn is
   * the latest known query, also when it does not satisfy the rule.
   */
  public record UpdatedBureau(
      UpdatedBureauStatus status,
      String reason,
      OffsetDateTime applicationSubmittedOn,
      OffsetDateTime consultedOn,
      String consultationReference,
      String authorizedBy,
      OffsetDateTime authorizedOn,
      String responsibleOfficer,
      String blocks) {}

  /**
   * C-0441 data of commercial credit to legal entities issued, renewed or restructured from
   * effectiveFrom. dataComplete is all that is exposed of that data. It never affects the score.
   */
  public record C0441(
      C0441Status status,
      Boolean applicable,
      Boolean dataComplete,
      String reason,
      LocalDate effectiveFrom,
      LocalDate eventDate,
      String blocks) {}

  /** Evidence that a microcredit needs, from the file index of the application. */
  public record Microcredit(
      RequirementStatus status, Boolean applicable, String reason, List<Item> items) {}

  public enum RequirementStatus {
    COMPLETE,
    INCOMPLETE,
    NOT_APPLICABLE,
    UNKNOWN
  }

  public record Item(CreditFileDocument document, EntryStatus status) {}

  public enum RetentionStatus {
    NOT_STARTED,
    ACTIVE,
    PERIOD_ENDED,
    UNKNOWN
  }

  /**
   * Ten calendar years from the termination of the obligations recorded in Mifos X. retainUntil is
   * never earlier than that; a later date or an active legal hold extends it. PERIOD_ENDED only
   * informs: nothing is deleted. deletionBlock is why Mifos X refuses to delete the documents of
   * the credit, and null when it does not.
   */
  public record Retention(
      RetentionStatus status,
      String reason,
      int periodYears,
      LocalDate terminatedOn,
      String terminationSource,
      LocalDate retainUntil,
      Boolean legalHold,
      Boolean extended,
      ExtensionReason extensionReason,
      DeletionBlock deletionBlock) {}

  /** LEGAL_HOLD_UNKNOWN is a hold that its source could not confirm or rule out. */
  public enum DeletionBlock {
    LEGAL_HOLD,
    LEGAL_HOLD_UNKNOWN,
    RETENTION_ACTIVE,
    RETENTION_UNKNOWN,
    OBLIGATIONS_NOT_TERMINATED
  }
}
