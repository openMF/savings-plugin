/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import com.google.gson.JsonElement;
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

  /** DRAFT is editable; PENDING_AUTHORIZATION is frozen; ACTIVE has a funded native account. */
  public enum Status {
    DRAFT,
    PENDING_AUTHORIZATION,
    ACTIVE
  }

  public enum FundingStatus {
    NOT_STARTED,
    FUNDED
  }

  /** What an independent authorizer attests to, because no system source can prove it. */
  public enum Confirmation {
    CUSTOMER_COMPLIANCE,
    BENEFICIARY_REVIEW,
    CONTRACT_SIGNATURE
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
      BigDecimal annualRatePercent,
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
    SIGNATURE_VERIFICATION_UNAVAILABLE,
    CONTRACT_DOCUMENT_REQUIRED,
    START_DATE_PASSED,
    START_DATE_NOT_REACHED,
    FUNDING_CLEARING_ACCOUNT_MISSING,
    MAIN_ACCOUNT_ACCOUNTING_INVALID,
    SUBMISSION_REQUIRED,
    INDEPENDENT_AUTHORIZER_REQUIRED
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
      List<Blocker> blockers,
      List<Confirmation> requiredConfirmations) {}

  /** Stage of an investment: the application until it is opened, then its native account. */
  public enum Lifecycle {
    DRAFT,
    PENDING_AUTHORIZATION,
    ACTIVE,
    MATURED,
    CLOSED
  }

  /** One investment of a customer portfolio. Native fields are absent until it is opened. */
  public record Investment(
      String applicationId,
      long clientId,
      long productId,
      String productName,
      InvestmentProductData.InvestmentType investmentType,
      Lifecycle lifecycle,
      Status applicationStatus,
      FundingStatus fundingStatus,
      long revision,
      String currencyCode,
      int currencyDigits,
      BigDecimal principal,
      BigDecimal annualRatePercent,
      int termDays,
      String requestedStartDate,
      String openingDate,
      String maturityDate,
      long mainAccountId,
      String mainAccountNo,
      Long nativeAccountId,
      String nativeAccountNo,
      String nativeAccountStatus,
      Long fundingTransferId,
      String createdAtUtc,
      String updatedAtUtc,
      String submittedAtUtc,
      String authorizedAtUtc) {}

  public record ProductOption(long productId, String productName) {}

  /** {@code products} covers everything in scope, so a client can offer it as a filter. */
  public record Page(
      long totalFilteredRecords, List<Investment> pageItems, List<ProductOption> products) {}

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
      List<Blocker> blockers,
      JsonElement detail) {}

  public record Template(
      List<InvestmentProductData.InvestmentType> investmentTypes,
      List<InvestmentProductData.InterestPayoutMode> interestPayoutModes,
      boolean nativeSubmissionSupported,
      boolean approvalSupported,
      boolean activationSupported) {}

  static class Conflict extends RuntimeException {
    Conflict(String code) {
      super(code);
    }
  }

  /** A transition refused by the authoritative checks, with every open prerequisite. */
  static final class Blocked extends Conflict {
    final List<Blocker> blockers;

    Blocked(String code, List<Blocker> blockers) {
      super(code);
      this.blockers = List.copyOf(blockers);
    }
  }
}
