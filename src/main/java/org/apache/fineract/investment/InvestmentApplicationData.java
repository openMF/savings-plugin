/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.math.BigDecimal;
import java.util.List;

public final class InvestmentApplicationData {
  private InvestmentApplicationData() {}

  public record Request(
      long clientId,
      long productId,
      BigDecimal investmentAmount,
      int termDays,
      String requestedStartDate,
      long fundingAccountId,
      InvestmentProductData.InterestPayoutMode interestPayoutMode,
      boolean capitalizationEnabled,
      boolean automaticReinvestment,
      int requestedReinvestmentCount,
      String simulationId,
      String requestKey) {}

  public enum Status {
    DRAFT
  }

  public enum FundingStatus {
    NOT_STARTED
  }

  public record Application(
      String applicationId,
      Request request,
      InvestmentProductData.InvestmentType investmentType,
      String currencyCode,
      long revision,
      Status applicationStatus,
      Long nativeFixedDepositAccountId,
      String nativeAccountStatus,
      long policyRevision,
      Long rateVersion,
      FundingStatus fundingStatus,
      String createdAtUtc,
      String updatedAtUtc) {}

  public enum Blocker {
    PRODUCT_POLICY_NOT_APPROVED,
    PRODUCT_CONFIGURATION_CHANGED,
    NATIVE_RATE_INTEGRATION_UNAVAILABLE,
    RATE_SELECTION_CHANGED,
    RATE_SELECTION_UNAVAILABLE,
    ACCOUNTING_READINESS_UNVERIFIED,
    NATIVE_ACCOUNTING_CONFIGURATION_INVALID,
    CUSTOMER_INACTIVE,
    CUSTOMER_COMPLIANCE_UNVERIFIED,
    MAIN_ACCOUNT_UNAVAILABLE,
    MAIN_ACCOUNT_DEBIT_RESTRICTED,
    MAIN_ACCOUNT_CURRENCY_MISMATCH,
    INSUFFICIENT_AVAILABLE_FUNDS,
    NATIVE_ACTIVATION_FUNDING_UNVERIFIED,
    NATIVE_ACCOUNT_MISSING,
    NATIVE_APPROVAL_REQUIRED,
    CONTRACTING_PREREQUISITES_UNAVAILABLE,
    BENEFICIARIES_REQUIRED,
    BENEFICIARY_ALLOCATION_INCOMPLETE,
    BENEFICIARY_SCHEMA_UNVERIFIED,
    CONTRACT_REQUIRED,
    CONTRACT_STALE,
    CONTRACT_TEMPLATE_UNAVAILABLE,
    SIGNATURE_VERIFICATION_UNAVAILABLE
  }

  public record Readiness(
      String applicationId,
      long applicationRevision,
      boolean readyForSubmission,
      boolean readyForApproval,
      boolean readyForActivation,
      boolean readyForFunding,
      List<Blocker> submissionBlockers,
      List<Blocker> approvalBlockers,
      List<Blocker> blockers) {}

  public record Audit(
      long id,
      String applicationId,
      String event,
      Status previousStatus,
      Status status,
      long actorId,
      String tenantIdentifier,
      String recordedAtUtc,
      String businessDate,
      long applicationRevision,
      long policyRevision,
      Long rateVersion,
      List<Blocker> blockers) {}

  public record Template(
      List<InvestmentProductData.InvestmentType> investmentTypes,
      List<InvestmentProductData.InterestPayoutMode> interestPayoutModes,
      boolean nativeSubmissionSupported,
      boolean approvalSupported,
      boolean activationSupported) {}

  static final class Conflict extends RuntimeException {
    Conflict(String code) {
      super(code);
    }
  }
}
