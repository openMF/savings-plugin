/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewValidation.invalid;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeLoanProduct;
import org.apache.fineract.creditproduct.CreditProductPolicyData.NativeTaxGroup;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Version;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Backend-authoritative, read-only financing preview against the effective published policy
 * version. It writes nothing: no loan, transaction, charge, hold, journal entry or audit row.
 */
@Service
@RequiredArgsConstructor
public class CreditFinancingPreviewService {
  public static final String CALCULATE = "CALCULATE_CREDIT_FINANCING_PREVIEW";
  static final String NATIVE_PAYOFF = "NATIVE_PREPAYMENT_TEMPLATE";
  static final String NATIVE_BALANCE = "NATIVE_SAVINGS_AVAILABLE_BALANCE";

  private final PlatformSecurityContext security;
  private final CreditProductNativeAccess nativeAccess;
  private final CreditProductPolicyVersions versions;
  private final CreditFinancingPreviewAccess access;
  private final CreditFinancingEvidence evidence;
  private final CreditFinancingPreviewValidation validation;

  /**
   * Native evidence services run in their own read-only transactions, so no surrounding transaction
   * is held while they execute.
   */
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CALCULATE_CREDIT_FINANCING_PREVIEW')")
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Preview preview(String json) {
    var actor = authorize();
    var request = validation.parse(json);
    return evaluate(request, actor, ThreadLocalContextUtil.getBusinessDate()).preview();
  }

  /**
   * The financing calculation shared with the amortization preview, together with the version and
   * native configuration it used. Callers authorize the actor and validate the request first.
   */
  public Evaluation evaluate(Request request, AppUser actor, LocalDate today) {
    var client = access.visibleClient(request.clientId(), actor.getOffice().getHierarchy());
    var product = nativeAccess.product(request.loanProductId());
    var version = versions.effective(request.loanProductId(), today);
    if (version == null) throw new CreditProductPolicyService.VersionNotFound();
    if (request.policyVersion() != null && request.policyVersion() != version.version())
      throw new PolicyVersionChanged(version.version());
    var policy = version.policy();
    if (!policy.currencyCode().equals(request.currencyCode())
        || !product.currencyCode().equals(request.currencyCode()))
      throw invalid(
          "currencyCode",
          "The policy currency is "
              + policy.currencyCode()
              + " and the native product currency is "
              + product.currencyCode()
              + ".");
    var context = nativeAccess.context(policy, product, today);
    boolean changed =
        !CreditProductJson.JSON
            .toJsonTree(context)
            .equals(CreditProductJson.JSON.toJsonTree(version.nativeContext()));

    RenewalEvidence renewal = null;
    if (request.renewalLoanId() != null) {
      if (!policy.renewal().allowed())
        throw invalid("renewalLoanId", "The policy version does not allow renewals.");
      actor.validateHasReadPermission("LOAN");
      var loan = access.renewalLoan(request.clientId(), request.renewalLoanId());
      if (!policy.renewal().eligibleLoanProductIds().contains(loan.productId()))
        throw invalid("renewalLoanId", "The loan's product is not eligible for renewal.");
      if (!request.currencyCode().equals(loan.currencyCode()))
        throw invalid("renewalLoanId", "The loan currency differs from the quotation.");
      renewal =
          new RenewalEvidence(
              loan.id(),
              loan.productId(),
              evidence.renewalSettlement(loan.id(), today),
              today,
              NATIVE_PAYOFF);
    }

    List<CollateralEvidence> collateral = new ArrayList<>();
    var ids = request.collateralSavingsAccountIds();
    if (ids != null && !ids.isEmpty()) {
      var c = policy.collateral();
      if (c == null || c.liquidCollateralPercentage().signum() == 0)
        throw invalid(
            "collateralSavingsAccountIds", "The policy version has no liquid collateral rule.");
      actor.validateHasReadPermission("SAVINGSACCOUNT");
      for (int i = 0; i < ids.size(); i++) {
        String field = "collateralSavingsAccountIds[" + i + "]";
        var account = access.collateralAccount(request.clientId(), ids.get(i), field);
        if (!c.eligibleCollateralSavingsProductIds().contains(account.productId()))
          throw invalid(field, "The account's product is not eligible liquid collateral.");
        if (!request.currencyCode().equals(account.currencyCode()))
          throw invalid(field, "The account currency differs from the quotation.");
        collateral.add(
            new CollateralEvidence(
                account.id(),
                account.productId(),
                evidence.availableBalance(account.id()),
                NATIVE_BALANCE));
      }
    }

    var datedTaxGroups = new HashMap<LocalDate, Optional<NativeTaxGroup>>();
    datedTaxGroups.put(today, Optional.ofNullable(context.taxGroup()));
    var inputs =
        new CreditFinancingPreviewCalculator.Inputs(
            request,
            version,
            product,
            context.charges(),
            renewal,
            collateral,
            changed,
            today,
            MoneyHelper.getRoundingMode(),
            null,
            date -> {
              if (policy.vat() == null) return null;
              return datedTaxGroups
                  .computeIfAbsent(
                      date,
                      key ->
                          Optional.ofNullable(
                              nativeAccess.taxGroup(policy.vat().taxGroupId(), key)))
                  .orElse(null);
            });
    return new Evaluation(
        CreditFinancingPreviewCalculator.calculate(inputs), version, product, inputs, client);
  }

  /** One authorized snapshot of financing evidence; term-aware pricing reuses those inputs. */
  public record Evaluation(
      Preview preview,
      Version version,
      NativeLoanProduct product,
      CreditFinancingPreviewCalculator.Inputs inputs,
      CreditFinancingPreviewAccess.ClientReference client) {
    Preview price(
        CreditAmortizationPreviewData.Terms terms,
        java.util.Map<String, CreditBonusAssessment.Applied> bonuses) {
      return CreditFinancingPreviewCalculator.calculate(inputs.withTerms(terms, bonuses));
    }
  }

  AppUser authorize() {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(CALCULATE);
    if (ThreadLocalContextUtil.getTenant() == null)
      throw new AccessDeniedException("Authenticated tenant required.");
    return actor;
  }

  /** The caller referenced a policy version that is no longer the effective one. */
  public static class PolicyVersionChanged extends RuntimeException {
    final long effectiveVersion;

    public PolicyVersionChanged(long effectiveVersion) {
      super("The effective policy version is " + effectiveVersion + ".");
      this.effectiveVersion = effectiveVersion;
    }
  }
}
