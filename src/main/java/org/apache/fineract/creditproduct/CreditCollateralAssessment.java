/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType.*;
import static org.apache.fineract.creditproduct.CreditOriginationReadinessData.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditProductPolicyData.CollateralPolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;

/** Assesses financing against property appraisal and native liquid collateral evidence. */
final class CreditCollateralAssessment {
  private CreditCollateralAssessment() {}

  static Ltv ltv(
      Preview quote,
      CollateralPolicy policy,
      Valuation valuation,
      LocalDate disbursement,
      BigDecimal principalCap,
      boolean referenceSupplied) {
    List<Blocker> blockers = new ArrayList<>();
    String field = "valuationReference";
    if (policy == null || policy.maximumLoanToValuePercentage() == null) {
      if (referenceSupplied)
        blockers.add(
            new Blocker(
                "PROPERTY_VALUATION_NOT_APPLICABLE",
                EVIDENCE,
                field,
                "The selected policy has no property LTV requirement.",
                null));
      return new Ltv(
          false,
          blockers.isEmpty(),
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          List.copyOf(blockers));
    }
    var capPercentage = policy.maximumLoanToValuePercentage();
    var basis = policy.ltvExposureBasis();
    var amounts = quote.amounts();
    BigDecimal exposure = null;
    if (basis == null) {
      blockers.add(
          new Blocker(
              "LTV_EXPOSURE_BASIS_UNAPPROVED",
              EVIDENCE,
              "policy.collateral",
              "Publish a policy that specifies the amount subject to LTV.",
              null));
    } else {
      exposure =
          switch (basis) {
            case QUOTATION_AMOUNT -> amounts.quotationAmount();
            case BASE_AMOUNT_TO_FINANCE -> amounts.baseAmountToFinance();
            case TOTAL_FINANCED_PRINCIPAL -> amounts.totalFinancedPrincipal();
            case GROSS_DISBURSEMENT -> amounts.grossDisbursement();
            case NET_CUSTOMER_PROCEEDS -> amounts.netCustomerProceeds();
          };
      if (exposure == null)
        blockers.add(
            new Blocker(
                "LTV_EXPOSURE_UNAVAILABLE",
                EVIDENCE,
                "financing",
                "Verified financing is required to determine the policy exposure.",
                null));
    }
    if (valuation == null) {
      blockers.add(
          new Blocker(
              referenceSupplied ? "PROPERTY_VALUATION_UNVERIFIED" : "PROPERTY_VALUATION_REQUIRED",
              EVIDENCE,
              field,
              "An approved appraisal for this customer and product is required.",
              null));
    } else if (!quote.currencyCode().equals(valuation.currencyCode())
        || valuation.appraisedValue().signum() <= 0) {
      blockers.add(
          new Blocker(
              "PROPERTY_VALUATION_UNSUPPORTED",
              EVIDENCE,
              field,
              "The appraisal must have a positive value in the loan product currency.",
              null));
      valuation = null;
    } else if (valuation.effectiveFrom().isAfter(quote.businessDate())
        || valuation.validThrough().isBefore(quote.businessDate())
        || valuation.validThrough().isBefore(disbursement)) {
      blockers.add(
          new Blocker(
              "PROPERTY_VALUATION_DATE_INVALID",
              EVIDENCE,
              field,
              "The appraisal must already be effective and remain valid through disbursement.",
              null));
      valuation = null;
    }
    BigDecimal backed = null, maximum = null, remaining = null, excess = null, proposedLtv = null;
    if (valuation != null) {
      int digits = quote.currencyDigits();
      backed =
          valuation
              .appraisedValue()
              .multiply(capPercentage)
              .movePointLeft(2)
              .setScale(digits, RoundingMode.DOWN);
      if (exposure != null) {
        maximum =
            switch (basis) {
              case TOTAL_FINANCED_PRINCIPAL, GROSS_DISBURSEMENT -> min(backed, principalCap);
              default -> backed;
            };
        proposedLtv =
            exposure
                .movePointRight(2)
                .divide(valuation.appraisedValue(), 6, RoundingMode.valueOf(quote.roundingMode()));
        var zero = BigDecimal.ZERO.setScale(digits);
        remaining = maximum.subtract(exposure).max(zero);
        excess = exposure.subtract(maximum).max(zero);
        if (exposure.compareTo(backed) > 0)
          blockers.add(
              new Blocker(
                  "LTV_LIMIT_EXCEEDED",
                  RECONCILIATION,
                  "financing",
                  "Recalculate financing within the collateral limit and review the revised terms.",
                  exposure.subtract(backed)));
      }
    }
    return new Ltv(
        true,
        blockers.isEmpty() && (excess == null || excess.signum() == 0),
        basis,
        valuation,
        capPercentage,
        proposedLtv,
        exposure,
        backed,
        maximum,
        remaining,
        excess,
        List.copyOf(blockers));
  }

  static LiquidCollateral liquid(
      Preview quote, CollateralPolicy policy, NativeLoanProduct product) {
    boolean required = policy != null && policy.liquidCollateralPercentage().signum() > 0;
    var amounts = quote.amounts();
    var blockers =
        new ArrayList<>(
            quote.blockers().stream()
                .filter(b -> "collateralSavingsAccountIds".equals(b.field()))
                .toList());
    boolean balanceSufficient =
        !required
            || (blockers.isEmpty()
                && amounts.liquidCollateralShortfall() != null
                && amounts.liquidCollateralShortfall().signum() == 0);
    if (required || product.holdGuaranteeFunds())
      blockers.add(
          new Blocker(
              "BINDING_LIQUID_GUARANTEE_UNVERIFIED",
              EXECUTION,
              "collateralSavingsAccountIds",
              "The available balance is a snapshot. Native guarantee placement for this quotation has no verified execution path.",
              null));
    return new LiquidCollateral(
        required,
        balanceSufficient,
        blockers.isEmpty(),
        required ? policy.liquidCollateralBasis() : null,
        required ? policy.liquidCollateralPercentage() : BigDecimal.ZERO,
        amounts.requiredLiquidCollateral(),
        amounts.verifiedLiquidCollateral(),
        amounts.liquidCollateralShortfall(),
        quote.collateral(),
        List.copyOf(blockers));
  }

  static BigDecimal min(BigDecimal first, BigDecimal second) {
    if (first == null) return second;
    return second == null ? first : first.min(second);
  }
}
