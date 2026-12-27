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

/**
 * Assesses an application against the current configuration, customer, Main Account and contract.
 * It is a read-time answer for the user; submission and authorization run the same assessment again
 * under their locks.
 */
@Component
@RequiredArgsConstructor
class InvestmentReadinessService {
  private final InvestmentApplicationAccess applications;
  private final InvestmentSimulationAccess configuration;
  private final InvestmentApplicationValidation validation;
  private final InvestmentFundingAssessment funding;
  private final InvestmentRateService rates;
  private final InvestmentRateTime time;
  private final InvestmentOpeningChecks checks;
  private final ObjectProvider<InvestmentContractingPrerequisites> contracting;

  Readiness assess(
      InvestmentApplicationAccess.Stored stored, InvestmentApplicationAccess.Actor actor) {
    var a = stored.application();
    if (a.applicationStatus() == Status.ACTIVE)
      return new Readiness(
          a.applicationId(),
          a.revision(),
          false,
          false,
          false,
          false,
          List.of(),
          List.of(),
          List.of(),
          List.of());
    var request = a.request();
    boolean active = applications.activeClient(request.clientId(), actor, false);
    var submission = new LinkedHashSet<Blocker>();
    if (!active) submission.add(CUSTOMER_INACTIVE);
    var identity = checks.identityVerified(request.clientId());
    if (Boolean.FALSE.equals(identity)) submission.add(CUSTOMER_COMPLIANCE_UNVERIFIED);
    var start = LocalDate.parse(request.requestedStartDate());
    var today = InvestmentServicingAccess.businessDate();
    if (today == null || start.isBefore(today)) submission.add(START_DATE_PASSED);
    var product = stored.nativeProduct();
    try {
      var current = configuration.product(request.productId());
      var policy = configuration.policy(request.productId());
      validation.eligible(request, policy.policy(), current);
      if (!current.equals(product) || policy.revision() != a.policyRevision())
        submission.add(PRODUCT_CONFIGURATION_CHANGED);
      product = current;
      var pricing = InvestmentApplicationService.pricingOn(start, time.now(), time.timezone());
      var rate = pricing == null ? null : rates.applicable(request.productId(), pricing);
      if (!checks.policyApproved(policy, request.productId(), rate))
        submission.add(PRODUCT_POLICY_NOT_APPROVED);
      var selection = InvestmentApplicationService.selected(request, policy, rate, pricing);
      if (selection == null)
        submission.addAll(List.of(NATIVE_RATE_INTEGRATION_UNAVAILABLE, RATE_SELECTION_UNAVAILABLE));
      if (!Objects.equals(selection == null ? null : selection.version(), a.rateVersion())
          || a.annualRatePercent() == null
          || (selection != null
              && a.annualRatePercent().compareTo(selection.annualRatePercent()) != 0))
        submission.add(RATE_SELECTION_CHANGED);
    } catch (InvestmentProductService.NotFound | PlatformApiDataValidationException e) {
      submission.addAll(List.of(PRODUCT_POLICY_NOT_APPROVED, PRODUCT_CONFIGURATION_CHANGED));
    }
    if (!InvestmentProductAccess.accountingBlockers(product).isEmpty())
      submission.add(NATIVE_ACCOUNTING_CONFIGURATION_INVALID);
    submission.addAll(checks.fundingAccounting(request.fundingAccountId()));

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
    var prerequisites = contracting.getIfAvailable();
    submission.addAll(
        prerequisites == null
            ? List.of(CONTRACTING_PREREQUISITES_UNAVAILABLE)
            : prerequisites.blockers(a));

    // Funds are required when the investment is authorized, not while it is being prepared.
    var approval = new LinkedHashSet<>(submission);
    approval.addAll(sourceCheck);
    boolean draft = a.applicationStatus() == Status.DRAFT;
    if (draft) approval.add(SUBMISSION_REQUIRED);
    if (today != null && start.isAfter(today)) approval.add(START_DATE_NOT_REACHED);
    if (applications.contributed(a.applicationId(), actor.id()))
      approval.add(INDEPENDENT_AUTHORIZER_REQUIRED);
    // The authorization itself creates, approves, activates and funds the native account.
    var activation = new LinkedHashSet<>(approval);
    activation.addAll(List.of(NATIVE_ACCOUNT_MISSING, NATIVE_APPROVAL_REQUIRED));
    return new Readiness(
        a.applicationId(),
        a.revision(),
        draft && submission.isEmpty(),
        !draft && approval.isEmpty(),
        false,
        false,
        List.copyOf(submission),
        List.copyOf(approval),
        List.copyOf(activation),
        identity == null
            ? List.of(Confirmation.values())
            : List.of(Confirmation.BENEFICIARY_REVIEW, Confirmation.CONTRACT_SIGNATURE));
  }
}
