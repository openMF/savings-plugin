/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewValidation.invalid;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditProductPolicyData.BonusType;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeCategory;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Component;

/** Resolves a requested charge reduction against the published policy and approval evidence. */
@Component
@RequiredArgsConstructor
public class CreditBonusAssessment {
  static final String APPLY = "APPLY_CREDIT_QUOTATION_BONUS";
  private final CreditOriginationEvidence evidence;

  public record Selection(
      String bonusCode, String feeCode, BigDecimal percentage, String approvalReference) {}

  public record Applied(
      String bonusCode,
      BonusType type,
      String feeCode,
      BigDecimal percentage,
      String approvalReference,
      Long approvedBy) {}

  Map<String, Applied> resolve(
      List<Selection> selections,
      CreditFinancingPreviewService.Evaluation evaluation,
      Terms terms,
      AppUser actor) {
    if (selections == null || selections.isEmpty()) return Map.of();
    actor.validateHasPermissionTo(APPLY);
    if (selections.size() > 10) throw invalid("bonuses", "At most 10 bonuses are supported.");
    var preview = evaluation.preview();
    if (!preview.adjustments().isEmpty())
      throw invalid("bonuses", "Financing adjustments cannot be combined with charge bonuses.");
    var policy = evaluation.version().policy();
    if (!evaluation.client().eligibleFor(policy))
      throw invalid("bonuses", "The native client is not eligible for this product policy.");
    var usedCodes = new HashSet<String>();
    var usedReferences = new HashSet<String>();
    Map<String, Applied> result = new HashMap<>();
    String termsHash = CreditProductJson.sha256(CreditProductJson.JSON.toJson(terms));
    if (!preview.complete() && preview.amounts().baseAmountToFinance() == null)
      throw invalid("bonuses", "Verified base financing is required for bonuses.");
    for (int i = 0; i < selections.size(); i++) {
      var item = selections.get(i);
      String field = "bonuses[" + i + "]";
      var bonus =
          policy.bonuses().stream()
              .filter(b -> b.code().equals(item.bonusCode()))
              .findFirst()
              .orElseThrow(
                  () -> invalid(field + ".bonusCode", "Bonus is outside the effective policy."));
      if (!usedCodes.add(bonus.code()) || result.containsKey(item.feeCode()))
        throw invalid(field, "Each bonus and fee can be selected only once.");
      var category =
          switch (bonus.type()) {
            case COMMISSION_DISCOUNT -> FeeCategory.ORIGINATION_COMMISSION;
            case LIFE_INSURANCE_BONUS -> FeeCategory.LIFE_INSURANCE;
          };
      if (policy.fees().stream()
          .noneMatch(f -> f.code().equals(item.feeCode()) && f.category() == category))
        throw invalid(field + ".feeCode", "The selected fee does not support this bonus.");
      var percent = item.percentage();
      if (percent == null
          || percent.signum() <= 0
          || percent.compareTo(bonus.maximumPercentage()) > 0)
        throw invalid(
            field + ".percentage", "Percentage must be positive and within the policy limit.");
      String reference = item.approvalReference();
      Long approver = null;
      if (reference != null || Boolean.TRUE.equals(bonus.requiresAuthorization())) {
        if (!CreditOriginationEvidence.validReference(reference) || !usedReferences.add(reference))
          throw invalid(
              field + ".approvalReference", "A unique, valid approval reference is required.");
        approver =
            evidence.bonusApprover(
                reference, preview, termsHash, item, terms.expectedDisbursementDate());
        if (approver == null)
          throw invalid(
              field + ".approvalReference",
              "Approval does not cover this quotation, fee, percentage or date.");
      }
      result.put(
          item.feeCode(),
          new Applied(bonus.code(), bonus.type(), item.feeCode(), percent, reference, approver));
    }
    return Map.copyOf(result);
  }
}
