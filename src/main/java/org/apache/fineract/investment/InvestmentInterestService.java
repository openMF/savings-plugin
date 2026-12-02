/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.savings.SavingsPeriodFrequencyType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentInterestService {
  public static final String READ = "READ_INVESTMENT_INTEREST";
  public static final String AUDIT = "READ_INVESTMENT_INTEREST_AUDIT";
  public static final String VALIDATE = "VALIDATE_INVESTMENT_INTEREST";
  private static final String SUBJECT = "INTEREST";

  private final InvestmentServicingAccess access;
  private final InvestmentNativeEvidence evidence;
  private final InvestmentSimulationAccess configuration;
  private final InvestmentRateService rates;
  private final InvestmentRateTime time;
  private final InvestmentSimulationCalculator calculator;

  public record Capabilities(
      boolean grossProjectionSupported,
      boolean nativeLedgerReadSupported,
      boolean postingSupported,
      boolean periodicPayoutSupported,
      boolean capitalizationSupported,
      boolean taxIntegrationSupported,
      boolean accountingSupported,
      boolean financialExecutionSupported) {}

  public record Readiness(
      String applicationId,
      String businessDate,
      InvestmentProductData.InterestPayoutMode payoutMode,
      Long rateVersion,
      BigDecimal configuredRate,
      InvestmentServicingData.Account nativeAccount,
      Capabilities capabilities,
      List<String> blockers) {}

  public record Period(
      int periodNumber,
      String periodStartDate,
      String periodEndDateExclusive,
      String expectedPostingDate,
      String expectedPaymentDate,
      BigDecimal openingPrincipal,
      BigDecimal annualRatePercent,
      BigDecimal projectedGrossInterest,
      Long rateVersion,
      String calculationVersion,
      String postingStatus,
      String paymentStatus) {}

  public record Schedule(
      String applicationId,
      long applicationRevision,
      int projectedCycleNumber,
      String basis,
      InvestmentSimulationData.Convention convention,
      List<Period> periods,
      List<String> blockers) {}

  record Pricing(
      InvestmentRateData.Configuration snapshot, InvestmentRateData.Selection selection) {}

  static Capabilities capabilities() {
    return new Capabilities(true, true, false, false, false, false, false, false);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST')")
  public Readiness readiness(String id) {
    return readiness(access.read(id, READ));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST')")
  public Schedule schedule(String id) {
    var context = access.read(id, READ);
    var a = context.application();
    var request = a.request();
    var pricing = context.businessDate() == null ? null : pricing(a, null);
    var blockers = new ArrayList<>(context.blockers());
    final String basis = "APPLICATION_TERMS_GROSS_PROJECTION";
    if (pricing == null) {
      blockers.add("PUBLISHED_CONTRACT_RATE_UNAVAILABLE");
      return new Schedule(id, a.revision(), 0, basis, null, List.of(), List.copyOf(blockers));
    }
    InvestmentProductData.NativeProduct product;
    try {
      product = configuration.product(request.productId());
    } catch (InvestmentProductService.NotFound e) {
      blockers.add("NATIVE_PRODUCT_UNAVAILABLE");
      return new Schedule(id, a.revision(), 0, basis, null, List.of(), List.copyOf(blockers));
    }
    if (!product.equals(context.draft().nativeProduct())) {
      blockers.add("NATIVE_PRODUCT_CONFIGURATION_CHANGED");
      return new Schedule(id, a.revision(), 0, basis, null, List.of(), List.copyOf(blockers));
    }
    var settings = configuration.settings(request.productId());
    var convention = calculator.convention(settings, product, request.interestPayoutMode());
    var calculationBlockers = calculator.blockers(settings, request.interestPayoutMode());
    blockers.addAll(calculationBlockers);
    if (!calculationBlockers.isEmpty())
      return new Schedule(id, a.revision(), 0, basis, convention, List.of(), List.copyOf(blockers));
    try {
      var projection =
          calculator.calculate(
              0,
              LocalDate.parse(request.requestedStartDate()),
              request.termDays(),
              request.investmentAmount(),
              product,
              settings,
              request.interestPayoutMode(),
              false,
              pricing.snapshot(),
              pricing.selection());
      return new Schedule(
          id,
          a.revision(),
          0,
          basis,
          convention,
          projectedPeriods(
              projection, request.interestPayoutMode(), convention.calculationVersion()),
          List.copyOf(blockers));
    } catch (InvestmentSimulationCalculator.RoundingChanged e) {
      blockers.add("NATIVE_ROUNDING_CHANGED_DURING_CALCULATION");
      return new Schedule(id, a.revision(), 0, basis, null, List.of(), List.copyOf(blockers));
    }
  }

  static List<Period> projectedPeriods(
      InvestmentSimulationData.Cycle projection,
      InvestmentProductData.InterestPayoutMode mode,
      String calculationVersion) {
    boolean monthly = mode == InvestmentProductData.InterestPayoutMode.MONTHLY;
    return projection.accrualSchedule().stream()
        .map(
            p -> {
              var payment =
                  monthly
                      ? (p.nativePostingDate().compareTo(projection.maturityDate()) <= 0
                          ? p.nativePostingDate()
                          : projection.maturityDate())
                      : p.periodNumber() == projection.accrualSchedule().size()
                          ? projection.maturityDate()
                          : null;
              return new Period(
                  p.periodNumber(),
                  p.periodStartDate(),
                  p.periodEndDateExclusive(),
                  p.nativePostingDate(),
                  payment,
                  p.periodNumber() == 1 ? projection.openingPrincipal() : null,
                  projection.rateSelection().annualRatePercent(),
                  p.grossInterest(),
                  projection.rateSelection().version(),
                  calculationVersion,
                  "PROJECTED",
                  payment == null ? "NO_PROJECTED_PAYMENT" : "UNVERIFIED");
            })
        .toList();
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST')")
  public Period period(String id, int periodNumber) {
    if (periodNumber < 1 || periodNumber > InvestmentSimulationData.MAX_SCHEDULE_PERIODS)
      throw invalid("periodNumber", "The period number is outside the supported schedule range.");
    return schedule(id).periods().stream()
        .filter(p -> p.periodNumber() == periodNumber)
        .findFirst()
        .orElseThrow(
            () -> invalid("periodNumber", "The requested projection period is unavailable."));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST_AUDIT')")
  public List<InvestmentServicingData.Transaction> postings(String id, long after, int limit) {
    var context = access.read(id, AUDIT);
    InvestmentApplicationAccess.page(after, limit);
    return context.nativeAccount() == null
        ? List.of()
        : evidence.interest(context.nativeAccount().id(), after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST_AUDIT')")
  public List<InvestmentServicingData.Transfer> payouts(String id, long after, int limit) {
    var context = access.read(id, AUDIT);
    InvestmentApplicationAccess.page(after, limit);
    return context.nativeAccount() == null || context.nativeAccount().activationDate() == null
        ? List.of()
        : evidence.transfers(
            context,
            AccountTransferType.INTEREST_TRANSFER,
            LocalDate.parse(context.nativeAccount().activationDate()),
            after,
            limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_INTEREST_AUDIT')")
  public List<InvestmentServicingData.Observation> history(String id, long after, int limit) {
    return access.history(id, SUBJECT, AUDIT, after, limit);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','VALIDATE_INVESTMENT_INTEREST')")
  public InvestmentServicingData.Observation validate(String id, String key) {
    return access.observe(
        new InvestmentServicingAccess.Request(id, VALIDATE, SUBJECT, "VALIDATE", key),
        this::readiness);
  }

  private Readiness readiness(InvestmentServicingAccess.Context context) {
    var a = context.application();
    var pricing = context.businessDate() == null ? null : pricing(a, context.cycle());
    var blockers = new ArrayList<>(context.blockers());
    var nativeAccount = context.nativeAccount();
    var selected = pricing == null ? null : pricing.selection();
    var rate = selected == null ? null : selected.annualRatePercent();
    if (selected == null) blockers.add("PUBLISHED_CONTRACT_RATE_UNAVAILABLE");
    if (nativeAccount != null) {
      if (!nativeAccount.rateChartOverridden()
          || rate == null
          || rate.compareTo(nativeAccount.nominalRate()) != 0)
        blockers.add("NATIVE_CONTRACT_RATE_UNVERIFIED");
      if (nativeAccount.termUnit() != SavingsPeriodFrequencyType.DAYS.getValue()
          || nativeAccount.term() != a.request().termDays())
        blockers.add("NATIVE_CONTRACT_TERM_UNVERIFIED");
    }
    var mode = a.request().interestPayoutMode();
    if (mode == InvestmentProductData.InterestPayoutMode.MONTHLY) {
      blockers.add("NATIVE_NET_PERIODIC_PAYOUT_UNVERIFIED");
      blockers.add("MAIN_ACCOUNT_CREDIT_POLICY_UNVERIFIED");
      if (!evidence.transferClearingAccountPresent())
        blockers.add("NATIVE_SAVINGS_TRANSFER_CLEARING_GL_UNVERIFIED");
    }
    if (mode == InvestmentProductData.InterestPayoutMode.CAPITALIZE_ON_RENEWAL)
      blockers.add("NET_CAPITALIZATION_UNVERIFIED");
    return new Readiness(
        a.applicationId(),
        context.businessDate() == null ? null : context.businessDate().toString(),
        mode,
        selected == null ? a.rateVersion() : selected.version(),
        rate,
        nativeAccount,
        capabilities(),
        List.copyOf(blockers));
  }

  private Pricing pricing(
      InvestmentApplicationData.Application a, InvestmentServicingData.Cycle cycle) {
    Long version = cycle == null ? a.rateVersion() : Long.valueOf(cycle.rateVersion());
    if (version == null) return null;
    long policyRevision = cycle == null ? a.policyRevision() : cycle.policyRevision();
    try {
      var snapshot = rates.published(a.request().productId(), version, time.now());
      if (snapshot.policyRevision() != policyRevision
          || !a.currencyCode().equals(snapshot.currencyCode())
          || a.investmentType() != snapshot.investmentType()
          || a.request().interestPayoutMode() != snapshot.policySnapshot().interestPayoutMode())
        return null;
      var selection =
          InvestmentRateResolver.select(
              a.request().productId(),
              snapshot,
              cycle == null ? a.request().investmentAmount() : cycle.agreedPrincipal(),
              a.request().termDays(),
              Instant.parse(snapshot.effectiveInstant()));
      return selection.annualRatePercent() == null ? null : new Pricing(snapshot, selection);
    } catch (InvestmentRateService.NotFound e) {
      return null;
    }
  }
}
