/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.infrastructure.core.service.Page;

/**
 * Commercial portfolio: the eight-stage, application-level view of credit origination. The
 * portfolio is every credit application still in origination (current stage inside the eight stages
 * and not cancelled, lost, rejected or withdrawn) plus every application whose Fineract
 * disbursement falls inside the reporting period. Recovery/collections is not part of it.
 *
 * <p>Every filter applies to the metrics, the stage funnel and the application page alike, and
 * every metric covers the whole authorized, filtered population, never one page. Values without an
 * approved definition (the business-hour SLA) stay null with availability UNDEFINED.
 */
public record CreditCommercialPortfolioData(
    LocalDate businessDate,
    ReportingPeriod period,
    AppliedFilters filters,
    String agingUnit,
    int inactiveThresholdDays,
    Metrics metrics,
    RegulatorySummary regulatory,
    List<StageMetrics> stages,
    Page<Application> applications,
    CreditOriginationSyncData crmSync) {

  /** Inclusive Fineract disbursement-date window of the completed (disbursed) cohort. */
  public record ReportingPeriod(LocalDate from, LocalDate to) {}

  /** The validated filters and ordering the response was computed with. */
  public record AppliedFilters(
      String q,
      Long officeId,
      Long executiveId,
      Long productId,
      String customerProfile,
      String stage,
      String aging,
      String orderBy,
      String sortOrder) {}

  /**
   * totalApplications = inOrigination + disbursedInPeriod. inactiveOverThreshold counts
   * applications in origination with more than ten days since their last recorded action (red).
   */
  public record Metrics(
      long totalApplications,
      long inOrigination,
      long disbursedInPeriod,
      long inactiveOverThreshold,
      AgingDistribution aging,
      TenDayRule tenDayRule,
      CycleTime cycleTime,
      Rate actionRequired,
      ScoreDistribution scoreDistribution,
      long pausedForPaymentCapacity,
      BigDecimal businessHourSlaCompliance,
      String businessHourSlaAvailability) {}

  /** Applications in origination by traffic light; NONE means an action today. */
  public record AgingDistribution(long none, long yellow, long orange, long red, long unknown) {}

  /**
   * withinThreshold of the measured applications in origination had an action in the last ten
   * calendar days. Applications without action evidence are not measured.
   */
  public record TenDayRule(
      int thresholdDays, long withinThreshold, long measured, BigDecimal compliancePercent) {}

  /**
   * Calendar days from the onboarding entry to the Fineract disbursement date, over the
   * applications disbursed in the period whose onboarding entry is recorded.
   */
  public record CycleTime(
      String basis,
      String unit,
      BigDecimal medianDays,
      BigDecimal averageDays,
      long measured,
      long unmeasured) {}

  /** percent = numerator / denominator * 100, null when the denominator is zero. */
  public record Rate(String definition, long numerator, long denominator, BigDecimal percent) {}

  /** Portfolio applications by finalized parametric-score outcome. */
  public record ScoreDistribution(
      long preApproved, long humanReview, long rejected, long notScored) {}

  /**
   * Regulatory follow-up of the same population as the metrics. A value that no source publishes
   * counts as unknown, never as complete, missing or not applicable.
   */
  public record RegulatorySummary(
      FileIndexTotals fileIndex, UpdatedBureauTotals updatedBureau, C0441Totals c0441) {}

  /**
   * total = complete + missingItems + unknown. missingDocuments adds up the documents that the
   * missingItems applications still lack at their stage.
   */
  public record FileIndexTotals(
      long total, long complete, long missingItems, long unknown, long missingDocuments) {}

  /**
   * total = renewals + restructurings = satisfied + missingConsultation + missingAuthorization +
   * unknown. blockedBeforeProposal is the part of total that the rule holds back now. typeUnknown
   * counts the applications left out of total because no source reports what they are.
   */
  public record UpdatedBureauTotals(
      long total,
      long renewals,
      long restructurings,
      long satisfied,
      long missingConsultation,
      long missingAuthorization,
      long unknown,
      long blockedBeforeProposal,
      long typeUnknown) {}

  /**
   * legalEntities = applicable + beforeEffectiveDate + otherCreditClass + applicabilityUnknown, and
   * applicable = complete + incomplete + dataUnknown. profileUnknown counts the applications left
   * out of legalEntities because no source reports the customer profile.
   */
  public record C0441Totals(
      LocalDate effectiveFrom,
      long legalEntities,
      long applicable,
      long complete,
      long incomplete,
      long dataUnknown,
      long beforeEffectiveDate,
      long otherCreditClass,
      long applicabilityUnknown,
      long profileUnknown) {}

  /**
   * One of the eight stages. applications are in origination at this stage; completed counts the
   * applications disbursed in the period (DISBURSEMENT only). blocked is the part of applications
   * that an unmet regulatory rule keeps from Proposal or Won, whatever its aging. reached counts
   * applications at this stage or beyond, and conversion is reached over the previous stage's
   * reached.
   */
  public record StageMetrics(
      String code,
      int order,
      String displayName,
      String responsibleDepartment,
      List<String> sourceStatuses,
      long applications,
      long completed,
      long yellow,
      long orange,
      long red,
      long unknownAging,
      long blocked,
      long reached,
      Rate conversion) {}

  /**
   * One credit application. applicationId is the Twenty CRM Application ID (null for a Fineract
   * application without a verified CRM correlation); references.loanId is null until the
   * orchestrator writes the Fineract loan back. Stage, score, aging, application, regulatory and
   * fileIndexSummary come from the same assembly as the individual origination board.
   *
   * <p>The idHash is only exposed masked, in application. regulatory leaves out who authorized the
   * Bureau query and its reference, and the microcredit evidence; those and the documents of the
   * file index belong to the individual board and its audited file index.
   */
  public record Application(
      String applicationId,
      References references,
      BoardReference board,
      String customerName,
      Long productId,
      String productName,
      String customerProfile,
      Long officeId,
      String officeName,
      Executive executive,
      String crmResponsibleOfficer,
      String currentStage,
      int currentStageOrder,
      String stageStatus,
      String crmStatus,
      String responsibleDepartment,
      String responsibleUser,
      Progress progress,
      Score score,
      Aging aging,
      List<PendingItem> pendingItems,
      CreditOriginationApplicationData application,
      CreditOriginationRegulatoryData regulatory,
      CreditOriginationFileIndexData.Summary fileIndexSummary,
      ApplicationSync crmSync) {}

  /** Verified Mifos references only; never inferred from names or unrelated identifiers. */
  public record References(Long prospectId, Long clientId, Long loanId, String loanAccountNo) {}

  /** The individual origination board of this application: CREDIT_APPLICATION or CRM_PROSPECT. */
  public record BoardReference(String type, String key, String path) {}

  /** A Fineract staff assignment: the loan officer, else the client's assigned staff. */
  public record Executive(Long staffId, String name, String source) {}

  public record Progress(int completedStages, int totalStages, List<StageState> stages) {}

  public record StageState(String code, int order, String status) {}

  /** The WEB-1669 parametric score, never recalculated here. */
  public record Score(
      String state,
      Integer finalScore,
      String outcome,
      String projectedOutcome,
      Integer accumulatedPoints,
      boolean progressionPaused,
      String pauseReason,
      CreditOriginationOfferEventData depositOfferEvent) {}

  /**
   * Aging from the last recorded timeline action. trafficLight is NONE, YELLOW (1-5 days), ORANGE
   * (6-10), RED (more than 10), UNKNOWN or NOT_APPLICABLE (disbursed). daysInOrigination runs from
   * the onboarding entry to the business date, or to the disbursement date once disbursed.
   */
  public record Aging(
      OffsetDateTime lastActionOn,
      String lastActionSource,
      Long daysSinceLastAction,
      String trafficLight,
      String status,
      OffsetDateTime originationStartedOn,
      Long daysInOrigination,
      LocalDate disbursedOn) {}

  /** A recorded pending item of the current stage, with its recorded reason and source. */
  public record PendingItem(
      String stage,
      String code,
      String status,
      String reason,
      String source,
      OffsetDateTime recordedOn) {}

  /** AVAILABLE, MISSING, STALE or UNAVAILABLE; observedAt is the CRM snapshot used. */
  public record ApplicationSync(String status, OffsetDateTime observedAt) {}
}
