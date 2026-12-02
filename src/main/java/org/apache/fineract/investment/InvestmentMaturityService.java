/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepositoryWrapper;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountBlockedException;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountCreditsBlockedException;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.savings.productpolicy.MainAccountService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentMaturityService {
  public static final String READ = "READ_INVESTMENT_MATURITY";
  public static final String RECONCILE = "RECONCILE_INVESTMENT_SERVICING";
  public static final String AUDIT = "READ_INVESTMENT_SETTLEMENT_AUDIT";
  private static final String SUBJECT = "MATURITY";
  private static final int EVIDENCE_LIMIT = 20;

  private final InvestmentServicingAccess access;
  private final InvestmentRenewalService renewals;
  private final InvestmentNativeEvidence evidence;
  private final MainAccountService mainAccounts;
  private final SavingsAccountRepositoryWrapper accounts;

  public enum Decision {
    RENEW,
    SETTLE_TO_MAIN_ACCOUNT,
    REVIEW_REQUIRED,
    BLOCKED
  }

  public record Status(
      String applicationId,
      String businessDate,
      String nativeMaturityDate,
      String nativeStatus,
      String maturityStatus,
      String closureStatus,
      Decision proposedPath,
      Decision decision,
      boolean financialExecutionSupported,
      List<String> blockers) {}

  public record SettlementPreview(
      Status status,
      String currency,
      Long approvedDestinationAccountId,
      BigDecimal observedFundedPrincipal,
      BigDecimal observedInterestPosted,
      BigDecimal observedWithholding,
      BigDecimal netEligibleInterest,
      BigDecimal netSettlementAmount,
      String destinationStatus) {}

  public record Reconciliation(
      Status status,
      InvestmentServicingData.Account nativeAccount,
      InvestmentRenewalService.Assessment renewal,
      List<InvestmentServicingData.Transaction> interestEvidence,
      List<InvestmentServicingData.Transfer> maturityTransferCandidates,
      boolean interestEvidenceTruncated,
      boolean transferEvidenceTruncated,
      String settlementEvidenceStatus) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_MATURITY')")
  public Status status(String id) {
    var context = access.read(id, READ);
    return status(context, renewals.assess(context));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_MATURITY')")
  public SettlementPreview preview(String id) {
    var context = access.read(id, READ);
    var status = status(context, renewals.assess(context));
    var account = context.nativeAccount();
    return new SettlementPreview(
        status,
        context.application().currencyCode(),
        context.cycle() == null ? null : context.cycle().mainAccountId(),
        account == null || !account.initialFundingObserved() ? null : account.principal(),
        account == null ? null : account.interestPostedToDate(),
        account == null ? null : account.withholdingPostedToDate(),
        null,
        null,
        destination(context));
  }

  private String destination(InvestmentServicingAccess.Context context) {
    var cycle = context.cycle();
    if (cycle == null) return "APPROVED_MAIN_ACCOUNT_UNAVAILABLE";
    var a = context.application();
    try {
      var relationship = mainAccounts.get(a.request().clientId());
      if (relationship == null) return "MAIN_ACCOUNT_UNAVAILABLE";
      if (relationship.savingsAccountId() != cycle.mainAccountId()) return "MAIN_ACCOUNT_CHANGED";
      if (!relationship.active()) return "MAIN_ACCOUNT_CREDIT_RESTRICTED";
      var target = accounts.findOneWithNotFoundDetection(relationship.savingsAccountId());
      if (!Long.valueOf(a.request().clientId()).equals(target.clientId())
          || target.groupId() != null
          || target.depositAccountType() != DepositAccountType.SAVINGS_DEPOSIT)
        return "MAIN_ACCOUNT_UNAVAILABLE";
      if (!a.currencyCode().equals(target.getCurrency().getCode())
          || target.getCurrency().getDigitsAfterDecimal()
              != context.draft().nativeProduct().currencyDigits())
        return "MAIN_ACCOUNT_CURRENCY_MISMATCH";
      if (!target.isActive()
          || !target.allowDeposit()
          || context.businessDate() == null
          || target.getActivationDate() == null
          || target.getActivationDate().isAfter(context.businessDate()))
        return "MAIN_ACCOUNT_CREDIT_RESTRICTED";
      target.validateForAccountBlock();
      target.validateForCreditBlock();
      return "MAIN_ACCOUNT_NATIVE_CREDIT_CHECKS_PASSED_POLICY_PENDING";
    } catch (SavingsAccountBlockedException | SavingsAccountCreditsBlockedException e) {
      return "MAIN_ACCOUNT_CREDIT_RESTRICTED";
    } catch (SavingsAccountNotFoundException | PlatformApiDataValidationException e) {
      return "MAIN_ACCOUNT_UNAVAILABLE";
    } catch (AccessDeniedException e) {
      return "MAIN_ACCOUNT_VERIFICATION_PERMISSION_REQUIRED";
    }
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_SETTLEMENT_AUDIT')")
  public List<InvestmentServicingData.Observation> history(String id, long after, int limit) {
    return access.history(id, SUBJECT, AUDIT, after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_SETTLEMENT_AUDIT')")
  public List<InvestmentServicingData.Transfer> transfers(String id, long after, int limit) {
    var context = access.read(id, AUDIT);
    InvestmentApplicationAccess.page(after, limit);
    return transferCandidates(context, after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','RECONCILE_INVESTMENT_SERVICING')")
  public InvestmentServicingData.Observation reconcile(String id, String key) {
    return observe(id, RECONCILE, "RECONCILE", key);
  }

  InvestmentServicingData.Observation scheduledReconcile(
      String id, String key, int cycle, long revision) {
    return access.observe(
        new InvestmentServicingAccess.Request(
            id,
            InvestmentServicingJobConfig.RUN,
            SUBJECT,
            "SCHEDULED_RECONCILE",
            key,
            cycle,
            revision),
        this::reconciliation);
  }

  private InvestmentServicingData.Observation observe(
      String id, String permission, String action, String key) {
    return access.observe(
        new InvestmentServicingAccess.Request(id, permission, SUBJECT, action, key),
        this::reconciliation);
  }

  private Reconciliation reconciliation(InvestmentServicingAccess.Context context) {
    var renewal = renewals.assess(context);
    var status = status(context, renewal);
    var account = context.nativeAccount();
    var interest =
        account == null
            ? List.<InvestmentServicingData.Transaction>of()
            : evidence.interest(account.id(), 0, EVIDENCE_LIMIT + 1);
    var transfers = transferCandidates(context, 0, EVIDENCE_LIMIT + 1);
    return new Reconciliation(
        status,
        account,
        renewal,
        interest.stream().limit(EVIDENCE_LIMIT).toList(),
        transfers.stream().limit(EVIDENCE_LIMIT).toList(),
        interest.size() > EVIDENCE_LIMIT,
        transfers.size() > EVIDENCE_LIMIT,
        transfers.stream().anyMatch(InvestmentServicingData.Transfer::effective)
            ? "NATIVE_TRANSFER_LEGS_OBSERVED_ATTRIBUTION_REQUIRED"
            : "NO_EFFECTIVE_MATCHING_TRANSFER_OBSERVED");
  }

  private List<InvestmentServicingData.Transfer> transferCandidates(
      InvestmentServicingAccess.Context context, long after, int limit) {
    if (context.nativeAccount() == null || context.nativeAccount().maturityDate() == null)
      return List.of();
    return evidence.transfers(
        context,
        AccountTransferType.ACCOUNT_TRANSFER,
        LocalDate.parse(context.nativeAccount().maturityDate()),
        after,
        limit);
  }

  private Status status(
      InvestmentServicingAccess.Context context, InvestmentRenewalService.Assessment renewal) {
    var blockers = new ArrayList<>(context.blockers());
    var account = context.nativeAccount();
    String maturity = account == null ? null : account.maturityDate();
    var businessDate = context.businessDate();
    boolean due =
        maturity != null
            && businessDate != null
            && !LocalDate.parse(maturity).isAfter(businessDate);
    String nativeStatus = account == null ? null : account.status();
    boolean closed = "CLOSED".equals(nativeStatus);
    boolean premature = "PRE_MATURE_CLOSURE".equals(nativeStatus);
    boolean nativeInstruction =
        account != null
            && List.of(
                    "TRANSFER_TO_SAVINGS",
                    "REINVEST_PRINCIPAL_AND_INTEREST",
                    "REINVEST_PRINCIPAL_ONLY")
                .contains(account.closureInstruction());
    Decision candidate = Decision.BLOCKED;
    if (maturity == null) blockers.add("NATIVE_MATURITY_DATE_UNAVAILABLE");
    else if (businessDate != null && !due) blockers.add("MATURITY_NOT_DUE");
    if (closed || premature || nativeInstruction) {
      candidate = Decision.REVIEW_REQUIRED;
      blockers.add("NATIVE_MATURITY_OUTCOME_REQUIRES_RECONCILIATION");
    } else if (due
        && account.initialFundingObserved()
        && List.of("ACTIVE", "MATURED").contains(nativeStatus)
        && Objects.equals(context.cycle().expectedMaturityDate(), maturity)) {
      candidate = proposedPath(renewal);
    }
    if (candidate == Decision.RENEW) blockers.addAll(renewal.blockers());
    blockers.add("NORMAL_MATURITY_NET_SETTLEMENT_UNVERIFIED");
    blockers.add("MAIN_ACCOUNT_CREDIT_POLICY_UNVERIFIED");
    if (!evidence.transferClearingAccountPresent())
      blockers.add("NATIVE_SAVINGS_TRANSFER_CLEARING_GL_UNVERIFIED");
    if (context.application().request().interestPayoutMode()
        == InvestmentProductData.InterestPayoutMode.MONTHLY)
      blockers.add("CEDE_PRIOR_NET_PAYOUT_ATTRIBUTION_UNVERIFIED");
    return new Status(
        context.application().applicationId(),
        Objects.toString(businessDate, null),
        maturity,
        nativeStatus,
        maturity == null || businessDate == null ? "UNVERIFIED" : due ? "DUE" : "NOT_DUE",
        closed ? "NATIVE_CLOSED" : premature ? "NATIVE_PREMATURE_CLOSURE" : "UNVERIFIED",
        candidate,
        candidate == Decision.REVIEW_REQUIRED ? candidate : Decision.BLOCKED,
        false,
        blockers.stream().distinct().toList());
  }

  static Decision proposedPath(InvestmentRenewalService.Assessment renewal) {
    return switch (renewal.mode()) {
      case NONE ->
          renewal.penaltyFreeNonRenewalConfigured()
              ? Decision.SETTLE_TO_MAIN_ACCOUNT
              : Decision.REVIEW_REQUIRED;
      case UNVERIFIED -> Decision.REVIEW_REQUIRED;
      case PRINCIPAL_ONLY, PRINCIPAL_AND_INTEREST -> {
        var remaining = renewal.remainingRenewals();
        yield remaining == null
            ? Decision.REVIEW_REQUIRED
            : remaining > 0
                ? Decision.RENEW
                : renewal.penaltyFreeNonRenewalConfigured()
                    ? Decision.SETTLE_TO_MAIN_ACCOUNT
                    : Decision.REVIEW_REQUIRED;
      }
    };
  }
}
