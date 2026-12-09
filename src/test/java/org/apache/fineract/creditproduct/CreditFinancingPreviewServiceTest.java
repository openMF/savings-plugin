/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class CreditFinancingPreviewServiceTest {
  static final String TENANT = "web1555-financing-unit";
  final PlatformSecurityContext security = mock(PlatformSecurityContext.class);
  final CreditProductNativeAccess nativeAccess = mock(CreditProductNativeAccess.class);
  final CreditProductPolicyVersions versions = mock(CreditProductPolicyVersions.class);
  final CreditFinancingPreviewAccess access = mock(CreditFinancingPreviewAccess.class);
  final CreditFinancingEvidence evidence = mock(CreditFinancingEvidence.class);
  final CreditFinancingPreviewService service =
      new CreditFinancingPreviewService(
          security,
          nativeAccess,
          versions,
          access,
          evidence,
          new CreditFinancingPreviewValidation());

  @AfterEach
  void clear() {
    MoneyHelper.clearCacheForTenant(TENANT);
    ThreadLocalContextUtil.reset();
  }

  AppUser actor() {
    var actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".");
    when(actor.getOffice()).thenReturn(office);
    when(security.authenticatedUser()).thenReturn(actor);
    return actor;
  }

  void tenant() {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(TENANT);
    ThreadLocalContextUtil.setTenant(tenant);
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
    MoneyHelper.initializeTenantRoundingMode(TENANT, RoundingMode.HALF_EVEN.ordinal());
  }

  void published(long number) {
    var policy = CreditProductPolicyFixtures.policy();
    var context = CreditProductPolicyFixtures.context(CreditProductPolicyFixtures.nativeProduct());
    when(nativeAccess.product(7)).thenReturn(context.product());
    when(nativeAccess.context(any(), any(), any())).thenReturn(context);
    when(versions.effective(7, DATE)).thenReturn(version(policy, context, number));
  }

  void deniedWithoutReachingStorage() {
    assertThrows(AccessDeniedException.class, () -> service.preview(json(7, 5, Map.of())));
    assertThrows(AccessDeniedException.class, () -> service.preview("{"));
    verifyNoInteractions(nativeAccess, versions, access, evidence);
  }

  @Test
  void unauthenticatedCallsCannotReachParsingOrStorage() {
    when(security.authenticatedUser()).thenThrow(new AccessDeniedException("Unauthenticated"));
    deniedWithoutReachingStorage();
  }

  @Test
  void callersWithoutThePreviewPermissionAreDenied() {
    var actor = actor();
    tenant();
    doThrow(new AccessDeniedException("Forbidden"))
        .when(actor)
        .validateHasPermissionTo(CreditFinancingPreviewService.CALCULATE);
    deniedWithoutReachingStorage();
  }

  @Test
  void missingTenantIsDenied() {
    actor();
    deniedWithoutReachingStorage();
  }

  @Test
  void previewIsGuardedAndHoldsNoTransaction() throws Exception {
    var method = CreditFinancingPreviewService.class.getMethod("preview", String.class);
    assertTrue(
        method
            .getAnnotation(PreAuthorize.class)
            .value()
            .contains(CreditFinancingPreviewService.CALCULATE));
    assertEquals(
        Propagation.NOT_SUPPORTED, method.getAnnotation(Transactional.class).propagation());
  }

  @Test
  void referencePreviewUsesTheEffectiveVersionAndNoEvidenceWhenNoneIsReferenced() {
    actor();
    tenant();
    published(1);
    var preview = service.preview(json(7, 5, Map.of("policyVersion", 1)));
    assertEquals(new BigDecimal("951750.00"), preview.amounts().grossDisbursement());
    assertEquals("HALF_EVEN", preview.roundingMode());
    verify(access).visibleClient(5, ".");
    verifyNoInteractions(evidence);
  }

  @Test
  void stalePolicyVersionsAreRejectedForRecalculation() {
    actor();
    tenant();
    published(2);
    var stale =
        assertThrows(
            CreditFinancingPreviewService.PolicyVersionChanged.class,
            () -> service.preview(json(7, 5, Map.of("policyVersion", 1))));
    assertEquals(2, stale.effectiveVersion);
    verifyNoInteractions(evidence);
  }

  @Test
  void productsWithoutAnEffectiveVersionCannotBePreviewed() {
    actor();
    tenant();
    when(nativeAccess.product(7)).thenReturn(CreditProductPolicyFixtures.nativeProduct());
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> service.preview(json(7, 5, Map.of())));
  }

  @Test
  void currencyMustMatchThePolicyAndNativeProduct() {
    actor();
    tenant();
    published(1);
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> service.preview(json(7, 5, Map.of("currencyCode", "USD"))));
    assertEquals("currencyCode", failure.getErrors().getFirst().getParameterName());
  }

  @Test
  void renewalAndCollateralEvidenceNeedNativeReadPermissions() {
    var actor = actor();
    tenant();
    published(1);
    doThrow(new AccessDeniedException("No loans")).when(actor).validateHasReadPermission("LOAN");
    doThrow(new AccessDeniedException("No savings"))
        .when(actor)
        .validateHasReadPermission("SAVINGSACCOUNT");
    assertThrows(
        AccessDeniedException.class,
        () -> service.preview(json(7, 5, Map.of("renewalLoanId", 91))));
    assertThrows(
        AccessDeniedException.class,
        () ->
            service.preview(
                json(7, 5, Map.of("collateralSavingsAccountIds", java.util.List.of(61)))));
    verify(access, never()).renewalLoan(anyLong(), anyLong());
    verify(access, never()).collateralAccount(anyLong(), anyLong(), anyString());
    verifyNoInteractions(evidence);
  }
}
