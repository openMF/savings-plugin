/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.classification.ClassificationViews;
import org.apache.fineract.classification.RiskLevel;

public final class EconomicActivityViews {
  private EconomicActivityViews() {}

  @Schema(description = "Full replacement. Supply the read version, or 0 for a new activity.")
  public record Update(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") long expectedVersion,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") long occupationId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "[0-9]{6}", example = "211112")
          String industryClassCode,
      @Schema(maxLength = 120) String employerName,
      Long seniorityId,
      @Schema(pattern = "[0-9]{10}") String workPhone,
      @Schema(minimum = "0", maximum = "20") Integer economicDependents) {}

  @Schema(description = "Confirm the exact saved or proposed pair at expectedVersion.")
  public record Confirm(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") long expectedVersion,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") long occupationId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "[0-9]{6}", example = "211112")
          String industryClassCode) {}

  public record Acknowledgement(
      long userId, String acknowledgedOn, long occupationId, long industryClassId) {}

  public enum CongruenceStatus {
    NOT_SELECTED,
    COMPATIBLE,
    INCOMPATIBLE,
    NO_RULE
  }

  public record Congruence(
      CongruenceStatus status,
      Boolean ok,
      boolean acknowledged,
      String message,
      Acknowledgement acknowledgement) {}

  public enum TransactionalRiskStatus {
    AVAILABLE,
    SOURCE_UNAVAILABLE,
    MISSING,
    UNMAPPED
  }

  public record TransactionalSummary(BigDecimal monthlyIncome, String sourceOfFunds) {}

  public record RiskProfile(
      RiskLevel activityRisk,
      RiskLevel occupationRisk,
      RiskLevel transactionalRisk,
      RiskLevel overallRisk,
      String ruleUsed,
      TransactionalRiskStatus transactionalRiskStatus,
      String calculatedOn,
      Long calculatedBy,
      String calculationSource) {}

  public record RiskResult(
      long clientId, boolean preview, long version, RiskProfile risk, Congruence congruence) {}

  public record EconomicActivity(
      long clientId,
      long version,
      ClassificationViews.Occupation occupation,
      ClassificationViews.IndustryClass industryClass,
      String employerName,
      Long seniorityId,
      String workPhone,
      Integer economicDependents,
      Congruence congruence,
      BigDecimal monthlyIncome,
      String sourceOfFunds,
      Long lastModifiedBy,
      String lastModifiedByUsername,
      String lastModifiedOn,
      RiskProfile risk) {}

  public record Seniority(long id, String name) {}

  public record Permissions(boolean read, boolean update, boolean acknowledge) {}

  public record Capabilities(
      boolean writeEligible,
      boolean catalogAvailable,
      boolean transactionalRiskSourceConfigured,
      boolean requiresOccupation,
      boolean requiresIndustryClass,
      boolean updateRequiresApproval,
      boolean acknowledgementRequiresApproval) {}

  public record Template(
      List<Seniority> seniorityOptions,
      ClassificationViews.Metadata industryCatalog,
      ClassificationViews.Metadata occupationCatalog,
      boolean congruenceBlocking,
      String riskPolicy,
      Permissions permissions,
      Capabilities capabilities) {}

  public record CommandChanges(
      long version, Boolean proposed, RiskProfile riskProfile, Congruence congruence) {}

  public record CommandResult(
      Long commandId, Long officeId, Long clientId, Long resourceId, CommandChanges changes) {}

  public record PopularClasses(
      Long officeId, boolean institutionFallback, List<ClassificationViews.IndustryClass> items) {}

  public enum CompletionStatus {
    COMPLETE,
    MISSING,
    UNAVAILABLE
  }

  public record RequiredField(String key, String tab, CompletionStatus status) {}

  public record Completeness(
      long clientId,
      String personType,
      Integer percentage,
      int complete,
      int required,
      List<RequiredField> fields) {}
}
