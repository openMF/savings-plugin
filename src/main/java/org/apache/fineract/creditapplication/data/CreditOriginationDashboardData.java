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
 * Office-scoped origination dashboard. The population is every active client credit application
 * (Fineract loan pending approval, approved or active) whose current phase is not inactive, plus,
 * since v1.3, every fresh Twenty CRM credit prospect that has no Fineract loan yet and is visible
 * in the user's office hierarchy. Counts named *Applications count credit applications; counts
 * named *Prospects count distinct customers (Fineract client, else the CRM idHash correlation).
 * Every metric is computed over the whole authorized, filtered population, never over a page.
 * Stalled means more than stalledThresholdDays without a recorded action (orange or red);
 * stalledApplications lists only applications inactive for more than inactiveThresholdDays (red).
 */
public record CreditOriginationDashboardData(
    LocalDate businessDate,
    int stalledThresholdDays,
    String agingUnit,
    Long officeId,
    Long productId,
    Summary summary,
    List<StageDistribution> stages,
    Page<StalledApplication> stalledApplications,
    int inactiveThresholdDays,
    String customerProfile,
    CreditOriginationSyncData crmSync) {

  /**
   * progressRate and slaCompliance stay null until the business defines their formulas
   * (availability UNDEFINED); the SLA is measured in business hours still being calibrated.
   * inactivityRule counts the measurable active applications within the ten-day attention rule.
   */
  public record Summary(
      long activeProspects,
      long activeApplications,
      long stalledProspects,
      long stalledApplications,
      long unknownAgingApplications,
      long parametricScoreProspects,
      long parametricScoreApplications,
      BigDecimal progressRate,
      String progressRateAvailability,
      long stalledOrangeProspects,
      long stalledRedProspects,
      long stalledOrangeApplications,
      long stalledRedApplications,
      ScoreDistribution scoreDistribution,
      BigDecimal slaCompliance,
      String slaComplianceAvailability,
      InactivityRule inactivityRule) {}

  /** Active applications by finalized score outcome; notFinalized have no final score yet. */
  public record ScoreDistribution(
      long preApproved, long humanReview, long rejected, long notFinalized) {}

  /** withinThreshold of measured active applications had an action in the last ten days. */
  public record InactivityRule(int thresholdDays, long withinThreshold, long measured) {}

  /** statusAvailability is DERIVED or EVENTS_ONLY (needs published stage events). */
  public record StageDistribution(
      String code,
      String displayName,
      int order,
      long prospectCount,
      long applicationCount,
      long stalledProspectCount,
      long stalledApplicationCount,
      long unknownAgingApplicationCount,
      String statusAvailability,
      long stalledOrangeApplicationCount,
      long stalledRedApplicationCount) {}

  /**
   * creditApplicationId is null for a CRM prospect without a Fineract loan; applicationId is the
   * CRM Application ID. daysInStage is null when the stage entry is unknown.
   */
  public record StalledApplication(
      Long prospectId,
      Long creditApplicationId,
      Long clientId,
      String customerName,
      String currentStage,
      String currentStageStatus,
      OffsetDateTime enteredOn,
      Long daysInStage,
      Long responsibleStaffId,
      String responsibleStaffName,
      Long officeId,
      Long productId,
      String applicationId,
      String customerProfile,
      OffsetDateTime lastActionOn,
      long daysSinceLastAction,
      String trafficLight,
      String responsibleParty,
      String scoreOutcome) {}
}
