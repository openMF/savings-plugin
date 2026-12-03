/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentServicingAccess.number;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.savings.productpolicy.ConsolidatedIsrData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** Ledger reads are bounded by one verified investment cycle and its approved transfer routes. */
@Component
@RequiredArgsConstructor
class InvestmentFinancialLedger {
  private final JdbcTemplate jdbc;

  record Transaction(
      long id,
      long account,
      SavingsAccountTransactionType type,
      String date,
      BigDecimal amount,
      boolean reversed,
      boolean reversal,
      Long original) {
    boolean effective() {
      return !reversed && !reversal;
    }
  }

  record Transfer(
      long id,
      AccountTransferType type,
      String date,
      BigDecimal amount,
      String currency,
      int currencyDigits,
      boolean outgoing,
      boolean reversed,
      Transaction debit,
      Transaction credit) {}

  record Journal(
      long id,
      long transaction,
      long gl,
      Long entity,
      String currency,
      JournalEntryType direction,
      BigDecimal amount,
      boolean reversed,
      Long reversal) {}

  List<Transaction> transactions(long account, int limit) {
    return jdbc.query(
        """
        SELECT id,savings_account_id,transaction_type_enum,transaction_date,amount,is_reversed,is_reversal,
             original_transaction_id
        FROM m_savings_account_transaction WHERE savings_account_id=? ORDER BY id LIMIT ?
        """,
        (rs, row) -> transaction(rs, ""),
        account,
        limit);
  }

  List<Transfer> transfers(InvestmentServicingAccess.Context context, int limit) {
    var cycle = context.cycle();
    var a = context.application();
    return jdbc.query(
        """
        SELECT x.id AS transfer_id,d.transfer_type,x.transaction_date,x.amount,x.currency_code,
          x.currency_digits,x.is_reversed,d.from_savings_account_id,
          s.id AS s_id,s.savings_account_id AS s_savings_account_id,
          s.transaction_type_enum AS s_transaction_type_enum,s.transaction_date AS s_transaction_date,
          s.amount AS s_amount,s.is_reversed AS s_is_reversed,s.is_reversal AS s_is_reversal,
          s.original_transaction_id AS s_original_transaction_id,
          t.id AS t_id,t.savings_account_id AS t_savings_account_id,
          t.transaction_type_enum AS t_transaction_type_enum,t.transaction_date AS t_transaction_date,
          t.amount AS t_amount,t.is_reversed AS t_is_reversed,t.is_reversal AS t_is_reversal,
          t.original_transaction_id AS t_original_transaction_id
        FROM m_account_transfer_transaction x
          JOIN m_account_transfer_details d ON d.id=x.account_transfer_details_id
          LEFT JOIN m_savings_account main_account ON main_account.id=?
            AND main_account.client_id=? AND main_account.group_id IS NULL AND main_account.currency_code=?
            AND main_account.deposit_type_enum=?
          LEFT JOIN m_savings_account_transaction s ON s.id=x.from_savings_transaction_id
            AND s.savings_account_id=d.from_savings_account_id
            AND (s.savings_account_id=? OR s.savings_account_id=main_account.id)
          LEFT JOIN m_savings_account_transaction t ON t.id=x.to_savings_transaction_id
            AND t.savings_account_id=d.to_savings_account_id
            AND (t.savings_account_id=? OR t.savings_account_id=main_account.id)
        WHERE (d.from_savings_account_id=? OR d.to_savings_account_id=?)
        ORDER BY x.id LIMIT ?
        """,
        (rs, row) ->
            new Transfer(
                rs.getLong("transfer_id"),
                AccountTransferType.fromInt(rs.getInt("transfer_type")),
                rs.getString("transaction_date"),
                rs.getBigDecimal("amount"),
                rs.getString("currency_code"),
                rs.getInt("currency_digits"),
                rs.getLong("from_savings_account_id") == cycle.nativeAccountId(),
                rs.getBoolean("is_reversed"),
                transaction(rs, "s_"),
                transaction(rs, "t_")),
        cycle.mainAccountId(),
        a.request().clientId(),
        a.currencyCode(),
        DepositAccountType.SAVINGS_DEPOSIT.getValue(),
        cycle.nativeAccountId(),
        cycle.nativeAccountId(),
        cycle.nativeAccountId(),
        cycle.nativeAccountId(),
        limit);
  }

  List<Journal> journals(List<Long> transactions, int limit) {
    if (transactions.isEmpty()) return List.of();
    return new NamedParameterJdbcTemplate(jdbc)
        .query(
            """
        SELECT id,savings_transaction_id,account_id,entity_id,currency_code,type_enum,amount,reversed,reversal_id
        FROM acc_gl_journal_entry WHERE savings_transaction_id IN (:ids) AND NOT manual_entry
        ORDER BY id LIMIT :limit
        """,
            Map.of("ids", transactions, "limit", limit),
            (rs, row) ->
                new Journal(
                    rs.getLong("id"),
                    rs.getLong("savings_transaction_id"),
                    rs.getLong("account_id"),
                    number(rs, "entity_id"),
                    rs.getString("currency_code"),
                    JournalEntryType.fromInt(rs.getInt("type_enum")),
                    rs.getBigDecimal("amount"),
                    rs.getBoolean("reversed"),
                    number(rs, "reversal_id")));
  }

  List<ConsolidatedIsrData.TaxDetail> taxDetails(List<Long> transactions, int limit) {
    if (transactions.isEmpty()) return List.of();
    return new NamedParameterJdbcTemplate(jdbc)
        .query(
            """
        SELECT id,savings_transaction_id,tax_component_id,amount FROM m_savings_account_transaction_tax_details
        WHERE savings_transaction_id IN (:ids) ORDER BY id LIMIT :limit
        """,
            Map.of("ids", transactions, "limit", limit),
            (rs, row) ->
                new ConsolidatedIsrData.TaxDetail(
                    rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getBigDecimal(4)));
  }

  private static Transaction transaction(ResultSet rs, String prefix) throws SQLException {
    var id = number(rs, prefix + "id");
    if (id == null) return null;
    return new Transaction(
        id,
        rs.getLong(prefix + "savings_account_id"),
        SavingsAccountTransactionType.fromInt(rs.getInt(prefix + "transaction_type_enum")),
        rs.getString(prefix + "transaction_date"),
        rs.getBigDecimal(prefix + "amount"),
        rs.getBoolean(prefix + "is_reversed"),
        rs.getBoolean(prefix + "is_reversal"),
        number(rs, prefix + "original_transaction_id"));
  }
}
