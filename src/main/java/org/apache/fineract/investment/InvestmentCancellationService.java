/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductJson.JSON;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentCancellationService {
  static final String EARLY = "EARLY_CANCELLATION";
  static final String NON_RENEWAL = "NON_RENEWAL";
  private static final String READ = "READ_INVESTMENT_CANCELLATION";
  private static final String REQUEST = "REQUEST_INVESTMENT_CANCELLATION";
  private static final String DECIDE = "APPROVE_INVESTMENT_CANCELLATION";
  private static final String CLOSURE = "CANCELLATION_CLOSURE";
  private static final String AUDIT = "READ_INVESTMENT_CANCELLATION_AUDIT";

  private final InvestmentServicingAccess servicing;
  private final InvestmentApplicationAccess applications;
  private final InvestmentPenaltyPolicyService policies;
  private final ObjectProvider<InvestmentCancellationQuote> quotes;
  private final InvestmentNativeEvidence nativeEvidence;
  private final InvestmentRenewalService renewals;
  private final InvestmentMaturityService maturity;
  private final JdbcTemplate jdbc;

  public record Preview(
      String applicationId,
      Long nativeAccountId,
      String currency,
      BigDecimal originalPrincipal,
      BigDecimal currentCyclePrincipal,
      Long elapsedDays,
      String businessDate,
      String maturityDate,
      InvestmentProductData.PenaltyMode mode,
      InvestmentPenaltyPolicyService.Revision policy,
      BigDecimal estimatedEarnedInterest,
      BigDecimal previouslyPostedInterest,
      BigDecimal interestPenalty,
      BigDecimal principalPenalty,
      BigDecimal observedPreviouslyWithheldTax,
      BigDecimal estimatedGrossSettlement,
      BigDecimal verifiedSettlementWithholding,
      BigDecimal estimatedNetSettlement,
      BigDecimal nativePrematureAmountEstimate,
      Long linkedMainAccountId,
      String mainAccountStatus,
      boolean requestEligible,
      boolean financialExecutionSupported,
      List<String> blockers) {}

  public record OptOut(
      String applicationId,
      Integer cycle,
      String maturityDate,
      String businessDate,
      String windowOpensOn,
      String cutoffDate,
      InvestmentPenaltyPolicyService.Revision noticePolicy,
      boolean requestEligible,
      List<String> blockers) {}

  public record ClosureEvidence(
      Long accountId,
      String status,
      String closedDate,
      List<InvestmentServicingData.Transfer> matchingTransfers,
      List<InvestmentServicingData.Transaction> withdrawalCandidates,
      boolean truncated,
      String attribution) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION')")
  public Preview preview(String id) {
    return preview(servicing.read(id, READ), true);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION')")
  public OptOut optOut(String id) {
    return optOut(servicing.read(id, READ));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','REQUEST_INVESTMENT_CANCELLATION')")
  public InvestmentServicingData.Observation request(String id, boolean optOut, String key) {
    var subject = optOut ? NON_RENEWAL : EARLY;
    return servicing.observe(
        new InvestmentServicingAccess.Request(id, REQUEST, subject, "REQUEST", key),
        context -> {
          var previous = servicing.latest(context, subject);
          if (previous != null && !previous.action().startsWith("REJECT_"))
            throw conflict("CANCELLATION_REQUEST_ALREADY_EXISTS");
          return eligibleAssessment(context, optOut);
        });
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','APPROVE_INVESTMENT_CANCELLATION')")
  public InvestmentServicingData.Observation decide(
      String id, boolean optOut, long requestId, boolean approve, String key) {
    if (requestId < 1)
      throw InvestmentProductValidation.invalid("requestId", "A positive request ID is required.");
    var subject = optOut ? NON_RENEWAL : EARLY;
    long actor = applications.authorize(DECIDE).id();
    return servicing.observe(
        new InvestmentServicingAccess.Request(
            id, DECIDE, subject, (approve ? "APPROVE_" : "REJECT_") + requestId, key),
        context -> {
          var previous = servicing.latest(context, subject);
          if (previous == null
              || previous.id() != requestId
              || !"REQUEST".equals(previous.action()))
            throw conflict("CANCELLATION_REQUEST_STALE_OR_DECIDED");
          if (previous.actorId() == actor)
            throw new AccessDeniedException("A separate decision maker is required.");
          return approve ? eligibleAssessment(context, optOut) : previous.assessment();
        });
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION_AUDIT')")
  public List<InvestmentServicingData.Observation> history(
      String id, boolean optOut, long after, int limit) {
    return servicing.history(id, optOut ? NON_RENEWAL : EARLY, AUDIT, after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION_AUDIT')")
  public ClosureEvidence closure(String id) {
    return closure(servicing.read(id, AUDIT));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','RECONCILE_INVESTMENT_SERVICING')")
  public InvestmentServicingData.Observation reconcile(String id, String key) {
    return servicing.observe(
        new InvestmentServicingAccess.Request(
            id, InvestmentMaturityService.RECONCILE, CLOSURE, "RECONCILE", key),
        this::closure);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION_AUDIT')")
  public List<InvestmentServicingData.Observation> closureHistory(
      String id, long after, int limit) {
    return servicing.history(id, CLOSURE, AUDIT, after, limit);
  }

  private ClosureEvidence closure(InvestmentServicingAccess.Context context) {
    var account = context.nativeAccount();
    if (account == null
        || !("PRE_MATURE_CLOSURE".equals(account.status()) && account.closedDate() != null))
      return new ClosureEvidence(
          account == null ? null : account.id(),
          account == null ? null : account.status(),
          null,
          List.of(),
          List.of(),
          false,
          "NO_NATIVE_PREMATURE_CLOSURE_OBSERVED");
    var candidates =
        nativeEvidence.transfers(
            context,
            AccountTransferType.ACCOUNT_TRANSFER,
            LocalDate.parse(account.closedDate()),
            0,
            101);
    var matching =
        candidates.stream()
            .limit(100)
            .filter(transfer -> account.closedDate().equals(transfer.date()))
            .toList();
    var withdrawals =
        nativeEvidence.closureWithdrawals(account.id(), LocalDate.parse(account.closedDate()), 101);
    return new ClosureEvidence(
        account.id(),
        account.status(),
        account.closedDate(),
        matching,
        withdrawals.stream().limit(100).toList(),
        candidates.size() > 100 || withdrawals.size() > 100,
        "NATIVE_CLOSURE_OBSERVED_ATTRIBUTION_REQUIRED");
  }

  private Object eligibleAssessment(InvestmentServicingAccess.Context context, boolean optOut) {
    if (optOut) {
      var assessment = optOut(context);
      if (assessment.requestEligible()) return assessment;
    } else {
      var assessment = preview(context, false);
      if (assessment.requestEligible()) return assessment;
    }
    throw conflict(optOut ? "NON_RENEWAL_INELIGIBLE" : "EARLY_CANCELLATION_INELIGIBLE");
  }

  private Preview preview(InvestmentServicingAccess.Context context, boolean includeQuote) {
    var a = context.application();
    var account = context.nativeAccount();
    var day = context.businessDate();
    var blockers = new ArrayList<>(context.blockers());
    var terms = terms(context);
    var mode = terms == null ? null : terms.penaltyMode();
    boolean early = early(context);
    Long elapsed =
        account == null || account.activationDate() == null || day == null
            ? null
            : ChronoUnit.DAYS.between(LocalDate.parse(account.activationDate()), day);
    var revision = resolvePenalty(context, mode, terms);
    boolean policySupported = mode != null;
    if (terms == null || !Boolean.TRUE.equals(terms.earlyCancellationAllowed())) {
      blockers.add("EARLY_CANCELLATION_DISABLED_OR_UNVERIFIED");
      policySupported = false;
    }
    if (mode == InvestmentProductData.PenaltyMode.VERSIONED_REFERENCE
        && (revision == null
            || account == null
            || !supportedTerm(context, revision.definition()))) {
      blockers.add("EFFECTIVE_PENALTY_REVISION_OR_TERM_UNAVAILABLE");
      policySupported = false;
    }
    if (!early) blockers.add("NO_VERIFIED_ACTIVE_FUNDED_ACCOUNT_BEFORE_MATURITY");
    if (context.blockers().contains("NATIVE_AUTOMATIC_MATURITY_INSTRUCTION_CONFIGURED"))
      blockers.add("NATIVE_MATURITY_INSTRUCTIONS_REQUIRE_RECONCILIATION");
    var quote = includeQuote && early ? quote(context, blockers) : null;
    var grossInterest = quote == null ? null : quote.earnedInterest();
    var product = context.draft().nativeProduct();
    var currency =
        new MonetaryCurrency(
            a.currencyCode(), product.currencyDigits(), product.currencyMultiple());
    BigDecimal interestPenalty = null;
    BigDecimal principalPenalty = null;
    BigDecimal grossSettlement = null;
    if (early && policySupported) {
      var nativePenalty = nativeEvidence.penalty(account.id());
      switch (mode) {
        case NONE -> {
          interestPenalty = Money.zero(currency).getAmount();
          principalPenalty = interestPenalty;
          if (nativePenalty == null
              || nativePenalty.applicable()
              || (quote != null && quote.nativeInterestReduction().signum() != 0))
            blockers.add("NATIVE_PENALTY_CONFIGURATION_CONFLICT");
        }
        case NATIVE -> {
          principalPenalty = Money.zero(currency).getAmount();
          if (quote != null && quote.nativeInterestReduction().signum() >= 0)
            interestPenalty = quote.nativeInterestReduction();
          if (nativePenalty == null
              || !nativePenalty.applicable()
              || nativePenalty.interest() == null
              || nativePenalty.interest().signum() < 0
              || nativePenalty.interestOnType() == null) {
            policySupported = false;
            blockers.add("NATIVE_PENALTY_CONFIGURATION_UNVERIFIED");
          }
        }
        case VERSIONED_REFERENCE -> {
          var penalty =
              InvestmentPenaltyPolicyService.calculate(
                  revision.definition(), elapsed, account.principal(), grossInterest, currency);
          interestPenalty = penalty.interest();
          principalPenalty = penalty.principal();
          blockers.add("VERSIONED_PENALTY_NATIVE_EQUIVALENCE_UNVERIFIED");
          if (principalPenalty.signum() > 0) blockers.add("NATIVE_PRINCIPAL_PENALTY_UNSUPPORTED");
        }
      }
      if (grossInterest != null
          && interestPenalty != null
          && principalPenalty != null
          && !account.transfersInterest()
          && a.request().interestPayoutMode()
              == InvestmentProductData.InterestPayoutMode.AT_MATURITY) {
        grossSettlement =
            Money.of(
                    currency,
                    account
                        .principal()
                        .add(grossInterest)
                        .subtract(interestPenalty)
                        .subtract(principalPenalty))
                .getAmount();
      }
    }
    var destinationStatus = includeQuote ? maturity.destination(context) : null;
    blockers.addAll(
        List.of("CLOSURE_TRANSFER_ATTRIBUTION_UNVERIFIED", "SETTLEMENT_WITHHOLDING_UNVERIFIED"));
    if (destinationStatus != null) blockers.add(destinationStatus);
    var original =
        context.cycle() != null
                && context.cycle().number() == 0
                && account != null
                && account.initialFundingObserved()
            ? account.principal()
            : null;
    return new Preview(
        a.applicationId(),
        account == null ? null : account.id(),
        a.currencyCode(),
        original,
        account == null ? null : account.principal(),
        elapsed,
        Objects.toString(day, null),
        account == null ? null : account.maturityDate(),
        mode,
        revision,
        grossInterest,
        account == null ? null : account.interestPostedToDate(),
        interestPenalty,
        principalPenalty,
        account == null ? null : account.withholdingPostedToDate(),
        grossSettlement,
        null,
        null,
        quote == null ? null : quote.nativePrematureAmount(),
        context.cycle() == null ? null : context.cycle().mainAccountId(),
        destinationStatus,
        early
            && policySupported
            && !context.blockers().contains("CUSTOMER_INACTIVE")
            && !context.blockers().contains("NATIVE_AUTOMATIC_MATURITY_INSTRUCTION_CONFIGURED"),
        false,
        List.copyOf(blockers));
  }

  private InvestmentCancellationQuote.Quote quote(
      InvestmentServicingAccess.Context context, List<String> blockers) {
    try {
      var calculator = quotes.getIfAvailable();
      if (calculator == null) {
        blockers.add("NATIVE_PREMATURE_QUOTE_UNSUPPORTED_BY_RUNTIME");
        return null;
      }
      var quote = calculator.calculate(context);
      if (quote == null) blockers.add("NATIVE_PREMATURE_AMOUNT_UNAVAILABLE");
      return quote;
    } catch (AccessDeniedException
        | org.apache.fineract.infrastructure.security.exception.NoAuthorizationException e) {
      blockers.add("NATIVE_FIXED_DEPOSIT_READ_PERMISSION_REQUIRED");
      return null;
    }
  }

  private InvestmentPenaltyPolicyService.Revision resolvePenalty(
      InvestmentServicingAccess.Context context,
      InvestmentProductData.PenaltyMode mode,
      InvestmentProductData.Policy terms) {
    if (mode != InvestmentProductData.PenaltyMode.VERSIONED_REFERENCE
        || terms.cancellationPolicyReference() == null) return null;
    var reference = terms.cancellationPolicyReference();
    if (InvestmentPenaltyPolicyService.NON_RENEWAL.equals(reference.policyCode())) return null;
    return policies.effective(
        servicing.tenant(),
        context.application().request().productId(),
        reference.policyCode(),
        reference.revision(),
        context.businessDate());
  }

  private OptOut optOut(InvestmentServicingAccess.Context context) {
    var account = context.nativeAccount();
    var day = context.businessDate();
    var maturity =
        account == null || account.maturityDate() == null
            ? null
            : LocalDate.parse(account.maturityDate());
    var renewal = renewals.assess(context);
    var policy =
        policies.effective(
            servicing.tenant(),
            context.application().request().productId(),
            InvestmentPenaltyPolicyService.NON_RENEWAL,
            null,
            day);
    var blockers = new ArrayList<String>();
    if (!early(context) || context.blockers().contains("CUSTOMER_INACTIVE"))
      blockers.add("NO_VERIFIED_ACTIVE_FUNDED_ACCOUNT_BEFORE_MATURITY");
    if (!renewal.penaltyFreeNonRenewalConfigured()
        || !List.of(
                InvestmentRenewalService.Mode.PRINCIPAL_ONLY,
                InvestmentRenewalService.Mode.PRINCIPAL_AND_INTEREST)
            .contains(renewal.mode())
        || renewal.remainingRenewals() == null
        || renewal.remainingRenewals() < 1)
      blockers.add("NO_VERIFIED_UPCOMING_RENEWAL_SUPPORTING_NON_RENEWAL");
    if (context.blockers().contains("NATIVE_AUTOMATIC_MATURITY_INSTRUCTION_CONFIGURED")
        || (account != null
            && !List.of("INVALID", "WITHDRAW_DEPOSIT").contains(account.closureInstruction())))
      blockers.add("NATIVE_MATURITY_INSTRUCTION_CHANGE_UNVERIFIED");
    if (policy == null) blockers.add("APPROVED_NON_RENEWAL_NOTICE_UNAVAILABLE");
    LocalDate opens =
        maturity == null || policy == null
            ? null
            : maturity.minusDays(policy.definition().noticeDays());
    LocalDate cutoff = maturity == null ? null : maturity.minusDays(1);
    if (opens != null
        && day != null
        && !withinNotice(day, maturity, policy.definition().noticeDays()))
      blockers.add("OUTSIDE_NON_RENEWAL_NOTICE_WINDOW");
    return new OptOut(
        context.application().applicationId(),
        context.cycle() == null ? null : context.cycle().number(),
        Objects.toString(maturity, null),
        Objects.toString(day, null),
        Objects.toString(opens, null),
        Objects.toString(cutoff, null),
        policy,
        blockers.isEmpty(),
        List.copyOf(blockers));
  }

  static boolean withinNotice(LocalDate day, LocalDate maturity, int noticeDays) {
    return !day.isBefore(maturity.minusDays(noticeDays)) && day.isBefore(maturity);
  }

  static boolean early(InvestmentServicingAccess.Context context) {
    var account = context.nativeAccount();
    var cycle = context.cycle();
    var date = context.businessDate();
    return account != null
        && cycle != null
        && account.initialFundingObserved()
        && "ACTIVE".equals(account.status())
        && account.closedDate() == null
        && date != null
        && account.activationDate() != null
        && account.maturityDate() != null
        && Objects.equals(cycle.expectedMaturityDate(), account.maturityDate())
        && date.isAfter(LocalDate.parse(account.activationDate()))
        && date.isBefore(LocalDate.parse(account.maturityDate()));
  }

  private static boolean supportedTerm(
      InvestmentServicingAccess.Context context, InvestmentPenaltyPolicyService.Definition d) {
    var account = context.nativeAccount();
    return account.activationDate() != null
        && account.maturityDate() != null
        && ChronoUnit.DAYS.between(
                LocalDate.parse(account.activationDate()), LocalDate.parse(account.maturityDate()))
            == d.termDays()
        && context.application().request().termDays() == d.termDays();
  }

  private InvestmentProductData.Policy terms(InvestmentServicingAccess.Context context) {
    var a = context.application();
    var cycle = context.cycle();
    var rows =
        jdbc.queryForList(
            """
        SELECT new_json FROM m_investment_product_policy_audit WHERE product_id=? AND revision=?
        """,
            String.class,
            a.request().productId(),
            cycle == null ? a.policyRevision() : cycle.policyRevision());
    return rows.size() == 1
        ? JSON.fromJson(rows.getFirst(), InvestmentProductData.Policy.class)
        : null;
  }

  private static InvestmentApplicationData.Conflict conflict(String code) {
    return new InvestmentApplicationData.Conflict(code);
  }
}
