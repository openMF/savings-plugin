/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.accounting.common.AccountingConstants.AccrualAccountsForLoan.*;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.BlockerType.EXECUTION;
import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.EXCLUDED;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.AccrualAccountsForLoan;
import org.apache.fineract.accounting.common.AccountingRuleType;
import org.apache.fineract.accounting.glaccount.domain.GLAccountType;
import org.apache.fineract.accounting.glaccount.domain.GLAccountUsage;
import org.apache.fineract.creditproduct.CreditCostPreviewData.AccountingReadiness;
import org.apache.fineract.creditproduct.CreditCostPreviewData.GlMapping;
import org.apache.fineract.creditproduct.CreditCostPreviewData.RepaymentEvidence;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Blocker;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.portfolio.PortfolioProductType;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.FineractStyleLoanRepaymentScheduleTransactionProcessor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Reads tenant-local native configuration. Mapping checks do not establish posting support. */
@Component
@RequiredArgsConstructor
class CreditCostAccounting {
  private static final List<String> STANDARD_ORDER =
      List.of("PENALTIES", "FEES", "INTEREST", "PRINCIPAL");
  private static final Map<AccrualAccountsForLoan, GLAccountType> TYPES =
      Map.of(
          FUND_SOURCE,
          GLAccountType.ASSET,
          LOAN_PORTFOLIO,
          GLAccountType.ASSET,
          INTEREST_ON_LOANS,
          GLAccountType.INCOME,
          INCOME_FROM_FEES,
          GLAccountType.INCOME,
          INTEREST_RECEIVABLE,
          GLAccountType.ASSET,
          FEES_RECEIVABLE,
          GLAccountType.ASSET,
          PENALTIES_RECEIVABLE,
          GLAccountType.ASSET,
          INCOME_FROM_PENALTIES,
          GLAccountType.INCOME,
          OVERPAYMENT,
          GLAccountType.LIABILITY);
  private final JdbcTemplate jdbc;

  AccountingReadiness assess(CreditAmortizationPreviewData.Preview preview) {
    var configuration =
        jdbc.queryForList(
            "SELECT loan_transaction_strategy_code,accounting_type FROM m_product_loan WHERE id=?",
            preview.loanProductId());
    String strategy =
        configuration.isEmpty()
            ? null
            : (String) configuration.getFirst().get("loan_transaction_strategy_code");
    Integer rule =
        configuration.isEmpty()
            ? null
            : ((Number) configuration.getFirst().get("accounting_type")).intValue();
    boolean allocationVerified =
        FineractStyleLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE.equals(strategy);
    List<Blocker> blockers = new ArrayList<>();
    if (!allocationVerified)
      add(
          blockers,
          "PAYMENT_ALLOCATION_UNVERIFIED",
          "transactionStrategy",
          "The native product does not use the approved penalties, fees, interest, principal strategy.");

    var fees =
        preview.financing().feeAssessments().stream()
            .filter(f -> f.collection() != EXCLUDED)
            .toList();
    var required =
        new ArrayList<>(
            List.of(
                FUND_SOURCE,
                LOAN_PORTFOLIO,
                INTEREST_ON_LOANS,
                INCOME_FROM_PENALTIES,
                OVERPAYMENT));
    var accounting = rule == null ? null : AccountingRuleType.fromInt(rule);
    boolean accrual =
        accounting == AccountingRuleType.ACCRUAL_PERIODIC
            || accounting == AccountingRuleType.ACCRUAL_UPFRONT;
    if (accrual) {
      required.add(INTEREST_RECEIVABLE);
      required.add(PENALTIES_RECEIVABLE);
      if (!fees.isEmpty()) required.add(FEES_RECEIVABLE);
    }
    var mappings = mappings(preview.loanProductId());
    boolean verified = accrual || accounting == AccountingRuleType.CASH_BASED;
    if (!verified)
      add(
          blockers,
          "NATIVE_ACCOUNTING_RULE_UNVERIFIED",
          "accountingRule",
          "An enabled native loan accounting rule is required.");
    for (var role : required) {
      if (hasMapping(mappings, role, null)) continue;
      verified = false;
      add(
          blockers,
          "NATIVE_GL_MAPPING_UNVERIFIED:" + role.name(),
          "mappings",
          "An enabled detail GL account of the required classification is missing or ambiguous.");
    }
    for (long chargeId : fees.stream().mapToLong(fee -> fee.chargeId()).distinct().toArray()) {
      // A charge-specific fee income mapping takes precedence over the product default.
      boolean specific =
          mappings.stream()
              .anyMatch(
                  m ->
                      INCOME_FROM_FEES.name().equals(m.role())
                          && Long.valueOf(chargeId).equals(m.chargeId()));
      if (hasMapping(mappings, INCOME_FROM_FEES, specific ? chargeId : null)) continue;
      verified = false;
      add(
          blockers,
          "NATIVE_FEE_GL_MAPPING_UNVERIFIED:" + chargeId,
          "mappings",
          "The effective fee income mapping is missing, ambiguous or invalid.");
    }

    if (fees.stream().anyMatch(f -> f.recurrence() == FeeRecurrence.ANNUAL))
      add(
          blockers,
          "ANNUAL_FEE_POSTING_UNVERIFIED",
          "fees",
          "Native annual fee posting was not verified.");
    if (fees.stream().anyMatch(f -> f.taxGroupId() != null)
        || preview.blockers().stream().anyMatch(b -> b.code().contains("INTEREST_VAT"))
        || (preview.schedule() != null && preview.schedule().interestVat().source() != null))
      add(
          blockers,
          "VAT_POSTING_UNVERIFIED",
          "vat",
          "The tax group and quotation VAT do not establish native VAT liability or posting.");
    var renewal = preview.financing().renewal();
    var evidence =
        renewal == null ? null : renewalEvidence(renewal.loanId(), preview.businessDate());
    add(
        blockers,
        "QUOTATION_POSTING_EVIDENCE_UNAVAILABLE",
        "accounting",
        "Native repayment and reversal journal evidence for the quoted terms is required to verify posting.");
    return new AccountingReadiness(
        strategy,
        allocationVerified ? STANDARD_ORDER : List.of(),
        allocationVerified,
        rule,
        mappings,
        verified,
        false,
        evidence,
        List.copyOf(blockers));
  }

  private List<GlMapping> mappings(long productId) {
    return jdbc.query(
        "SELECT m.financial_account_type,m.charge_id,m.gl_account_id,a.disabled,a.account_usage,a.classification_enum"
            + " FROM acc_product_mapping m JOIN acc_gl_account a ON a.id=m.gl_account_id"
            + " WHERE m.product_type=? AND m.product_id=? AND m.payment_type IS NULL"
            + " ORDER BY m.financial_account_type,m.charge_id,m.id",
        rs -> {
          List<GlMapping> mappings = new ArrayList<>();
          while (rs.next()) {
            var role = AccrualAccountsForLoan.fromInt(rs.getInt("financial_account_type"));
            var expected = role == null ? null : TYPES.get(role);
            if (expected == null) continue;
            mappings.add(
                new GlMapping(
                    role.name(),
                    rs.getObject("charge_id", Long.class),
                    rs.getLong("gl_account_id"),
                    !rs.getBoolean("disabled")
                        && rs.getInt("account_usage") == GLAccountUsage.DETAIL.getValue()
                        && rs.getInt("classification_enum") == expected.getValue()));
          }
          return List.copyOf(mappings);
        },
        PortfolioProductType.LOAN.getValue(),
        productId);
  }

  private static boolean hasMapping(
      List<GlMapping> mappings, AccrualAccountsForLoan role, Long chargeId) {
    var candidates =
        mappings.stream()
            .filter(
                m ->
                    m.role().equals(role.name())
                        && java.util.Objects.equals(m.chargeId(), chargeId))
            .toList();
    return candidates.size() == 1 && candidates.getFirst().valid();
  }

  private RepaymentEvidence renewalEvidence(long loanId, java.time.LocalDate businessDate) {
    // The financing preview verified visibility and loan ownership before returning this ID.
    return jdbc.queryForObject(
        """
        SELECT COUNT(*) AS total,
          COUNT(CASE WHEN t.is_reversed=true THEN 1 END) AS reversed,
          COALESCE(SUM(CASE WHEN t.is_reversed=false THEN j.entries ELSE 0 END),0) AS journal_rows,
          COALESCE(SUM(CASE WHEN t.is_reversed=true THEN j.entries ELSE 0 END),0) AS reversed_journal_rows
        FROM m_loan_transaction t
        LEFT JOIN (
          SELECT e.loan_transaction_id, COUNT(*) AS entries
          FROM acc_gl_journal_entry e JOIN m_loan_transaction l ON l.id=e.loan_transaction_id
          WHERE l.loan_id=? AND e.entry_date<=? GROUP BY e.loan_transaction_id
        ) j ON j.loan_transaction_id=t.id
        WHERE t.loan_id=? AND t.transaction_type_enum=? AND t.transaction_date<=?
        """,
        (rs, row) ->
            new RepaymentEvidence(
                loanId,
                rs.getLong("total") - rs.getLong("reversed"),
                rs.getLong("reversed"),
                rs.getLong("journal_rows"),
                rs.getLong("reversed_journal_rows")),
        loanId,
        java.sql.Date.valueOf(businessDate),
        loanId,
        LoanTransactionType.REPAYMENT.getValue(),
        java.sql.Date.valueOf(businessDate));
  }

  private static void add(List<Blocker> blockers, String code, String field, String detail) {
    blockers.add(new Blocker(code, EXECUTION, field, detail, null));
  }
}
