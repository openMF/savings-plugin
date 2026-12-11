/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancialAnalysisData.RateStatus.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType.EVIDENCE;

import java.util.ArrayList;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.Analysis;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.Rate;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.Request;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditProductPolicyData.TirConvention;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Read-only financial analysis of the exact cost quotation the caller reviewed. */
@Service
@RequiredArgsConstructor
public class CreditFinancialAnalysisService {
  public static final String CALCULATE = "CALCULATE_CREDIT_FINANCIAL_ANALYSIS";
  private final PlatformSecurityContext security;
  private final CreditCostPreviewService costs;
  private final CreditProductPolicyVersions versions;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CALCULATE_CREDIT_FINANCIAL_ANALYSIS')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Analysis analyze(String json) {
    security.authenticatedUser().validateHasPermissionTo(CALCULATE);
    if (ThreadLocalContextUtil.getTenant() == null)
      throw new AccessDeniedException("Authenticated tenant required.");
    var request =
        CreditProductJson.parse(
            json, Request.class, 26000, CreditAmortizationPreviewValidation::invalid);
    if (request.quotation() == null || request.quotation().financing() == null)
      throw CreditAmortizationPreviewValidation.invalid(
          "quotation.financing", "The cost-preview request is required.");
    if (request.quotation().financing().policyVersion() == null)
      throw CreditAmortizationPreviewValidation.invalid(
          "quotation.financing.policyVersion",
          "The effective policy version in the reviewed cost preview is required.");
    if (request.costPreviewHash() == null || !request.costPreviewHash().matches("[0-9a-f]{64}"))
      throw CreditAmortizationPreviewValidation.invalid(
          "costPreviewHash", "A SHA-256 hex digest is required.");

    var cost =
        CreditAmortizationPreviewValidation.nested(
            "quotation", () -> costs.preview(CreditProductJson.JSON.toJson(request.quotation())));
    if (!cost.previewHash().equals(request.costPreviewHash()))
      throw new CostChanged(cost.previewHash());

    var quotation = cost.amortization();
    var version =
        versions.find(
            quotation.loanProductId(), quotation.policy().version(), quotation.businessDate());
    return calculate(cost, version.policy().tirConvention());
  }

  static Analysis calculate(CreditCostPreviewData.Preview cost, TirConvention convention) {
    var quote = cost.amortization();
    var cashFlow = CreditCustomerCashFlow.build(cost);
    var blockers = new ArrayList<>(cost.blockers());
    boolean complete = cashFlow.complete();
    if (cost.blockers().stream()
        .anyMatch(b -> b.code().startsWith("ADJUSTMENT_APPROVAL_UNVERIFIED:"))) {
      complete = false;
      blockers.add(
          new Blocker(
              "CASH_FLOW_ADJUSTMENT_UNVERIFIED",
              EVIDENCE,
              "quotation.financing.adjustments",
              "Approved adjustment evidence is required to establish the cash flow used for TIR.",
              null));
    }
    Rate tir;
    if (convention == null) {
      tir = unapproved();
      blockers.add(
          new Blocker(
              "TIR_METHODOLOGY_UNAPPROVED",
              EVIDENCE,
              "tir",
              "The effective published policy has no approved TIR convention.",
              null));
    } else if (!complete) {
      tir = CreditDatedReturnCalculator.unavailable(INCOMPLETE_CASH_FLOW);
      blockers.add(
          new Blocker(
              "TIR_CASH_FLOW_INCOMPLETE",
              EVIDENCE,
              "tir",
              "A complete, verified cost cash flow is required to calculate TIR.",
              null));
    } else {
      tir =
          switch (convention) {
            case DATED_ACTUAL_365_FIXED -> CreditDatedReturnCalculator.calculate(cashFlow.days());
          };
      if (tir.status() != CALCULATED)
        blockers.add(
            new Blocker(
                "TIR_" + tir.status().name(),
                EVIDENCE,
                "tir",
                "A unique dated return at the required tolerance could not be determined.",
                null));
    }

    // The product has no approved mapping of regulatory inclusions, exclusions or CAT dates.
    // In particular, VAT-inclusive simulator cash flows are not regulatory CAT input.
    var cat = unapproved();
    blockers.add(
        new Blocker(
            "CAT_METHODOLOGY_UNAPPROVED",
            EVIDENCE,
            "cat",
            "The applicable CAT methodology and the institution's approved mapping of this product's fees, taxes and dates are required.",
            null));
    return new Analysis(
        quote.loanProductId(),
        quote.clientId(),
        quote.currencyCode(),
        quote.policy(),
        cost.previewHash(),
        quote.previewHash(),
        quote.financing().previewHash(),
        "SIMULATOR_CUSTOMER_RECEIPTS_NEGATIVE",
        "CUSTOMER_CASH_FLOW_V1",
        cashFlow.days(),
        cashFlow.summary(),
        tir,
        cat,
        complete,
        false,
        java.util.List.copyOf(blockers));
  }

  private static Rate unapproved() {
    return new Rate(METHODOLOGY_UNAPPROVED, null, null, null, null, null, null, null, null, null);
  }

  static final class CostChanged extends RuntimeException {
    final String currentHash;

    CostChanged(String currentHash) {
      super("The cost preview changed.");
      this.currentHash = currentHash;
    }
  }
}
