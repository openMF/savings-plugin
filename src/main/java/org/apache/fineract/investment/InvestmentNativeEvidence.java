/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentServicingAccess.number;
import static org.apache.fineract.portfolio.savings.SavingsAccountTransactionType.*;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.savings.DepositAccountOnClosureType;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Bounded, tenant-routed reads of the pinned native account and ledger schema. */
@Component
@RequiredArgsConstructor
class InvestmentNativeEvidence {
  private final JdbcTemplate jdbc;

  InvestmentServicingData.Account account(
      InvestmentServicingData.Cycle cycle, InvestmentApplicationData.Application application) {
    var rows =
        jdbc.query(
            """
        SELECT a.*, t.deposit_amount,t.maturity_date,t.deposit_period,t.deposit_period_frequency_enum,
            t.on_account_closure_enum,t.transfer_interest_to_linked_account,
            t.is_rate_chart_overridden,t.transfer_to_savings_account_id,
            NULLIF(a.total_withhold_tax_derived,0) AS observed_withholding,
            (SELECT COUNT(*) FROM m_savings_account_transaction d
             WHERE d.savings_account_id=a.id AND d.transaction_type_enum=?
             AND d.transaction_date=a.activatedon_date AND NOT d.is_reversed AND NOT d.is_reversal) AS opening_deposits,
            (SELECT SUM(d.amount) FROM m_savings_account_transaction d
             WHERE d.savings_account_id=a.id AND d.transaction_type_enum=?
             AND d.transaction_date=a.activatedon_date AND NOT d.is_reversed AND NOT d.is_reversal) AS amount_funded
        FROM m_savings_account a
        JOIN m_deposit_account_term_and_preclosure t ON t.savings_account_id=a.id
        WHERE a.id=? AND a.client_id=? AND a.group_id IS NULL AND a.product_id=?
            AND a.currency_code=? AND a.deposit_type_enum=?
        """,
            (rs, index) -> {
              var principal = rs.getBigDecimal("deposit_amount");
              if (principal == null || principal.compareTo(cycle.agreedPrincipal()) != 0)
                return null;
              boolean funded =
                  rs.getLong("opening_deposits") == 1
                      && principal.compareTo(rs.getBigDecimal("amount_funded")) == 0;
              return new InvestmentServicingData.Account(
                  cycle.nativeAccountId(),
                  SavingsAccountStatusType.fromInt(rs.getInt("status_enum")).name(),
                  rs.getString("activatedon_date"),
                  rs.getString("start_interest_calculation_date"),
                  rs.getString("maturity_date"),
                  rs.getString("closedon_date"),
                  application.currencyCode(),
                  principal,
                  rs.getBigDecimal("nominal_annual_interest_rate"),
                  rs.getBoolean("is_rate_chart_overridden"),
                  rs.getInt("deposit_period"),
                  rs.getInt("deposit_period_frequency_enum"),
                  rs.getInt("interest_posting_period_enum"),
                  rs.getInt("interest_compounding_period_enum"),
                  rs.getInt("interest_calculation_type_enum"),
                  rs.getInt("interest_calculation_days_in_year_type_enum"),
                  DepositAccountOnClosureType.fromInt(
                          rs.getObject("on_account_closure_enum", Integer.class))
                      .name(),
                  rs.getBoolean("transfer_interest_to_linked_account"),
                  number(rs, "transfer_to_savings_account_id"),
                  funded,
                  rs.getBoolean("withhold_tax"),
                  number(rs, "tax_group_id"),
                  rs.getBigDecimal("total_interest_posted_derived"),
                  rs.getBigDecimal("observed_withholding"));
            },
            DEPOSIT.getValue(),
            DEPOSIT.getValue(),
            cycle.nativeAccountId(),
            application.request().clientId(),
            application.request().productId(),
            application.currencyCode(),
            DepositAccountType.FIXED_DEPOSIT.getValue());
    return rows.size() == 1 ? rows.getFirst() : null;
  }

  List<InvestmentServicingData.Transaction> interest(long account, long after, int limit) {
    return jdbc.query(
        """
        SELECT id,transaction_type_enum,transaction_date,amount,is_reversed,is_reversal,original_transaction_id
        FROM m_savings_account_transaction
        WHERE savings_account_id=? AND id>? AND transaction_type_enum IN (?,?)
        ORDER BY id LIMIT ?
        """,
        (rs, index) ->
            new InvestmentServicingData.Transaction(
                rs.getLong("id"),
                SavingsAccountTransactionType.fromInt(rs.getInt("transaction_type_enum")).name(),
                rs.getString("transaction_date"),
                rs.getBigDecimal("amount"),
                rs.getBoolean("is_reversed"),
                rs.getBoolean("is_reversal"),
                number(rs, "original_transaction_id")),
        account,
        after,
        INTEREST_POSTING.getValue(),
        WITHHOLD_TAX.getValue(),
        limit);
  }

  InvestmentProductData.NativePenalty penalty(long account) {
    var rows =
        jdbc.query(
            """
        SELECT pre_closure_penal_applicable,pre_closure_penal_interest,pre_closure_penal_interest_on_enum
        FROM m_deposit_account_term_and_preclosure WHERE savings_account_id=?
        """,
            (rs, row) ->
                new InvestmentProductData.NativePenalty(
                    rs.getBoolean(1), rs.getBigDecimal(2), rs.getObject(3, Integer.class)),
            account);
    return rows.size() == 1 ? rows.getFirst() : null;
  }

  List<InvestmentServicingData.Transaction> closureWithdrawals(
      long account, LocalDate day, int limit) {
    return jdbc.query(
        """
        SELECT id,transaction_type_enum,transaction_date,amount,is_reversed,is_reversal,original_transaction_id
        FROM m_savings_account_transaction
        WHERE savings_account_id=? AND transaction_date=? AND transaction_type_enum=?
        ORDER BY id LIMIT ?
        """,
        (rs, index) ->
            new InvestmentServicingData.Transaction(
                rs.getLong("id"),
                WITHDRAWAL.name(),
                rs.getString("transaction_date"),
                rs.getBigDecimal("amount"),
                rs.getBoolean("is_reversed"),
                rs.getBoolean("is_reversal"),
                number(rs, "original_transaction_id")),
        account,
        Date.valueOf(day),
        WITHDRAWAL.getValue(),
        limit);
  }

  boolean transferClearingAccountPresent() {
    // Native savings-to-savings journal creation uses financial activity 200.
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT COUNT(*)=1
        FROM acc_gl_financial_activity_account f JOIN acc_gl_account g ON g.id=f.gl_account_id
        WHERE f.financial_activity_type=200 AND NOT g.disabled AND g.classification_enum=2 AND g.account_usage=1
        """,
            Boolean.class));
  }

  List<InvestmentServicingData.Transfer> transfers(
      InvestmentServicingAccess.Context context,
      AccountTransferType type,
      LocalDate fromDate,
      long after,
      int limit) {
    var a = context.application();
    var cycle = context.cycle();
    if (context.nativeAccount() == null) return List.of();
    return jdbc.query(
        """
        SELECT x.id,x.transaction_date,x.amount,x.is_reversed,s.id AS debit,d.id AS credit,
          s.is_reversed AS debit_reversed,d.is_reversed AS credit_reversed,s.is_reversal AS debit_reversal,
          d.is_reversal AS credit_reversal
        FROM m_account_transfer_transaction x
        JOIN m_account_transfer_details b ON b.id=x.account_transfer_details_id
        JOIN m_savings_account_transaction s ON s.id=x.from_savings_transaction_id
        JOIN m_savings_account_transaction d ON d.id=x.to_savings_transaction_id
        JOIN m_savings_account target ON target.id=d.savings_account_id
        WHERE b.from_savings_account_id=? AND b.to_savings_account_id=? AND b.transfer_type=?
          AND b.from_client_id=? AND b.to_client_id=? AND target.client_id=? AND target.group_id IS NULL
          AND target.currency_code=? AND target.deposit_type_enum=?
          AND s.savings_account_id=b.from_savings_account_id AND d.savings_account_id=b.to_savings_account_id
          AND s.transaction_type_enum=? AND d.transaction_type_enum=?
          AND x.amount=s.amount AND x.amount=d.amount AND x.amount>0
          AND x.transaction_date=s.transaction_date AND x.transaction_date=d.transaction_date
          AND x.transaction_date>=? AND x.id>?
        ORDER BY x.id LIMIT ?
        """,
        (rs, index) ->
            new InvestmentServicingData.Transfer(
                rs.getLong("id"),
                type.name(),
                rs.getString("transaction_date"),
                rs.getLong("debit"),
                rs.getLong("credit"),
                rs.getBigDecimal("amount"),
                !rs.getBoolean("is_reversed")
                    && !rs.getBoolean("debit_reversed")
                    && !rs.getBoolean("credit_reversed")
                    && !rs.getBoolean("debit_reversal")
                    && !rs.getBoolean("credit_reversal")),
        cycle.nativeAccountId(),
        cycle.mainAccountId(),
        type.getValue(),
        a.request().clientId(),
        a.request().clientId(),
        a.request().clientId(),
        a.currencyCode(),
        DepositAccountType.SAVINGS_DEPOSIT.getValue(),
        WITHDRAWAL.getValue(),
        DEPOSIT.getValue(),
        Date.valueOf(fromDate),
        after,
        limit);
  }
}
