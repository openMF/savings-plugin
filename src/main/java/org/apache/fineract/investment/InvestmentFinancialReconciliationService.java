/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.portfolio.savings.SavingsAccountTransactionType.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.savings.productpolicy.ConsolidatedIsrData;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InvestmentFinancialReconciliationService {
  private static final String READ = "READ_INVESTMENT_FINANCIAL_RECONCILIATION";
  private static final String RECORD = "RECORD_INVESTMENT_FINANCIAL_RECONCILIATION";
  private static final String SUBJECT = "FINANCIAL_RECONCILIATION";
  private static final int MAX_TRANSACTIONS = 200;
  private static final int MAX_JOURNALS = 2000;

  private final InvestmentServicingAccess access;
  private final InvestmentFinancialLedger ledger;
  private final InvestmentAccountingValidationService accounting;
  private final InvestmentRateTime time;

  public enum Severity {
    REVIEW,
    HIGH
  }

  public enum Resolution {
    OPEN
  }

  public record Reference(String type, long id) {}

  public record Discrepancy(
      String code,
      Severity severity,
      Long accountId,
      List<Reference> nativeReferences,
      String observedAt,
      Resolution resolution) {}

  public record Report(
      String applicationId,
      InvestmentApplicationData.Status applicationStatus,
      InvestmentApplicationData.FundingStatus fundingStatus,
      Integer cycle,
      Long priorAccountId,
      Long accountId,
      String nativeStatus,
      String observedAt,
      boolean complete,
      List<Discrepancy> discrepancies,
      List<String> blockers) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_FINANCIAL_RECONCILIATION')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Report report(String id) {
    return report(access.read(id, READ), READ);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','RECORD_INVESTMENT_FINANCIAL_RECONCILIATION')")
  public InvestmentServicingData.Observation record(String id, String key) {
    return access.observe(
        new InvestmentServicingAccess.Request(id, RECORD, SUBJECT, "ASSESS", key),
        context -> report(context, RECORD));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_FINANCIAL_RECONCILIATION')")
  public List<InvestmentServicingData.Observation> history(String id, long after, int limit) {
    return access.history(id, SUBJECT, READ, after, limit);
  }

  private Report report(InvestmentServicingAccess.Context context, String permission) {
    var a = context.application();
    var account = context.nativeAccount();
    var cycle = context.cycle();
    var findings = new Findings(time.now().toString(), new ArrayList<>());
    var blockers = new ArrayList<>(context.blockers());
    blockers.addAll(
        List.of("APPROVED_WITHHOLDING_EXPECTATION_UNAVAILABLE", "PENALTY_ATTRIBUTION_UNVERIFIED"));
    boolean complete = false;
    if (account == null) {
      if (cycle != null)
        findings.add(
            "BOUND_NATIVE_ACCOUNT_UNVERIFIED", Severity.HIGH, cycle.nativeAccountId(), List.of());
    } else {
      if (a.applicationStatus() == InvestmentApplicationData.Status.DRAFT)
        findings.add("DRAFT_HAS_BOUND_FIXED_DEPOSIT", Severity.HIGH, account.id(), List.of());
      if (!List.of("ACTIVE", "MATURED", "CLOSED", "PRE_MATURE_CLOSURE").contains(account.status()))
        findings.add(
            "NATIVE_FIXED_DEPOSIT_STATUS_INCONSISTENT", Severity.HIGH, account.id(), List.of());
      // Core stores the actual closure date as the native term maturity date on premature closure.
      boolean nativeDateReflectsEarlyClosure =
          "PRE_MATURE_CLOSURE".equals(account.status())
              && account.closedDate() != null
              && account.closedDate().equals(account.maturityDate());
      if (!nativeDateReflectsEarlyClosure
          && !Objects.equals(cycle.expectedMaturityDate(), account.maturityDate()))
        findings.add("NATIVE_MATURITY_DATE_MISMATCH", Severity.HIGH, account.id(), List.of());
      if (cycle.number() > 0 && !priorCycleMatches(context, permission))
        findings.add("RENEWAL_LINEAGE_UNVERIFIED", Severity.HIGH, account.id(), List.of());
      complete = inspect(context, findings);
      if (!complete) blockers.add("EVIDENCE_LIMIT_REACHED");
    }
    return new Report(
        a.applicationId(),
        a.applicationStatus(),
        a.fundingStatus(),
        cycle == null ? null : cycle.number(),
        cycle == null ? null : cycle.previousNativeAccountId(),
        account == null ? null : account.id(),
        account == null ? null : account.status(),
        findings.observedAt(),
        complete,
        List.copyOf(findings.rows()),
        blockers.stream().distinct().toList());
  }

  private boolean priorCycleMatches(InvestmentServicingAccess.Context context, String permission) {
    var cycle = context.cycle();
    var lineage =
        access.cycles(context.application().applicationId(), permission, cycle.number() - 2, 1);
    return lineage.size() == 1
        && lineage.getFirst().number() == cycle.number() - 1
        && Objects.equals(lineage.getFirst().nativeAccountId(), cycle.previousNativeAccountId());
  }

  private boolean inspect(InvestmentServicingAccess.Context context, Findings findings) {
    var account = context.nativeAccount();
    var source = ledger.transactions(account.id(), MAX_TRANSACTIONS + 1);
    var transfers = ledger.transfers(context, MAX_TRANSACTIONS + 1);
    var premises = accounting.validate(context);
    var all = new LinkedHashMap<Long, InvestmentFinancialLedger.Transaction>();
    source.stream().limit(MAX_TRANSACTIONS).forEach(row -> all.put(row.id(), row));
    var legs = new ArrayList<Long>();
    for (var transfer : transfers.stream().limit(MAX_TRANSACTIONS).toList()) {
      transfer(context, findings, transfer);
      for (var leg :
          new InvestmentFinancialLedger.Transaction[] {transfer.debit(), transfer.credit()}) {
        if (leg == null) continue;
        all.putIfAbsent(leg.id(), leg);
        if (!transfer.reversed() && leg.effective()) legs.add(leg.id());
      }
    }
    if (legs.size() != legs.stream().distinct().count())
      findings.add(
          "DUPLICATE_TRANSFER_LEG",
          Severity.HIGH,
          account.id(),
          legs.stream()
              .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
              .entrySet()
              .stream()
              .filter(e -> e.getValue() > 1)
              .map(e -> tx(e.getKey()))
              .toList());
    if (source.size() <= MAX_TRANSACTIONS) inspectFundingAndTotals(context, findings, source);
    if (transfers.size() <= MAX_TRANSACTIONS) checkClosedTransfer(context, findings, transfers);
    var journals = ledger.journals(List.copyOf(all.keySet()), MAX_JOURNALS + 1);
    var byTransaction =
        journals.stream()
            .limit(MAX_JOURNALS)
            .collect(Collectors.groupingBy(InvestmentFinancialLedger.Journal::transaction));
    var details =
        ledger.taxDetails(
            source.stream()
                .limit(MAX_TRANSACTIONS)
                .filter(row -> row.type() == WITHHOLD_TAX)
                .map(InvestmentFinancialLedger.Transaction::id)
                .toList(),
            MAX_JOURNALS + 1);
    for (var transaction : all.values()) {
      transaction(
          context,
          premises,
          findings,
          transaction,
          byTransaction.getOrDefault(transaction.id(), List.of()),
          details,
          journals.size() <= MAX_JOURNALS,
          details.size() <= MAX_JOURNALS);
    }
    return source.size() <= MAX_TRANSACTIONS
        && transfers.size() <= MAX_TRANSACTIONS
        && journals.size() <= MAX_JOURNALS
        && details.size() <= MAX_JOURNALS;
  }

  private void inspectFundingAndTotals(
      InvestmentServicingAccess.Context context,
      Findings f,
      List<InvestmentFinancialLedger.Transaction> rows) {
    var account = context.nativeAccount();
    var deposits =
        rows.stream()
            .filter(
                row ->
                    row.type() == DEPOSIT
                        && row.effective()
                        && row.date().equals(account.activationDate()))
            .toList();
    if (deposits.size() != 1 || deposits.getFirst().amount().compareTo(account.principal()) != 0)
      f.add(
          deposits.isEmpty()
              ? "INITIAL_FUNDING_MISSING"
              : deposits.size() > 1 ? "DUPLICATE_INITIAL_FUNDING" : "FUNDING_AMOUNT_MISMATCH",
          Severity.HIGH,
          account.id(),
          deposits.stream().map(row -> tx(row.id())).toList());
    for (var type : List.of(INTEREST_POSTING, WITHHOLD_TAX)) {
      var effective = rows.stream().filter(row -> row.type() == type && row.effective()).toList();
      effective.stream()
          .collect(Collectors.groupingBy(InvestmentFinancialLedger.Transaction::date))
          .values()
          .stream()
          .filter(group -> group.size() > 1)
          .forEach(
              group ->
                  f.add(
                      type == WITHHOLD_TAX
                          ? "MULTIPLE_WITHHOLDINGS_ON_ONE_DATE"
                          : "MULTIPLE_INTEREST_POSTINGS_ON_ONE_DATE",
                      Severity.REVIEW,
                      account.id(),
                      group.stream().map(row -> tx(row.id())).toList()));
      var observed =
          type == INTEREST_POSTING
              ? account.interestPostedToDate()
              : account.withholdingPostedToDate();
      var total =
          effective.stream()
              .map(InvestmentFinancialLedger.Transaction::amount)
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      if ((observed != null && total.compareTo(observed) != 0)
          || (observed == null && !effective.isEmpty()))
        f.add(
            type == INTEREST_POSTING
                ? "NATIVE_INTEREST_SUMMARY_MISMATCH"
                : "NATIVE_WITHHOLDING_SUMMARY_MISMATCH",
            Severity.HIGH,
            account.id(),
            effective.stream().map(row -> tx(row.id())).toList());
    }
  }

  private void checkClosedTransfer(
      InvestmentServicingAccess.Context context,
      Findings f,
      List<InvestmentFinancialLedger.Transfer> transfers) {
    var account = context.nativeAccount();
    if (!List.of("CLOSED", "PRE_MATURE_CLOSURE").contains(account.status())) return;
    if (account.closedDate() == null) {
      f.add("NATIVE_CLOSED_DATE_MISSING", Severity.HIGH, account.id(), List.of());
      return;
    }
    if (account.maturityDate() != null
        && "PRE_MATURE_CLOSURE".equals(account.status())
            != LocalDate.parse(account.closedDate())
                .isBefore(LocalDate.parse(account.maturityDate())))
      f.add("NATIVE_CLOSURE_DATE_STATUS_MISMATCH", Severity.HIGH, account.id(), List.of());
    var matching =
        transfers.stream()
            .filter(
                row ->
                    row.outgoing()
                        && !row.reversed()
                        && row.type() == AccountTransferType.ACCOUNT_TRANSFER
                        && row.date().equals(account.closedDate())
                        && row.debit() != null
                        && row.credit() != null
                        && row.debit().effective()
                        && row.credit().effective())
            .toList();
    if (matching.size() != 1)
      f.add(
          matching.isEmpty()
              ? "CLOSURE_WITHOUT_VERIFIED_MAIN_ACCOUNT_TRANSFER"
              : "MULTIPLE_CLOSURE_TRANSFER_CANDIDATES",
          Severity.REVIEW,
          account.id(),
          matching.stream().map(row -> new Reference("TRANSFER", row.id())).toList());
  }

  private static void transfer(
      InvestmentServicingAccess.Context context,
      Findings f,
      InvestmentFinancialLedger.Transfer row) {
    long account = context.nativeAccount().id();
    var refs = new ArrayList<>(List.of(new Reference("TRANSFER", row.id())));
    if (row.debit() != null) refs.add(tx(row.debit().id()));
    if (row.credit() != null) refs.add(tx(row.credit().id()));
    if (row.debit() == null || row.credit() == null) {
      f.add("TRANSFER_LEG_MISSING_OR_OUTSIDE_VERIFIED_ROUTE", Severity.REVIEW, account, refs);
      return;
    }
    if (row.reversed() || !row.debit().effective() || !row.credit().effective())
      f.add("REVERSED_TRANSFER_OR_LEG", Severity.REVIEW, account, refs);
    if (row.debit().type() != WITHDRAWAL
        || row.credit().type() != DEPOSIT
        || !row.debit().date().equals(row.date())
        || !row.credit().date().equals(row.date())
        || !row.currency().equals(context.application().currencyCode()))
      f.add("TRANSFER_LEG_METADATA_MISMATCH", Severity.HIGH, account, refs);
    if (row.amount().compareTo(row.debit().amount()) != 0
        || row.amount().compareTo(row.credit().amount()) != 0)
      f.add("TRANSFER_AMOUNT_MISMATCH", Severity.HIGH, account, refs);
    int digits = context.draft().nativeProduct().currencyDigits();
    if (row.currencyDigits() != digits || !atPrecision(row.amount(), digits))
      f.add("TRANSFER_PRECISION_MISMATCH", Severity.HIGH, account, refs);
  }

  private static void transaction(
      InvestmentServicingAccess.Context context,
      InvestmentAccountingValidationService.Assessment premises,
      Findings f,
      InvestmentFinancialLedger.Transaction row,
      List<InvestmentFinancialLedger.Journal> journals,
      List<ConsolidatedIsrData.TaxDetail> details,
      boolean journalsComplete,
      boolean detailsComplete) {
    var refs = new ArrayList<>(List.of(tx(row.id())));
    if (row.original() != null) refs.add(tx(row.original()));
    if (!row.effective())
      f.add("REVERSED_NATIVE_TRANSACTION", Severity.REVIEW, row.account(), refs);
    int digits = context.draft().nativeProduct().currencyDigits();
    if (!atPrecision(row.amount(), digits))
      f.add("TRANSACTION_PRECISION_MISMATCH", Severity.HIGH, row.account(), refs);
    if (row.type() == WITHHOLD_TAX && row.effective() && detailsComplete) {
      var observed =
          new ConsolidatedIsrData.Transaction(
              row.id(),
              row.account(),
              WITHHOLD_TAX.getValue(),
              LocalDate.parse(row.date()),
              row.amount(),
              false,
              false,
              null,
              null);
      if (!InvestmentTaxIntegrationService.taxDetailsAgree(observed, details))
        f.add("NATIVE_WITHHOLDING_DETAIL_MISMATCH", Severity.HIGH, row.account(), refs);
    }
    if (!journalsComplete) return;
    refs.addAll(journals.stream().map(j -> new Reference("JOURNAL", j.id())).toList());
    boolean onFixedDeposit = row.account() == context.nativeAccount().id();
    if (journals.isEmpty()) {
      if (!row.reversal()
          && onFixedDeposit
          && premises.accountingRule() != null
          && List.of(2, 3).contains(premises.accountingRule())
          && row.amount().signum() > 0
          && (List.of(DEPOSIT, WITHDRAWAL, INTEREST_POSTING, WITHHOLD_TAX).contains(row.type())
              || (row.type() == ACCRUAL && premises.accountingRule() == 3)))
        f.add("NATIVE_JOURNAL_MISSING", Severity.HIGH, row.account(), refs);
      return;
    }
    if (journals.stream()
        .anyMatch(
            j ->
                !Objects.equals(j.entity(), row.account())
                    || j.direction() == null
                    || !context.application().currencyCode().equals(j.currency())
                    || !atPrecision(j.amount(), digits)))
      f.add("JOURNAL_METADATA_OR_PRECISION_MISMATCH", Severity.HIGH, row.account(), refs);
    if (!balanced(journals))
      f.add("JOURNAL_DEBIT_CREDIT_MISMATCH", Severity.HIGH, row.account(), refs);
    if (row.type() == WITHHOLD_TAX
        && row.effective()
        && (amount(journals, JournalEntryType.DEBIT).compareTo(row.amount()) != 0
            || amount(journals, JournalEntryType.CREDIT).compareTo(row.amount()) != 0))
      f.add("NATIVE_TAX_JOURNAL_TOTAL_MISMATCH", Severity.HIGH, row.account(), refs);
    if (row.reversed() && !row.reversal() && !reversalOffsetsEachAccount(journals))
      f.add(
          "JOURNAL_REVERSAL_DOES_NOT_OFFSET_ORIGINAL_ACCOUNTS", Severity.HIGH, row.account(), refs);
    if (onFixedDeposit
        && premises.fixedDepositMappingsValid()
        && row.effective()
        && List.of(DEPOSIT, WITHDRAWAL, WITHHOLD_TAX).contains(row.type())) {
      var control =
          premises.mappings().stream()
              .filter(
                  m ->
                      Integer.valueOf(2).equals(m.financialAccountType())
                          && m.paymentType() == null
                          && m.chargeId() == null)
              .findFirst()
              .orElseThrow();
      var direction = row.type() == DEPOSIT ? JournalEntryType.CREDIT : JournalEntryType.DEBIT;
      var onControl =
          journals.stream()
              .filter(
                  j ->
                      j.gl() == control.glAccountId()
                          && j.direction() == direction
                          && !j.reversed())
              .map(InvestmentFinancialLedger.Journal::amount)
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      if (onControl.compareTo(row.amount()) != 0)
        f.add(
            "JOURNAL_CONTROL_AMOUNT_DIFFERS_FROM_CURRENT_MAPPING",
            Severity.REVIEW,
            row.account(),
            refs);
    }
  }

  static boolean reversalOffsetsEachAccount(List<InvestmentFinancialLedger.Journal> rows) {
    return !rows.isEmpty()
        && rows.stream()
            .collect(Collectors.groupingBy(InvestmentFinancialLedger.Journal::gl))
            .values()
            .stream()
            .allMatch(
                entries ->
                    amount(entries, JournalEntryType.DEBIT)
                            .compareTo(amount(entries, JournalEntryType.CREDIT))
                        == 0);
  }

  static boolean balanced(List<InvestmentFinancialLedger.Journal> rows) {
    var debit = amount(rows, JournalEntryType.DEBIT);
    var credit = amount(rows, JournalEntryType.CREDIT);
    return debit.signum() > 0 && debit.compareTo(credit) == 0;
  }

  private static BigDecimal amount(
      List<InvestmentFinancialLedger.Journal> rows, JournalEntryType type) {
    return rows.stream()
        .filter(row -> row.direction() == type)
        .map(InvestmentFinancialLedger.Journal::amount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  static boolean atPrecision(BigDecimal amount, int digits) {
    return amount != null && amount.stripTrailingZeros().scale() <= digits;
  }

  private static Reference tx(long transaction) {
    return new Reference("SAVINGS_TRANSACTION", transaction);
  }

  private record Findings(String observedAt, List<Discrepancy> rows) {
    void add(String code, Severity severity, long account, List<Reference> references) {
      rows.add(
          new Discrepancy(
              code, severity, account, List.copyOf(references), observedAt, Resolution.OPEN));
    }
  }
}
