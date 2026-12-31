/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;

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

  /**
   * Every credit Opportunity of the tenant whose file is kept, however old, in one call (WEB-1841):
   * won, granted, settled under retention, or under a legal hold in any status. An adapter that
   * cannot enumerate them keeps this default, so the panel reports the source as UNAVAILABLE
   * instead of a short list.
   */
  default List<Snapshot> findCreditFiles(TenantScope tenant) {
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
    HUMAN_REVIEW(CreditOriginationStageCode.CREDIT_ANALYSIS),
    CREDIT_BUREAU_AUTHORIZATION(CreditOriginationStageCode.PARAMETRIC_SCORE),
    AML_DECISION(CreditOriginationStageCode.CREDIT_ANALYSIS),
    ONBOARDING_APPROVAL(CreditOriginationStageCode.ONBOARDING),
    COMMITTEE_DECISION(CreditOriginationStageCode.APPROVAL);

    private final CreditOriginationStageCode stage;

    DecisionType(final CreditOriginationStageCode stage) {
      this.stage = stage;
    }

    CreditOriginationStageCode stage() {
      return stage;
    }
  }

  /**
   * One verified Opportunity. linkedClientId and linkedLoanId are the Fineract IDs the orchestrator
   * wrote back (null before they exist). officeId and productId are Fineract identifiers.
   * observedAt is the time through which the source was confirmed current. application is null when
   * the adapter does not publish the v1.4 values.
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
      List<HumanDecision> humanDecisions,
      ApplicationEvidence application) {

    public Snapshot {
      stages = stages == null ? Map.of() : Map.copyOf(stages);
      scoreComponents = scoreComponents == null ? Map.of() : Map.copyOf(scoreComponents);
      humanDecisions = humanDecisions == null ? List.of() : List.copyOf(humanDecisions);
      application = application == null ? ApplicationEvidence.UNKNOWN : application;
    }

    /** An Opportunity as published before v1.4. */
    public Snapshot(
        final TenantScope tenant,
        final String applicationId,
        final String idHash,
        final Long linkedClientId,
        final Long linkedLoanId,
        final ProductKind productKind,
        final Long officeId,
        final Long productId,
        final CreditCustomerProfile customerProfile,
        final String customerName,
        final String responsibleOfficer,
        final Instant observedAt,
        final PipelineStatus status,
        final Map<CreditOriginationStageCode, StageEvidence> stages,
        final Map<CreditOriginationScoreComponent, ComponentEvidence> scoreComponents,
        final OfferEvent depositOffer,
        final List<HumanDecision> humanDecisions) {
      this(
          tenant,
          applicationId,
          idHash,
          linkedClientId,
          linkedLoanId,
          productKind,
          officeId,
          productId,
          customerProfile,
          customerName,
          responsibleOfficer,
          observedAt,
          status,
          stages,
          scoreComponents,
          depositOffer,
          humanDecisions,
          null);
    }
  }

  /**
   * What v1.4 adds to an Opportunity. A null value was not published, and the board reports it as
   * unknown instead of assuming it. fileIndex is null when the file index was not published and
   * empty when it was and holds nothing.
   */
  record ApplicationEvidence(
      CreditApplicationType type,
      Instant submittedAt,
      CreditClass creditClass,
      Boolean microcredit,
      PreviousLoan previousLoan,
      BureauConsultation bureauConsultation,
      List<FileIndexEntry> fileIndex,
      RetentionEvidence retention,
      C0441Evidence c0441) {

    static final ApplicationEvidence UNKNOWN =
        new ApplicationEvidence(null, null, null, null, null, null, null, null, null);

    public ApplicationEvidence {
      fileIndex = fileIndex == null ? null : List.copyOf(fileIndex);
    }
  }

  /** The credit a renewal or restructuring continues; loanId is its Fineract loan, if any. */
  record PreviousLoan(Long loanId, String reference) {}

  /**
   * The latest Credit Bureau query known for the customer. applicationId is the application it was
   * made for. The CREDIT_BUREAU component must not be dated before the query it was scored from:
   * the score of a renewal ignores it otherwise.
   */
  record BureauConsultation(
      Instant consultedAt,
      String applicationId,
      String reference,
      String authorizedBy,
      Instant authorizedAt) {}

  /**
   * Where one document resides. A document counts as indexed only with system, externalId and
   * custodian. certificate is null when the source does not say whether the document has one.
   */
  record FileIndexEntry(
      CreditFileDocument document,
      FileSystem system,
      String externalId,
      String custodian,
      CertificateEvidence certificate) {

    /** An entry as published before WEB-1841. */
    public FileIndexEntry(
        final CreditFileDocument document,
        final FileSystem system,
        final String externalId,
        final String custodian) {
      this(document, system, externalId, custodian, null);
    }
  }

  /**
   * The NOM-151 preservation certificate of one document. CERTIFIED needs the reference of the
   * certificate; NOT_APPLICABLE is only for a document that the institution's policy exempts.
   */
  record CertificateEvidence(CertificateStatus status, String reference, Instant certifiedAt) {}

  enum CertificateStatus {
    CERTIFIED,
    NOT_CERTIFIED,
    NOT_APPLICABLE
  }

  /** retainUntil is the date the orchestrator calculated; legalHold is null if not known. */
  record RetentionEvidence(
      LocalDate retainUntil, Boolean legalHold, ExtensionReason extensionReason) {}

  /**
   * Only whether the C-0441 data of the credit is complete, never the data. eventDate is the date
   * the credit is issued, renewed or restructured; a restructuring needs it, because Mifos X keeps
   * the first disbursement of the loan.
   */
  record C0441Evidence(LocalDate eventDate, Boolean dataComplete) {}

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
      DecisionType type,
      String decision,
      String responsibleUser,
      Instant decidedAt,
      String reason) {

    public HumanDecision(
        final DecisionType type,
        final String decision,
        final String responsibleUser,
        final Instant decidedAt) {
      this(type, decision, responsibleUser, decidedAt, null);
    }
  }

  class UnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;
  }
}
