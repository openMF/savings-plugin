/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.savings.productpolicy.ConsolidatedIsrData;
import org.apache.fineract.savings.productpolicy.ConsolidatedIsrService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentTaxIntegrationService {
  private static final String READ = "READ_INVESTMENT_TAX";
  private static final String AUDIT = "AUDIT_INVESTMENT_TAX";
  private static final String SUBJECT = "INVESTMENT_TAX";
  private final InvestmentServicingAccess access;
  private final ConsolidatedIsrService isr;

  public enum AmountKind {
    GROSS_SIMULATION_ESTIMATE,
    TAX_ESTIMATE,
    VERIFIED_TAX_CALCULATION,
    NATIVE_TAX_WITHHELD,
    NET_SETTLEMENT
  }

  public record Amount(
      AmountKind kind, BigDecimal amount, String currency, List<Long> nativeReferences) {}

  public record AccountClassification(
      long accountId,
      long productId,
      Long policyVersion,
      String classification,
      boolean eligible,
      List<ConsolidatedIsrData.Reason> reasons) {}

  public record LedgerObservation(
      String currency, int currencyDigits, int accountCount, BigDecimal observedLedgerBalance) {}

  public record Assessment(
      String applicationId,
      InvestmentProductData.InvestmentType investmentType,
      String periodFrom,
      String periodThrough,
      String businessDate,
      String observedAt,
      String profileStatus,
      String taxPolicyId,
      Long taxPolicyVersion,
      String sourceFingerprint,
      boolean sourcePopulationComplete,
      List<AccountClassification> accounts,
      List<LedgerObservation> observedLedgerTotals,
      BigDecimal approvedConsolidatedBalance,
      BigDecimal approvedTaxableBasis,
      List<Amount> amounts,
      boolean withholdingExecutionSupported,
      List<String> blockers) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_TAX')")
  public Assessment assess(String id, String from, String through) {
    return assessment(access.read(id, READ), period(from, through));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','AUDIT_INVESTMENT_TAX')")
  public InvestmentServicingData.Observation capture(
      String id, String from, String through, String key) {
    var period = period(from, through);
    var saved =
        access.observe(
            new InvestmentServicingAccess.Request(id, AUDIT, SUBJECT, "ASSESS", key),
            context -> assessment(context, period));
    var snapshot = saved.assessment().getAsJsonObject();
    if (!period.from().toString().equals(snapshot.get("periodFrom").getAsString())
        || !period.through().toString().equals(snapshot.get("periodThrough").getAsString()))
      throw new InvestmentApplicationData.Conflict("TAX_ASSESSMENT_REQUEST_KEY_CONFLICT");
    return saved;
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','AUDIT_INVESTMENT_TAX')")
  public List<InvestmentServicingData.Observation> history(String id, long after, int limit) {
    return access.history(id, SUBJECT, AUDIT, after, limit);
  }

  private Assessment assessment(
      InvestmentServicingAccess.Context context, ConsolidatedIsrData.Period period) {
    var a = context.application();
    var evidence = isr.previewSnapshot(a.request().clientId(), period);
    var blockers = new ArrayList<>(evidence.blockers().stream().map(Enum::name).toList());
    blockers.add("INVESTMENT_TREATMENT_UNAPPROVED");
    var withheld = nativeWithholding(context, evidence, blockers);
    return new Assessment(
        a.applicationId(),
        a.investmentType(),
        period.from().toString(),
        period.through().toString(),
        evidence.businessDate().toString(),
        evidence.observedAt().toString(),
        evidence.profile().status(),
        evidence.profile().ruleId(),
        evidence.profile().ruleVersion(),
        evidence.sources().fingerprint(),
        evidence.sources().complete(),
        evidence.sources().accounts().stream()
            .map(
                row ->
                    new AccountClassification(
                        row.accountId(),
                        row.productId(),
                        row.policyVersion(),
                        row.classification(),
                        row.eligible(),
                        row.reasons()))
            .toList(),
        evidence.sources().observations().stream()
            .map(
                o ->
                    new LedgerObservation(
                        o.currency(),
                        o.currencyDigits(),
                        o.accountCount(),
                        o.observedLedgerBalance()))
            .toList(),
        null,
        null,
        java.util.Arrays.stream(AmountKind.values())
            .map(
                kind ->
                    kind == AmountKind.NATIVE_TAX_WITHHELD
                        ? withheld
                        : new Amount(kind, null, a.currencyCode(), List.of()))
            .toList(),
        false,
        blockers.stream().distinct().toList());
  }

  static Amount nativeWithholding(
      InvestmentServicingAccess.Context context,
      ConsolidatedIsrData.Preview evidence,
      List<String> blockers) {
    String currency = context.application().currencyCode();
    var account = context.nativeAccount();
    if (account != null
        && !evidence
            .sources()
            .reasons()
            .contains(ConsolidatedIsrData.Reason.SOURCE_TRANSACTION_LIMIT_EXCEEDED)
        && account.initialFundingObserved()
        && evidence.sources().accounts().stream()
            .anyMatch(row -> row.accountId() == account.id() && currency.equals(row.currency()))) {
      var period = evidence.taxPeriod();
      var effective =
          evidence.sources().transactions().stream()
              .filter(
                  row ->
                      row.accountId() == account.id()
                          && !row.reversed()
                          && !row.reversal()
                          && row.type() == SavingsAccountTransactionType.WITHHOLD_TAX.getValue()
                          && !row.date().isBefore(period.from())
                          && !row.date().isAfter(period.through()))
              .toList();
      if (!effective.isEmpty()
          && effective.stream()
              .allMatch(row -> taxDetailsAgree(row, evidence.sources().taxDetails()))) {
        return new Amount(
            AmountKind.NATIVE_TAX_WITHHELD,
            effective.stream()
                .map(ConsolidatedIsrData.Transaction::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add),
            currency,
            effective.stream().map(ConsolidatedIsrData.Transaction::id).toList());
      }
    }
    blockers.add("NATIVE_INVESTMENT_WITHHOLDING_UNVERIFIED");
    return new Amount(AmountKind.NATIVE_TAX_WITHHELD, null, currency, List.of());
  }

  static boolean taxDetailsAgree(
      ConsolidatedIsrData.Transaction transaction, List<ConsolidatedIsrData.TaxDetail> details) {
    var matching = details.stream().filter(d -> d.transactionId() == transaction.id()).toList();
    return !matching.isEmpty()
        && transaction.amount() != null
        && transaction.amount().signum() > 0
        && matching.stream().map(ConsolidatedIsrData.TaxDetail::componentId).distinct().count()
            == matching.size()
        && matching.stream()
            .map(ConsolidatedIsrData.TaxDetail::amount)
            .allMatch(a -> a != null && a.signum() >= 0)
        && matching.stream()
                .map(ConsolidatedIsrData.TaxDetail::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .compareTo(transaction.amount())
            == 0;
  }

  private static ConsolidatedIsrData.Period period(String from, String through) {
    return new ConsolidatedIsrData.Period(date(from), date(through));
  }

  private static LocalDate date(String input) {
    if (input == null || !input.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
      throw invalid("period", "Supply from and through ISO calendar dates.");
    try {
      return LocalDate.parse(input);
    } catch (java.time.DateTimeException e) {
      throw invalid("period", "Supply valid calendar dates.");
    }
  }
}
