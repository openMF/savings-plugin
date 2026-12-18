/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;

/**
 * Internal read boundary for the approved, authenticated and tenant-scoped Twenty CRM credit
 * origination projection, following the enrollment projection contract of WEB-1667. Mifos ships no
 * implementation: the orchestrator's adapter supplies one, and without it every board and dashboard
 * reports the CRM source as UNAVAILABLE and keeps working from Fineract evidence alone.
 *
 * <p>Implementations correlate a Twenty Opportunity with Mifos only through its Application ID and
 * the client's idHash, never by assuming an Application ID is a Fineract loan ID. They return only
 * approved dashboard values: no CURP, natural-person RFC, date of birth, documents, bank statements
 * or other raw provider payloads. They translate upstream outages to UnavailableException and never
 * move a stage; transitions belong to the orchestrator.
 */
public interface CreditOriginationProjectionReader {

  /** The CRM Opportunity with this Application ID in the tenant, if correlated. */
  Optional<Snapshot> findByApplicationId(TenantScope tenant, String applicationId);

  /** The CRM Opportunity written back with this Fineract client and loan, if any. */
  Optional<Snapshot> findByLoan(TenantScope tenant, Long clientId, Long loanId);

  /** Every open or recently closed credit Opportunity of the tenant, in one call. */
  List<Snapshot> findCreditPipeline(TenantScope tenant);

  /**
   * Every open deposit and investment Opportunity of the tenant still in registration or
   * verification, in one call (WEB-1671 financial panel). Credit Opportunities stay in {@link
   * #findCreditPipeline}. An adapter that cannot enumerate them keeps this default, so the panel
   * reports the deposit and investment prospect source as UNAVAILABLE instead of an empty list.
   */
  default List<Snapshot> findProspectPipeline(TenantScope tenant) {
    throw new UnavailableException();
  }

  record TenantScope(String tenantIdentifier) {}

  enum ProductKind {
    CREDIT,
    DEPOSIT,
    INVESTMENT
  }

  /**
   * Twenty CRM status mapped to its origination stage. VERIFIED completes compliance and WON hands
   * the application to Fineract for disbursement; LOST ends it at its last open stage.
   */
  enum PipelineStatus {
    NEW(CreditOriginationStageCode.ONBOARDING, false),
    DATA_CAPTURED(CreditOriginationStageCode.ONBOARDING, false),
    IDENTIFICATION_AND_TAX_DOCUMENTS(CreditOriginationStageCode.ONBOARDING, false),
    UNDER_VERIFICATION(CreditOriginationStageCode.COMPLIANCE, false),
    VERIFIED(CreditOriginationStageCode.COMPLIANCE, true),
    BUREAU_CONSULTED(CreditOriginationStageCode.PARAMETRIC_SCORE, false),
    SCORE_EVALUATION(CreditOriginationStageCode.PARAMETRIC_SCORE, false),
    ACTION_REQUIRED(CreditOriginationStageCode.FILE_INTEGRATION, false),
    HUMAN_REVIEW(CreditOriginationStageCode.CREDIT_ANALYSIS, false),
    COMPLIANCE_REVIEW(CreditOriginationStageCode.CREDIT_ANALYSIS, false),
    COMMITTEE_DECISION(CreditOriginationStageCode.APPROVAL, false),
    PROPOSAL(CreditOriginationStageCode.LEGAL_INSTRUMENTATION, false),
    CONFIRMATION(CreditOriginationStageCode.LEGAL_INSTRUMENTATION, false),
    WON(CreditOriginationStageCode.DISBURSEMENT, false),
    LOST(null, false),
    UNKNOWN(null, false);

    private final CreditOriginationStageCode stage;
    private final boolean completesStage;

    PipelineStatus(final CreditOriginationStageCode stage, final boolean completesStage) {
      this.stage = stage;
      this.completesStage = completesStage;
    }

    CreditOriginationStageCode stage() {
      return stage;
    }

    boolean completesStage() {
      return completesStage;
    }
  }

  enum DecisionType {
    HUMAN_REVIEW,
    CREDIT_BUREAU_AUTHORIZATION,
    AML_DECISION,
    ONBOARDING_APPROVAL,
    COMMITTEE_DECISION
  }

  /**
   * One verified Opportunity. linkedClientId and linkedLoanId are the Fineract IDs the orchestrator
   * wrote back (null before they exist). officeId and productId are Fineract identifiers.
   * observedAt is the time through which the source was confirmed current.
   */
  record Snapshot(
      TenantScope tenant,
      String applicationId,
      String idHash,
      Long linkedClientId,
      Long linkedLoanId,
      ProductKind productKind,
      Long officeId,
      Long productId,
      CreditCustomerProfile customerProfile,
      String customerName,
      String responsibleOfficer,
      Instant observedAt,
      PipelineStatus status,
      Map<CreditOriginationStageCode, StageEvidence> stages,
      Map<CreditOriginationScoreComponent, ComponentEvidence> scoreComponents,
      OfferEvent depositOffer,
      List<HumanDecision> humanDecisions) {

    public Snapshot {
      stages = stages == null ? Map.of() : Map.copyOf(stages);
      scoreComponents = scoreComponents == null ? Map.of() : Map.copyOf(scoreComponents);
      humanDecisions = humanDecisions == null ? List.of() : List.copyOf(humanDecisions);
    }
  }

  /** Times come from explicit timeline events of this stage. */
  record StageEvidence(
      Instant enteredAt,
      Instant completedAt,
      Instant lastActionAt,
      String lastAction,
      String responsibleOfficer) {}

  /** Component evidence with the measurement its scoring rule needs; see the event command. */
  record ComponentEvidence(
      String status,
      Instant occurredAt,
      String sourceReference,
      BigDecimal measuredValue,
      String resultCode,
      BigDecimal paymentAmount,
      BigDecimal incomeAmount,
      BigDecimal commitmentsAmount,
      Integer reportedPoints,
      String reason) {}

  /** The deposit or investment offer logged when progression paused on payment capacity. */
  record OfferEvent(
      Instant occurredAt, String offerType, String reference, String responsibleUser) {}

  record HumanDecision(
      DecisionType type, String decision, String responsibleUser, Instant decidedAt) {}

  class UnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;
  }
}
