/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductJson.JSON;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentRenewalService {
  public static final String READ = "READ_INVESTMENT_RENEWAL";
  public static final String MANAGE = "MANAGE_INVESTMENT_RENEWAL";
  public static final String AUDIT = "READ_INVESTMENT_RENEWAL_AUDIT";
  private static final String SUBJECT = "RENEWAL";

  private final InvestmentServicingAccess access;
  private final JdbcTemplate jdbc;
  private final InvestmentSimulationAccess configuration;
  private final InvestmentApplicationValidation validation;
  private final InvestmentRateService rates;
  private final InvestmentRateTime time;

  public enum Mode {
    NONE,
    PRINCIPAL_ONLY,
    PRINCIPAL_AND_INTEREST,
    UNVERIFIED
  }

  public record Rate(
      BigDecimal principal,
      long policyRevision,
      long rateVersion,
      String evaluatedAt,
      String effectiveInstant,
      BigDecimal annualRatePercent,
      InvestmentRateData.AmountBand amountBand,
      InvestmentRateData.TermBand termBand) {}

  public record Assessment(
      String applicationId,
      Integer currentCycle,
      Integer maximumRenewals,
      Integer remainingRenewals,
      String nextRenewalDate,
      String dueStatus,
      Mode mode,
      Long currentRateVersion,
      Rate ratePreview,
      boolean financialExecutionSupported,
      boolean penaltyFreeNonRenewalConfigured,
      InvestmentServicingData.Cycle lineage,
      List<String> blockers) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_RENEWAL')")
  public Assessment current(String id) {
    return assess(access.read(id, READ));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','MANAGE_INVESTMENT_RENEWAL')")
  public InvestmentServicingData.Observation prepare(String id, String key) {
    return access.observe(
        new InvestmentServicingAccess.Request(id, MANAGE, SUBJECT, "PREPARE", key), this::assess);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_RENEWAL_AUDIT')")
  public List<InvestmentServicingData.Observation> history(String id, long after, int limit) {
    return access.history(id, SUBJECT, AUDIT, after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_RENEWAL_AUDIT')")
  public List<InvestmentServicingData.Cycle> cycles(String id, int after, int limit) {
    return access.cycles(id, AUDIT, after, limit);
  }

  Assessment assess(InvestmentServicingAccess.Context context) {
    var a = context.application();
    var request = a.request();
    var cycle = context.cycle();
    var nativeAccount = context.nativeAccount();
    var blockers = new ArrayList<>(context.blockers());
    var terms = terms(a);
    var mode = mode(request, terms);
    var maximum = limit(request, terms);
    Integer completed = verifiedCycle(context, blockers);
    Integer remaining =
        maximum == null || completed == null ? null : Math.max(0, maximum - completed);
    var optOut = access.latest(context, InvestmentCancellationService.NON_RENEWAL);
    if (optOut != null && optOut.action().startsWith("APPROVE_")) {
      mode = Mode.NONE;
      remaining = 0;
      blockers.add("RENEWAL_OPT_OUT_APPROVED");
    }
    if (terms == null) blockers.add("ORIGINAL_POLICY_REVISION_UNAVAILABLE");
    if (mode == Mode.UNVERIFIED) blockers.add("RENEWAL_POLICY_UNVERIFIED");
    if (mode == Mode.PRINCIPAL_AND_INTEREST) blockers.add("NET_CAPITALIZATION_UNVERIFIED");
    if (mode == Mode.PRINCIPAL_ONLY
        && request.interestPayoutMode() != InvestmentProductData.InterestPayoutMode.MONTHLY)
      blockers.add("SEPARATE_NET_INTEREST_DISPOSITION_UNVERIFIED");
    if (remaining != null && remaining == 0) blockers.add("RENEWAL_LIMIT_REACHED");
    if (mode != Mode.NONE) {
      blockers.add("RENEWAL_RATE_APPLICATION_UNVERIFIED");
      blockers.add("NATIVE_RENEWAL_LIMIT_ENFORCEMENT_UNVERIFIED");
    }
    var maturityDate = nativeAccount == null ? null : nativeAccount.maturityDate();
    var businessDate = context.businessDate();
    boolean due =
        maturityDate != null
            && businessDate != null
            && !LocalDate.parse(maturityDate).isAfter(businessDate);
    if (maturityDate == null) blockers.add("NATIVE_MATURITY_DATE_UNAVAILABLE");
    if (nativeAccount != null && "CLOSED".equals(nativeAccount.status()))
      blockers.add("NATIVE_SOURCE_ALREADY_CLOSED_RECONCILE");
    Rate rate = null;
    if (due
        && remaining != null
        && remaining > 0
        && List.of("ACTIVE", "MATURED").contains(nativeAccount.status())
        && (mode == Mode.PRINCIPAL_ONLY || mode == Mode.PRINCIPAL_AND_INTEREST)) {
      rate = renewalRate(context, mode, blockers);
    }
    return new Assessment(
        a.applicationId(),
        completed,
        maximum,
        remaining,
        mode == Mode.NONE || Integer.valueOf(0).equals(remaining) ? null : maturityDate,
        maturityDate == null || businessDate == null ? "UNVERIFIED" : due ? "DUE" : "NOT_DUE",
        mode,
        cycle == null ? a.rateVersion() : Long.valueOf(cycle.rateVersion()),
        rate,
        false,
        terms != null
            && terms.principalSettlementMode()
                == InvestmentProductData.PrincipalSettlementMode.AT_MATURITY
            && Boolean.TRUE.equals(terms.penaltyFreeNonRenewalSupported()),
        cycle,
        List.copyOf(blockers));
  }

  private Integer verifiedCycle(InvestmentServicingAccess.Context context, List<String> blockers) {
    var account = context.nativeAccount();
    var cycle = context.cycle();
    if (account == null || !account.initialFundingObserved()) return null;
    if (cycle.number() == 0) return 0;
    var a = context.application();
    boolean predecessor =
        Boolean.TRUE.equals(
            jdbc.queryForObject(
                """
        SELECT COUNT(*)=1 FROM m_investment_servicing_cycle prior
        JOIN m_investment_servicing_cycle current_cycle
          ON current_cycle.tenant_identifier=prior.tenant_identifier
          AND current_cycle.application_id=prior.application_id
          AND current_cycle.previous_native_account_id=prior.native_account_id
        WHERE current_cycle.application_id=? AND current_cycle.native_account_id=?
          AND prior.cycle_number=current_cycle.cycle_number-1
          AND current_cycle.cycle_number = (
            SELECT COUNT(*) FROM m_investment_servicing_cycle c
            WHERE c.tenant_identifier=current_cycle.tenant_identifier
              AND c.application_id=current_cycle.application_id AND c.cycle_number<current_cycle.cycle_number)
        """,
                Boolean.class,
                a.applicationId(),
                cycle.nativeAccountId()));
    var zone = time.timezone();
    if (predecessor
        && context.businessDate() != null
        && account.rateChartOverridden()
        && cycle.pricedAtUtc() != null
        && zone != null) {
      try {
        var pricing = Instant.parse(cycle.pricedAtUtc());
        if (!pricing.isAfter(time.now())
            && LocalDate.parse(account.activationDate())
                .equals(pricing.atZone(ZoneId.of(zone)).toLocalDate())) {
          var snapshot = rates.applicable(a.request().productId(), pricing);
          if (snapshot != null
              && snapshot.version() == cycle.rateVersion()
              && snapshot.policyRevision() == cycle.policyRevision()
              && a.currencyCode().equals(snapshot.currencyCode())) {
            var selection =
                InvestmentRateResolver.select(
                    a.request().productId(),
                    snapshot,
                    account.principal(),
                    a.request().termDays(),
                    pricing);
            if (selection.annualRatePercent() != null
                && selection.annualRatePercent().compareTo(account.nominalRate()) == 0)
              return cycle.number();
          }
        }
      } catch (java.time.DateTimeException | PlatformApiDataValidationException e) {
        // Retain the source evidence and report no verified completed cycle.
      }
    }
    blockers.add("NATIVE_RENEWAL_LINEAGE_OR_APPLIED_RATE_UNVERIFIED");
    return null;
  }

  private InvestmentProductData.Policy terms(InvestmentApplicationData.Application a) {
    var rows =
        jdbc.query(
            """
        SELECT new_json FROM m_investment_product_policy_audit WHERE product_id=? AND revision=?
        """,
            (rs, row) -> JSON.fromJson(rs.getString(1), InvestmentProductData.Policy.class),
            a.request().productId(),
            a.policyRevision());
    return rows.isEmpty() ? null : rows.getFirst();
  }

  static Integer limit(
      InvestmentApplicationData.Request request, InvestmentProductData.Policy policy) {
    if (!request.automaticReinvestment()) return 0;
    if (policy == null) return null;
    if (!Boolean.TRUE.equals(policy.automaticReinvestmentEnabled())) return 0;
    Integer limit = policy.maximumReinvestments();
    if (policy.maximumReinvestmentsByTerm() != null) {
      for (var entry : policy.maximumReinvestmentsByTerm()) {
        if (entry.termDays() == request.termDays())
          limit =
              limit == null
                  ? entry.maximumReinvestments()
                  : Math.min(limit, entry.maximumReinvestments());
      }
    }
    return limit == null ? null : Math.min(limit, request.requestedReinvestmentCount());
  }

  static Mode mode(InvestmentApplicationData.Request request, InvestmentProductData.Policy policy) {
    if (!request.automaticReinvestment()) return Mode.NONE;
    if (policy == null
        || !Boolean.TRUE.equals(policy.automaticReinvestmentEnabled())
        || policy.renewalRatePolicy()
            != InvestmentProductData.RenewalRatePolicy.RATE_EFFECTIVE_AT_RENEWAL
        || request.interestPayoutMode() != policy.interestPayoutMode()
        || request.capitalizationEnabled() != Boolean.TRUE.equals(policy.capitalizationEnabled()))
      return Mode.UNVERIFIED;
    if (!request.capitalizationEnabled()) return Mode.PRINCIPAL_ONLY;
    return Boolean.TRUE.equals(policy.capitalizationEligible())
            && request.interestPayoutMode()
                == InvestmentProductData.InterestPayoutMode.CAPITALIZE_ON_RENEWAL
        ? Mode.PRINCIPAL_AND_INTEREST
        : Mode.UNVERIFIED;
  }

  private Rate renewalRate(
      InvestmentServicingAccess.Context context, Mode mode, List<String> blockers) {
    var a = context.application();
    var request = a.request();
    var date = context.businessDate();
    var now = time.now();
    var zone = time.timezone();
    if (zone == null || !now.atZone(ZoneId.of(zone)).toLocalDate().equals(date)) {
      blockers.add("RENEWAL_BUSINESS_DATE_OR_TIMEZONE_UNVERIFIED");
      return null;
    }
    var maturity = LocalDate.parse(context.nativeAccount().maturityDate());
    if (!productOpen(request.productId(), date) || !productOpen(request.productId(), maturity)) {
      blockers.add("NATIVE_PRODUCT_CLOSED_OR_NOT_YET_OPEN");
      return null;
    }
    if (!date.equals(maturity))
      blockers.add("NATIVE_RENEWAL_DATE_DIFFERS_FROM_RATE_EVALUATION_DATE");
    if (mode == Mode.PRINCIPAL_AND_INTEREST)
      return null; // No verified net interest or independently paid interest.
    try {
      var product = configuration.product(request.productId());
      var policy = configuration.policy(request.productId());
      if (!InvestmentProductAccess.accountingBlockers(product).isEmpty())
        blockers.add("NATIVE_ACCOUNTING_CONFIGURATION_INVALID");
      validation.eligible(request, policy.policy(), product);
      var published = rates.applicable(request.productId(), now);
      if (published == null
          || published.policyRevision() != policy.revision()
          || !product.equals(published.nativeSnapshot())) {
        blockers.add("CURRENT_PUBLISHED_RENEWAL_RATE_UNAVAILABLE");
        return null;
      }
      var principal = context.nativeAccount().principal();
      var rate =
          InvestmentRateResolver.select(
              request.productId(), published, principal, request.termDays(), now);
      if (rate.annualRatePercent() != null)
        return new Rate(
            principal,
            policy.revision(),
            rate.version(),
            rate.asOfInstant(),
            rate.effectiveInstant(),
            rate.annualRatePercent(),
            rate.amountBand(),
            rate.termBand());
      blockers.add("CURRENT_PUBLISHED_RENEWAL_RATE_UNAVAILABLE");
    } catch (InvestmentProductService.NotFound | PlatformApiDataValidationException e) {
      blockers.add("CURRENT_RENEWAL_POLICY_OR_RATE_INCOMPATIBLE");
    }
    return null;
  }

  private boolean productOpen(long id, LocalDate date) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT COUNT(*)=1 FROM m_savings_product
        WHERE id=? AND (start_date IS NULL OR start_date<=?) AND (close_date IS NULL OR close_date>=?)
        """,
            Boolean.class,
            id,
            Date.valueOf(date),
            Date.valueOf(date)));
  }
}
