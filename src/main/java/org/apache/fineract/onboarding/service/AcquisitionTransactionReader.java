/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.Channel;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TransactionType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Posted deposits and withdrawals of one account, without reversed transactions, reversal entries,
 * interest, charges or any other accounting entry. Reads the milestones, the totals and the latest
 * transactions, never the whole history.
 */
@Component
@RequiredArgsConstructor
class AcquisitionTransactionReader {

  static final int MAX_RECENT = 10;

  private static final String QUALIFYING =
      " WHERE t.savings_account_id = :accountId AND t.is_reversed = false"
          + " AND t.is_reversal = false AND t.transaction_type_enum IN (:types)";

  /** Only a Base Teller record of this very transaction makes it a teller operation. */
  private static final String SELECT =
      "SELECT t.id, t.transaction_type_enum, t.transaction_date, t.created_on_utc, t.amount,"
          + " t.running_balance_derived, pt.value AS payment_type,"
          + " COALESCE(d.id, x.id, w.id) AS teller_operation_id, teller.name AS teller_name,"
          + " staff.display_name AS cashier_name, office.name AS branch_name,"
          + " EXISTS (SELECT 1 FROM m_account_transfer_transaction transfer"
          + " WHERE transfer.from_savings_transaction_id = t.id"
          + " OR transfer.to_savings_transaction_id = t.id) AS transferred"
          + " FROM m_savings_account_transaction t"
          + " LEFT JOIN m_payment_detail pd ON pd.id = t.payment_detail_id"
          + " LEFT JOIN m_payment_type pt ON pt.id = pd.payment_type_id"
          + " LEFT JOIN m_base_teller_deposit d ON d.savings_transaction_id = t.id"
          + " AND d.savings_account_id = t.savings_account_id"
          + " LEFT JOIN m_base_teller_savings_opening x ON x.initial_deposit_transaction_id = t.id"
          + " AND x.savings_account_id = t.savings_account_id"
          + " LEFT JOIN m_base_teller_withdrawal w ON w.savings_transaction_id = t.id"
          + " AND w.account_id = t.savings_account_id"
          + " LEFT JOIN m_tellers teller"
          + " ON teller.id = COALESCE(d.teller_id, x.teller_id, w.teller_id)"
          + " LEFT JOIN m_cashiers cashier"
          + " ON cashier.id = COALESCE(d.cashier_id, x.cashier_id, w.cashier_id)"
          + " LEFT JOIN m_staff staff ON staff.id = cashier.staff_id"
          + " LEFT JOIN m_office office"
          + " ON office.id = COALESCE(d.office_id, x.office_id, w.office_id)"
          + QUALIFYING;

  private final NamedParameterJdbcTemplate jdbcTemplate;

  Transactions read(final Long accountId) {
    final Map<TransactionType, Total> totals = new HashMap<>();
    jdbcTemplate.query(
        "SELECT t.transaction_type_enum, COUNT(*) AS posted, SUM(t.amount) AS total"
            + " FROM m_savings_account_transaction t"
            + QUALIFYING
            + " GROUP BY t.transaction_type_enum",
        parameters(accountId, TransactionType.values()),
        rs -> {
          totals.put(type(rs), new Total(rs.getLong("posted"), rs.getBigDecimal("total")));
        });
    if (totals.isEmpty()) {
      return Transactions.NONE;
    }
    return new Transactions(
        first(accountId, TransactionType.DEPOSIT),
        first(accountId, TransactionType.WITHDRAWAL),
        jdbcTemplate.query(
            SELECT + " ORDER BY t.transaction_date DESC, t.id DESC LIMIT " + MAX_RECENT,
            parameters(accountId, TransactionType.values()),
            (rs, row) -> transaction(rs)),
        totals.getOrDefault(TransactionType.DEPOSIT, Total.ZERO),
        totals.getOrDefault(TransactionType.WITHDRAWAL, Total.ZERO));
  }

  private Transaction first(final Long accountId, final TransactionType type) {
    return jdbcTemplate
        .query(
            SELECT + " ORDER BY t.transaction_date, t.id LIMIT 1",
            parameters(accountId, type),
            (rs, row) -> transaction(rs))
        .stream()
        .findFirst()
        .orElse(null);
  }

  private static Map<String, Object> parameters(
      final Long accountId, final TransactionType... types) {
    return Map.of(
        "accountId",
        accountId,
        "types",
        List.of(types).stream()
            .map(
                type ->
                    type == TransactionType.DEPOSIT
                        ? SavingsAccountTransactionType.DEPOSIT.getValue()
                        : SavingsAccountTransactionType.WITHDRAWAL.getValue())
            .toList());
  }

  private static TransactionType type(final ResultSet rs) throws SQLException {
    return rs.getInt("transaction_type_enum") == SavingsAccountTransactionType.DEPOSIT.getValue()
        ? TransactionType.DEPOSIT
        : TransactionType.WITHDRAWAL;
  }

  private static Transaction transaction(final ResultSet rs) throws SQLException {
    final OffsetDateTime recordedAt = rs.getObject("created_on_utc", OffsetDateTime.class);
    rs.getLong("teller_operation_id");
    final boolean teller = !rs.wasNull();
    final Channel channel;
    if (teller) {
      channel = Channel.TELLER;
    } else {
      channel = rs.getBoolean("transferred") ? Channel.ACCOUNT_TRANSFER : null;
    }
    return new Transaction(
        rs.getLong("id"),
        type(rs),
        rs.getDate("transaction_date").toLocalDate(),
        recordedAt == null ? null : recordedAt.toInstant(),
        rs.getBigDecimal("amount"),
        rs.getBigDecimal("running_balance_derived"),
        channel,
        rs.getString("payment_type"),
        rs.getString("teller_name"),
        rs.getString("cashier_name"),
        rs.getString("branch_name"));
  }

  record Transaction(
      Long id,
      TransactionType type,
      LocalDate date,
      Instant recordedAt,
      BigDecimal amount,
      BigDecimal runningBalance,
      Channel channel,
      String paymentType,
      String teller,
      String cashier,
      String branch) {}

  record Total(long count, BigDecimal amount) {
    static final Total ZERO = new Total(0, BigDecimal.ZERO);
  }

  record Transactions(
      Transaction firstDeposit,
      Transaction firstWithdrawal,
      List<Transaction> recent,
      Total deposits,
      Total withdrawals) {
    static final Transactions NONE =
        new Transactions(null, null, List.of(), Total.ZERO, Total.ZERO);
  }
}
