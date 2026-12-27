/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** Relationship metadata only; a Main designation does not authorize a financial command. */
public final class MainAccountData {
  private MainAccountData() {}

  public record Relationship(
      long clientId,
      long savingsAccountId,
      long savingsProductId,
      long policyVersion,
      int nativeStatus,
      boolean active) {}

  /** Why an account cannot be linked, or what it still needs before it can fund anything. */
  public enum Reason {
    ACCOUNT_CLOSED,
    ACCOUNT_RETIRED,
    GROUP_ACCOUNT,
    PRODUCT_NOT_CONFIGURED,
    PRODUCT_POLICY_NOT_EFFECTIVE,
    PRODUCT_NOT_FOR_MAIN_ACCOUNTS,
    PRODUCT_SETTINGS_CHANGED,
    ACCOUNT_SETTINGS_DIFFER,
    INTEREST_MODE_UNSUPPORTED,
    BALANCE_ABOVE_MAXIMUM,
    ANOTHER_ACCOUNT_OF_PRODUCT_OPEN,
    MAIN_ACCOUNT_ALREADY_LINKED,
    ACCOUNT_NOT_ACTIVE,
    ACCOUNT_BLOCKED,
    DEBITS_BLOCKED
  }

  /** Balances are absent when the user may not read savings accounts. */
  public record Candidate(
      long savingsAccountId,
      String accountNo,
      long savingsProductId,
      String productName,
      String currencyCode,
      String status,
      BigDecimal accountBalance,
      BigDecimal availableBalance,
      boolean linked,
      boolean linkable,
      boolean requiresAdoption,
      List<Reason> linkBlockers,
      List<Reason> fundingBlockers) {}

  public record Candidates(
      long clientId,
      Long mainAccountId,
      boolean linkingPermitted,
      boolean balancesPermitted,
      List<Candidate> accounts) {}

  public record Audit(
      long id,
      long clientId,
      long savingsAccountId,
      long savingsProductId,
      long policyVersion,
      String action,
      long actorId,
      String tenantIdentifier,
      LocalDateTime recordedAt) {}

  public record Capabilities(
      boolean mainAccountRelationships,
      boolean guaranteedAccountCreation,
      boolean guaranteeAllocation,
      boolean guaranteeRelease,
      boolean loanDisbursementRouting,
      boolean paymentReferenceProvider,
      List<String> blockers) {}

  public static Capabilities capabilities() {
    return new Capabilities(
        true,
        false,
        false,
        false,
        false,
        false,
        List.of(
            "GUARANTEE_ALLOCATION_AND_RELEASE_RULES_UNAPPROVED",
            "LOAN_LIFECYCLE_AND_DISBURSEMENT_ROUTING_RULES_UNAPPROVED",
            "NATIVE_ADJUSTMENT_AND_REVERSAL_HAVE_NO_VALIDATION_EVENT",
            "FREEZING_LIFECYCLE_AND_COMPLETE_NATIVE_COVERAGE_UNVERIFIED",
            "PAYMENT_REFERENCE_PROVIDER_AND_FORMAT_UNAPPROVED"));
  }
}
