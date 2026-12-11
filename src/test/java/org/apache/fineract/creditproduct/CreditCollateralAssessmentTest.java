/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditOriginationReadinessData.Valuation;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.junit.jupiter.api.Test;

class CreditCollateralAssessmentTest {
  private static final java.time.LocalDate DATE = CreditFinancingPreviewFixtures.DATE;
  private final CreditFinancingPreviewCalculator.Inputs inputs =
      CreditFinancingPreviewFixtures.inputs(CreditFinancingPreviewFixtures.request(Map.of()));
  private final CreditFinancingPreviewData.Preview quote =
      CreditFinancingPreviewCalculator.calculate(inputs);

  private static CollateralPolicy policy(LtvExposureBasis basis) {
    return new CollateralPolicy(new BigDecimal("80"), BigDecimal.ZERO, null, List.of(), basis);
  }

  private static Valuation valuation(String value) {
    return new Valuation("approved-1", "MXN", new BigDecimal(value), DATE, DATE, 1);
  }

  @Test
  void propertyCapUsesApprovedBasisAndNeverRoundsUpOrChangesPrincipal() {
    var principal = quote.amounts().totalFinancedPrincipal();
    var exact =
        CreditCollateralAssessment.ltv(
            quote,
            policy(LtvExposureBasis.TOTAL_FINANCED_PRINCIPAL),
            valuation(principal.multiply(new BigDecimal("1.25")).toPlainString()),
            DATE,
            null,
            true);
    assertTrue(exact.ready());
    assertEquals(principal, exact.maximumPermissibleExposure());
    assertEquals(new BigDecimal("0.00"), exact.excessExposure());

    var shortfall =
        CreditCollateralAssessment.ltv(
            quote,
            policy(LtvExposureBasis.BASE_AMOUNT_TO_FINANCE),
            valuation("1124999.999"),
            DATE,
            null,
            true);
    assertEquals(new BigDecimal("899999.99"), shortfall.maximumPermissibleExposure());
    assertEquals(new BigDecimal("0.01"), shortfall.excessExposure());
    assertEquals("LTV_LIMIT_EXCEEDED", shortfall.blockers().getFirst().code());
    assertEquals(principal, quote.amounts().totalFinancedPrincipal());

    var limited =
        CreditCollateralAssessment.ltv(
            quote,
            policy(LtvExposureBasis.GROSS_DISBURSEMENT),
            valuation("1500000"),
            DATE,
            new BigDecimal("900000.00"),
            true);
    assertEquals(new BigDecimal("1200000.00"), limited.maximumCollateralBackedExposure());
    assertEquals(new BigDecimal("900000.00"), limited.maximumPermissibleExposure());
    assertFalse(limited.ready());
  }

  @Test
  void propertyEvidenceRequiresApprovedBasisAndScopeAndCannotExpireBeforeDisbursement() {
    var required = policy(LtvExposureBasis.TOTAL_FINANCED_PRINCIPAL);
    assertEquals(
        "PROPERTY_VALUATION_REQUIRED",
        CreditCollateralAssessment.ltv(quote, required, null, DATE, null, false)
            .blockers()
            .getFirst()
            .code());
    assertEquals(
        "PROPERTY_VALUATION_UNVERIFIED",
        CreditCollateralAssessment.ltv(quote, required, null, DATE, null, true)
            .blockers()
            .getFirst()
            .code());
    assertNull(
        CreditCollateralAssessment.ltv(
                quote, required, valuation("500000"), DATE.plusDays(1), null, true)
            .valuation());
    assertEquals(
        "LTV_EXPOSURE_BASIS_UNAPPROVED",
        CreditCollateralAssessment.ltv(quote, policy(null), valuation("500000"), DATE, null, true)
            .blockers()
            .getFirst()
            .code());
  }

  @Test
  void customerEligibilityRequiresNativeTypeAndAnActiveCustomer() {
    var policy = inputs.version().policy();
    assertTrue(
        CreditOriginationReadinessService.customer(
                5, new CreditFinancingPreviewAccess.ClientReference(true, LegalForm.PERSON), policy)
            .eligible());
    assertFalse(
        CreditOriginationReadinessService.customer(
                5, new CreditFinancingPreviewAccess.ClientReference(true, LegalForm.ENTITY), policy)
            .eligible());
    assertFalse(
        CreditOriginationReadinessService.customer(
                5,
                new CreditFinancingPreviewAccess.ClientReference(false, LegalForm.PERSON),
                policy)
            .eligible());
    assertNull(
        CreditOriginationReadinessService.customer(
                5, new CreditFinancingPreviewAccess.ClientReference(true, null), policy)
            .type());
  }
}
