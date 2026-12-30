/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexSummaryData;

/**
 * The v1.3 acquisition journey of one deposit account: Twenty CRM up to Won, Mifos X from then on.
 *
 * <p>A null value was not recorded or could not be verified; it never stands for zero. Times are
 * UTC instants, or calendar dates where the source records only a date. Amounts are exact decimals.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AcquisitionDashboardData(
    SourceStatus sourceStatus,
    String sourceObservedAt,
    String crmState,
    JourneyStatus status,
    AcquisitionStageCode currentStage,
    String applicationId,
    String maskedIdHash,
    String originatingCreditApplicationId,
    AccountData account,
    List<StageData> stages,
    List<RequirementData> requirements,
    List<TimelineEventData> timeline,
    OperationsData operations,
    FileIndexSummaryData fileIndexSummary,
    RetentionData retention) {

  /**
   * Whether Twenty CRM could be read, is current and has exactly one Opportunity of the account.
   */
  public enum SourceStatus {
    AVAILABLE,
    STALE,
    UNAVAILABLE,
    NOT_LINKED,
    AMBIGUOUS
  }

  public enum JourneyStatus {
    IN_PROGRESS,
    COMPLETED,
    LOST,
    UNKNOWN
  }

  /**
   * UNAVAILABLE means that the evidence is missing, not that the stage is pending. BLOCKED means
   * that the account was rejected, withdrawn or closed before the stage; CANCELLED, that the
   * Opportunity was lost before it.
   */
  public enum StageStatus {
    COMPLETED,
    CURRENT,
    ACTION_REQUIRED,
    PENDING,
    BLOCKED,
    CANCELLED,
    UNAVAILABLE
  }

  public enum Source {
    TWENTY_CRM,
    MIFOS_X,
    TWENTY_CRM_AND_MIFOS_X
  }

  public enum DepositType {
    SAVINGS,
    FIXED_DEPOSIT,
    RECURRING_DEPOSIT,
    CURRENT_DEPOSIT
  }

  public enum LegalForm {
    PERSON,
    ENTITY
  }

  /** The account as Mifos X records it now, whatever the state of the journey. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record AccountData(
      String accountNumber,
      String productName,
      DepositType depositType,
      String status,
      String activatedOn,
      String activatedBy,
      String branch,
      String assignedExecutive,
      LegalForm legalForm,
      String currencyCode,
      String balance,
      String availableBalance) {}

  /**
   * durationMinutes needs the time of both ends of the stage; when only their dates are known,
   * durationDays is given instead. aging is null for every stage that waits for nobody.
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record StageData(
      AcquisitionStageCode code,
      StageStatus status,
      Source source,
      String enteredAt,
      String completedAt,
      Long durationMinutes,
      Integer durationDays,
      String lastActionAt,
      String lastAction,
      EnrollmentAgingData aging,
      String responsibleOfficer,
      String responsibleDepartment,
      List<String> pendingRequirements,
      String actionRequiredReason,
      String sourceReference) {}

  /** The only documents of a deposit file, each with the stage that needs it. */
  public enum DocumentType {
    IDENTIFICATION(AcquisitionStageCode.COMPLIANCE),
    TAX_CERTIFICATE(AcquisitionStageCode.COMPLIANCE),
    PROOF_OF_ADDRESS(AcquisitionStageCode.COMPLIANCE),
    BANK_STATEMENTS(AcquisitionStageCode.COMPLIANCE),
    INTERNAL_CONTROL_APPROVAL(AcquisitionStageCode.APPROVAL),
    SIGNED_CONTRACT(AcquisitionStageCode.APPROVAL),
    ACCOUNT_RECORD(AcquisitionStageCode.ACTIVATION);

    private final AcquisitionStageCode stage;

    DocumentType(final AcquisitionStageCode stage) {
      this.stage = stage;
    }

    public AcquisitionStageCode stage() {
      return stage;
    }

    /** Null while it is not known, because the legal form of the customer is not recorded. */
    public Boolean requiredFor(final LegalForm legalForm) {
      if (this != BANK_STATEMENTS) {
        return true;
      }
      return legalForm == null ? null : legalForm == LegalForm.ENTITY;
    }
  }

  public enum RequirementStatus {
    VALIDATED,
    PENDING_VALIDATION,
    ACTION_REQUIRED,
    OPTIONAL,
    NOT_YET_REQUIRED,
    UNAVAILABLE
  }

  /** required is null while the legal form of the customer is not known. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record RequirementData(
      DocumentType document,
      Boolean required,
      RequirementStatus status,
      String validatedAt,
      String reason) {}

  public enum EventType {
    COMMERCIAL_REGISTRATION,
    OFFER_ACCEPTED,
    DATA_CAPTURED,
    DOCUMENTS_RECEIVED,
    VERIFICATION_STARTED,
    DOCUMENT_VALIDATED,
    ACTION_REQUIRED,
    FILE_VERIFIED,
    COMPLIANCE_REVIEW,
    HUMAN_REVIEW,
    PROPOSAL,
    APPROVAL,
    CONFIRMATION,
    WON,
    LOST,
    ACCOUNT_ACTIVATED,
    FIRST_DEPOSIT,
    WITHDRAWAL
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record TimelineEventData(
      String occurredAt,
      AcquisitionStageCode stage,
      EventType type,
      DocumentType document,
      String actor,
      String department,
      boolean humanDecision,
      String reason,
      Source source,
      Long transactionId,
      String amount) {}

  public enum TransactionType {
    DEPOSIT,
    WITHDRAWAL
  }

  public enum Channel {
    TELLER,
    ACCOUNT_TRANSFER
  }

  /**
   * One posted native transaction. transactionDate is its accounting date and recordedAt the moment
   * Mifos X recorded it. occurredAt is that moment or, for a transaction posted for another day,
   * only its date. channel is null unless a teller operation or an account transfer proves it.
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record TransactionData(
      Long transactionId,
      TransactionType type,
      String transactionDate,
      String recordedAt,
      String occurredAt,
      String amount,
      String runningBalance,
      Channel channel,
      String paymentType,
      String teller,
      String cashier,
      String branch) {}

  /** Posted deposits and withdrawals; recent holds the latest ones, newest first. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record OperationsData(
      String currencyCode,
      long depositCount,
      long withdrawalCount,
      String totalDeposits,
      String totalWithdrawals,
      TransactionData firstDeposit,
      TransactionData firstWithdrawal,
      List<TransactionData> recent,
      Integer daysFromOnboardingToFirstDeposit) {}

  /**
   * The retention period configured for deposit files. Both are null when none is configured: the
   * ten-year rule of the credit files does not apply to them.
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record RetentionData(Integer periodYears, String policyReference) {}
}
