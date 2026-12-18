/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;

/**
 * One pending item of the financial panel: a prospect in registration or verification, a credit
 * application in origination or a disbursed loan under collection. Exactly one task exists per
 * verified identity: taskKey is LOAN-{loanId} for a Fineract loan (enriched with its written-back
 * CRM Opportunity), CRM-{applicationId} for a Twenty CRM Opportunity without a Fineract loan, and
 * REGISTRATION-{prospectId} for a Mifos prospect registration that no application already covers.
 *
 * <p>Only approved display values are returned: never CURP, natural-person RFC, birth dates,
 * documents or bank statements. score is the WEB-1669 parametric score and is only present for
 * credit applications; collection is only present in the COLLECTIONS section.
 */
public record FinancialPanelTaskData(
    String taskKey,
    String section,
    String applicationId,
    References references,
    String customerName,
    Product product,
    Stage stage,
    Long officeId,
    String officeName,
    Responsible responsible,
    PendingTask pendingTask,
    List<PendingTask> pendingRequirements,
    LastAction lastAction,
    Aging aging,
    CreditCommercialPortfolioData.Score score,
    Collection collection,
    RecordReference record,
    Sync sync) {

  /** Verified Mifos references only; never inferred from names or unrelated identifiers. */
  public record References(
      Long prospectId,
      String prospectExternalRef,
      Long clientId,
      Long loanId,
      String loanAccountNo) {}

  /** productType is CREDIT, DEPOSIT or INVESTMENT; null when the source records no product. */
  public record Product(Long productId, String productName, String productType) {}

  /**
   * code is the section stage: a prospect category (NEW, DOCUMENTATION_IN_PROGRESS,
   * KYC_VERIFICATION, ACTION_REQUIRED, HUMAN_REVIEW, VERIFIED or UNMAPPED), a WEB-1670 credit stage
   * (PARAMETRIC_SCORE, FILE_INTEGRATION, CREDIT_ANALYSIS, APPROVAL, LEGAL_INSTRUMENTATION or
   * DISBURSEMENT) or a collection status (IN_ARREARS or CURRENT). sourceStage and status are the
   * recorded source values; crmStatus is the Twenty CRM pipeline status, when correlated.
   */
  public record Stage(
      String code, String sourceStage, String status, String crmStatus, String displayName) {}

  /**
   * The responsible person or department as recorded: a Fineract staff member (loan officer or the
   * client's staff), the assigned Mifos user of a registration or the CRM responsible officer.
   */
  public record Responsible(
      String name, Long staffId, Long userId, String department, String source) {}

  /** A recorded pending task or requirement and the source that recorded it. */
  public record PendingTask(
      String code, String description, String status, String source, OffsetDateTime recordedOn) {}

  /**
   * The most recent recorded relevant action. responsibleType is USER, CRM_USER or SYSTEM.
   * timestampPrecision is INSTANT, or DATE for Fineract lifecycle dates recorded without a time.
   */
  public record LastAction(
      String type,
      String description,
      OffsetDateTime occurredOn,
      String timestampPrecision,
      String responsible,
      String responsibleType,
      String source,
      String sourceReference) {}

  /**
   * Calendar days from the UTC date of the last recorded action to the tenant business date.
   * trafficLight is NONE (0 days, neutral), YELLOW (1-5), ORANGE (6-10), RED (more than 10),
   * UNKNOWN (no or invalid evidence; see unknownReason) or NOT_APPLICABLE (a collection loan with
   * no pending collection activity). The business-hour SLA is not defined and is never applied.
   */
  public record Aging(
      Long daysSinceLastAction,
      String trafficLight,
      String basis,
      String unit,
      String unknownReason) {}

  /**
   * Fineract collection state of a disbursed loan. status is IN_ARREARS (Fineract arrears aging
   * records an overdue date) or CURRENT. delinquencyClassification is the open Fineract delinquency
   * range; delinquencyPaused is true while a recorded PAUSE delinquency action covers the business
   * date.
   */
  public record Collection(
      String status,
      String delinquencyClassification,
      LocalDate classifiedOn,
      LocalDate overdueSince,
      BigDecimal overdueAmount,
      String currencyCode,
      boolean delinquencyPaused,
      LocalDate disbursedOn) {}

  /**
   * Authorized route to the task's record: CREDIT_APPLICATION or CRM_PROSPECT origination board,
   * LOAN (Fineract loan) or PROSPECT_REGISTRATION; historyPath is the audit timeline route.
   */
  public record RecordReference(String type, String key, String path, String historyPath) {}

  /**
   * Freshness of the task's authoritative source, distinct from customer inactivity. status is
   * AVAILABLE (CRM snapshot observed within one minute), MISSING, STALE, UNAVAILABLE or LIVE (read
   * from Mifos X in this request).
   */
  public record Sync(String source, String status, OffsetDateTime observedAt) {}
}
