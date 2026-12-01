/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentApplicationData.Blocker.*;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** A read-time assessment. Future native commands must recheck under an execution lock. */
@Component
@RequiredArgsConstructor
class InvestmentReadinessService {
  private final InvestmentApplicationAccess applications;
  private final InvestmentSimulationAccess configuration;
  private final InvestmentApplicationValidation validation;
  private final InvestmentFundingAssessment funding;
  private final InvestmentRateService rates;
  private final InvestmentRateTime time;
  private final ObjectProvider<InvestmentContractingPrerequisites> contracting;

  Readiness assess(
      InvestmentApplicationAccess.Stored stored, InvestmentApplicationAccess.Actor actor) {
    var a = stored.application();
    var request = a.request();
    boolean active = applications.activeClient(request.clientId(), actor, false);
    var submission =
        new LinkedHashSet<>(
            List.of(
                PRODUCT_POLICY_NOT_APPROVED,
                NATIVE_RATE_INTEGRATION_UNAVAILABLE,
                CUSTOMER_COMPLIANCE_UNVERIFIED,
                ACCOUNTING_READINESS_UNVERIFIED));
    if (!active) submission.add(CUSTOMER_INACTIVE);
    var product = stored.nativeProduct();
    try {
      var current = configuration.product(request.productId());
      var policy = configuration.policy(request.productId());
      validation.eligible(request, policy.policy(), current);
      if (!current.equals(product) || policy.revision() != a.policyRevision())
        submission.add(PRODUCT_CONFIGURATION_CHANGED);
      product = current;
      var pricing =
          InvestmentApplicationService.pricingOn(
              LocalDate.parse(request.requestedStartDate()), time.now(), time.timezone());
      var version =
          pricing == null
              ? null
              : InvestmentApplicationService.selectedVersion(
                  request, policy, rates.applicable(request.productId(), pricing), pricing);
      if (version == null) submission.add(RATE_SELECTION_UNAVAILABLE);
      if (!Objects.equals(version, a.rateVersion())) submission.add(RATE_SELECTION_CHANGED);
    } catch (InvestmentProductService.NotFound | PlatformApiDataValidationException e) {
      submission.add(PRODUCT_CONFIGURATION_CHANGED);
    }
    if (!InvestmentProductAccess.accountingBlockers(product).isEmpty())
      submission.add(NATIVE_ACCOUNTING_CONFIGURATION_INVALID);

    List<Blocker> sourceCheck = List.of();
    if (active) {
      try {
        sourceCheck =
            funding.assess(
                request, a.currencyCode(), product.currencyDigits(), product.currencyMultiple());
      } catch (PlatformApiDataValidationException | SavingsAccountNotFoundException e) {
        sourceCheck = List.of(MAIN_ACCOUNT_UNAVAILABLE);
      }
      sourceCheck.stream().filter(b -> b != INSUFFICIENT_AVAILABLE_FUNDS).forEach(submission::add);
    }

    var approval = new LinkedHashSet<>(submission);
    approval.add(NATIVE_ACCOUNT_MISSING);
    var prerequisites = contracting.getIfAvailable();
    approval.addAll(
        prerequisites == null
            ? List.of(CONTRACTING_PREREQUISITES_UNAVAILABLE)
            : prerequisites.blockers(a));
    var activation = new LinkedHashSet<>(approval);
    activation.add(NATIVE_APPROVAL_REQUIRED);
    activation.add(NATIVE_ACTIVATION_FUNDING_UNVERIFIED);
    activation.addAll(sourceCheck);
    return new Readiness(
        a.applicationId(),
        a.revision(),
        false,
        false,
        false,
        false,
        List.copyOf(submission),
        List.copyOf(approval),
        List.copyOf(activation));
  }
}
