/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Reconstructs drawer balances from posted movements, including settlements with no closing link.
 * Posting time determines which cash was available for a return. The business date identifies the
 * drawer session that received the cash.
 */
public final class CashierCashLedger {

  static final String UNLINKED_SAVINGS_CASH =
      """
      SELECT d.cashier_id, UPPER(d.currency_code) currency, st.transaction_date movement_date, d.amount,
        COALESCE(d.completed_on_utc, d.created_on_utc, CAST(st.transaction_date AS timestamp)) posted_at,
        d.id deposit_id
      FROM m_base_teller_deposit d JOIN drawers dr ON dr.id=d.cashier_id
      JOIN m_savings_account_transaction st ON st.id=d.savings_transaction_id
      WHERE d.status='COMPLETED' AND d.funding_type='CASH'
        AND NOT EXISTS (SELECT 1 FROM m_cashier_transactions ct
          WHERE ct.entity_type='BASE_TELLER_DEPOSIT' AND ct.entity_id=d.id)
        AND (NOT st.is_reversed OR EXISTS (SELECT 1 FROM m_transaction_reversal r
          WHERE r.source_type='SAVINGS_DEPOSIT' AND r.source_id=d.id))
      UNION ALL
      SELECT d.cashier_id, UPPER(d.currency_code), st.transaction_date, d.amount,
        COALESCE(d.completed_on_utc, d.created_on_utc, CAST(st.transaction_date AS timestamp)), NULL
      FROM m_base_teller_savings_opening d JOIN drawers dr ON dr.id=d.cashier_id
      JOIN m_savings_account_transaction st ON st.id=d.initial_deposit_transaction_id
      WHERE d.status='COMPLETED' AND d.funding_type='CASH' AND NOT st.is_reversed
        AND NOT EXISTS (SELECT 1 FROM m_cashier_transactions ct
          WHERE ct.entity_type='BASE_TELLER_SAVINGS_OPENING' AND ct.entity_id=d.id)
      """;

  private static final String MOVEMENTS =
      """
      cashier_transactions AS (
        SELECT ct.*, CASE
          WHEN ct.created_date IS NULL THEN CAST(ct.txn_date AS timestamp)
          WHEN ct.entity_type IN ('BASE_TELLER_SERVICE_PAYMENT', 'BASE_TELLER_CREDIT_PAYMENT',
                                  'BASE_TELLER_RETURNED_CHECK_PAYMENT',
                                  'BASE_TELLER_FX_TRANSACTION') THEN ct.created_date
          WHEN CAST(:nativeOffset AS integer) IS NOT NULL THEN
            ct.created_date - make_interval(secs => CAST(:nativeOffset AS integer))
          ELSE (ct.created_date AT TIME ZONE :nativeZone) AT TIME ZONE 'UTC'
        END posted_at
        FROM m_cashier_transactions ct JOIN drawers d ON d.id=ct.cashier_id
        WHERE ct.txn_type IN (101,102,103,104)
      ), savings_cash AS (%s), funding AS (
        SELECT cashier_id, currency, source_type, source_id, MAX(posted_at) posted_at
        FROM (
          SELECT cashier_id, UPPER(currency_code) currency, entity_type source_type,
            entity_id source_id, posted_at
          FROM cashier_transactions WHERE txn_type IN (101,103)
            AND entity_type IN ('BASE_TELLER_DEPOSIT','BASE_TELLER_SERVICE_PAYMENT',
                                'BASE_TELLER_CREDIT_PAYMENT')
          UNION ALL
          SELECT cashier_id, currency, 'BASE_TELLER_DEPOSIT', deposit_id, posted_at
          FROM savings_cash WHERE deposit_id IS NOT NULL
        ) credits
        GROUP BY cashier_id, currency, source_type, source_id
      ), movements AS (
        SELECT ct.cashier_id, UPPER(ct.currency_code) currency, ct.txn_date movement_date,
          CASE ct.txn_type
            WHEN 101 THEN 'CREDIT'
            WHEN 102 THEN CASE
              WHEN EXISTS (SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_transaction_id=ct.id)
                THEN 'CLOSING_DEBIT'
              WHEN NOT EXISTS (SELECT 1 FROM m_cash_allocation a WHERE a.source_cashier_transaction_id=ct.id)
              AND NOT EXISTS (SELECT 1 FROM m_cash_teller_transfer_currency t WHERE t.source_cashier_transaction_id=ct.id)
              AND NOT EXISTS (SELECT 1 FROM m_cash_drawer_pickup_currency p WHERE p.source_cashier_transaction_id=ct.id)
              AND NOT EXISTS (SELECT 1 FROM m_cash_operation_transaction p WHERE p.cashier_transaction_id=ct.id)
              THEN 'UNASSIGNED_SETTLEMENT' ELSE 'DEBIT' END
            WHEN 103 THEN 'CREDIT'
            WHEN 104 THEN 'DEBIT'
          END kind, ct.txn_amount amount,
          GREATEST(ct.posted_at, (SELECT MAX(r.completed_on_utc) FROM m_cashier_reconciliation r
              WHERE r.cashier_transaction_id=ct.id AND ct.txn_type=102)) posted_at, ct.id sort_id
        FROM cashier_transactions ct
        UNION ALL
        SELECT cashier_id, currency, movement_date, 'CREDIT', amount, posted_at, 0
        FROM savings_cash
        UNION ALL
        SELECT w.cashier_id, UPPER(w.currency_code), w.business_date, 'DEBIT', w.amount,
          COALESCE(w.completed_at AT TIME ZONE 'UTC', CAST(w.business_date AS timestamp)), w.id
        FROM m_base_teller_withdrawal w JOIN drawers dr ON dr.id=w.cashier_id
        WHERE w.method='CASH' AND w.status='COMPLETED'
        UNION ALL
        SELECT r.cashier_id, UPPER(r.currency_code), r.business_date,
          CASE WHEN r.cash_effect<0 THEN 'DEBIT' ELSE 'CREDIT' END, ABS(r.cash_effect),
          GREATEST(COALESCE(r.reversed_at, CAST(r.business_date AS timestamp)), f.posted_at),
          9223372036854775807
        FROM m_transaction_reversal r JOIN drawers dr ON dr.id=r.cashier_id
        -- A legacy reversal cannot precede the original cash movement, even if it started earlier.
        LEFT JOIN funding f ON r.cash_effect<0 AND f.cashier_id=r.cashier_id
          AND f.currency=UPPER(r.currency_code) AND f.source_id=r.source_id
          AND f.source_type=CASE r.source_type
            WHEN 'SAVINGS_DEPOSIT' THEN 'BASE_TELLER_DEPOSIT'
            WHEN 'SERVICE_PAYMENT' THEN 'BASE_TELLER_SERVICE_PAYMENT'
            WHEN 'CREDIT_PAYMENT' THEN 'BASE_TELLER_CREDIT_PAYMENT'
          END
        WHERE r.cash_effect<>0
        UNION ALL
        SELECT r.cashier_id, UPPER(r.currency_code), r.business_date, 'CLOSING_SHORTAGE',
          r.opening_balance+r.cash_inflows-r.cash_outflows-r.previous_settlements
            -COALESCE(r.settled_cash_total,r.cash_total),
          GREATEST(r.completed_on_utc, ct.posted_at), 9223372036854775807
        FROM m_cashier_reconciliation r JOIN drawers dr ON dr.id=r.cashier_id
        LEFT JOIN cashier_transactions ct ON ct.id=r.cashier_transaction_id
        WHERE r.status='COMPLETED'
      )
      """
          .formatted(UNLINKED_SAVINGS_CASH);

  private CashierCashLedger() {}

  /**
   * Returns cash attributed to the requested drawer business date using known movements through the
   * current business date. Later returns through that cutoff can reduce the dated balance.
   */
  public static BigDecimal balanceOn(
      NamedParameterJdbcTemplate jdbc,
      long cashierId,
      String currency,
      LocalDate date,
      LocalDate today) {
    return drawer(jdbc, cashierId, currency, today).days.getOrDefault(date, BigDecimal.ZERO);
  }

  /**
   * Whether the drawer still holds unsettled cash in the currency from any recorded business date.
   */
  static boolean hasUnsettledCash(
      NamedParameterJdbcTemplate jdbc, long cashierId, String currency, LocalDate today) {
    return !drawer(jdbc, cashierId, currency, today).days.isEmpty();
  }

  private static DrawerBalance drawer(
      NamedParameterJdbcTemplate jdbc, long cashierId, String currency, LocalDate today) {
    String sql =
        """
        WITH drawers AS (SELECT :cashierId AS id), %s
        SELECT * FROM movements WHERE currency=UPPER(:currency) AND movement_date<=:today
        ORDER BY posted_at, sort_id
        """
            .formatted(MOVEMENTS);
    var ledger = new DrawerBalance();
    jdbc.query(
        sql,
        replayParameters()
            .addValue("cashierId", cashierId)
            .addValue("currency", currency)
            .addValue("today", today),
        rs -> {
          ledger.apply(
              rs.getObject("movement_date", LocalDate.class),
              Movement.valueOf(rs.getString("kind")),
              rs.getBigDecimal("amount"));
        });
    return ledger;
  }

  /** Returns cashiers in the office with unsettled cash on any recorded business date. */
  public static List<Long> cashiersWithUnsettledCash(
      NamedParameterJdbcTemplate jdbc, long officeId) {
    String sql =
        """
        WITH drawers AS (
          SELECT c.id FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id
          WHERE t.office_id=:officeId
        ), %s
        SELECT * FROM movements WHERE movement_date IS NOT NULL
        ORDER BY cashier_id, currency, posted_at, sort_id
        """
            .formatted(MOVEMENTS);
    record Drawer(long cashierId, String currency) {}
    Map<Drawer, DrawerBalance> drawers = new LinkedHashMap<>();
    jdbc.query(
        sql,
        replayParameters().addValue("officeId", officeId),
        rs -> {
          var drawer = new Drawer(rs.getLong("cashier_id"), rs.getString("currency"));
          drawers
              .computeIfAbsent(drawer, ignored -> new DrawerBalance())
              .apply(
                  rs.getObject("movement_date", LocalDate.class),
                  Movement.valueOf(rs.getString("kind")),
                  rs.getBigDecimal("amount"));
        });
    return drawers.entrySet().stream()
        .filter(entry -> !entry.getValue().days.isEmpty())
        .map(entry -> entry.getKey().cashierId())
        .distinct()
        .toList();
  }

  private static MapSqlParameterSource replayParameters() {
    // Native CashierTransaction writes JVM-local timestamps. The plugin's custody timestamps
    // use UTC. Keep fixed offsets numeric to avoid PostgreSQL's POSIX time zone sign convention.
    ZoneId nativeZone = ZoneId.systemDefault();
    return new MapSqlParameterSource()
        .addValue("nativeZone", nativeZone.getId())
        .addValue(
            "nativeOffset",
            nativeZone.normalized() instanceof ZoneOffset offset ? offset.getTotalSeconds() : null);
  }

  private enum Movement {
    CREDIT,
    DEBIT,
    CLOSING_DEBIT,
    CLOSING_SHORTAGE,
    UNASSIGNED_SETTLEMENT
  }

  private static final class DrawerBalance {
    private final TreeMap<LocalDate, BigDecimal> days = new TreeMap<>();
    private BigDecimal unmatchedDebits = BigDecimal.ZERO;

    void apply(LocalDate date, Movement movement, BigDecimal amount) {
      if (amount.signum() <= 0) return;
      if (movement == Movement.CREDIT) {
        // Legacy transaction-start timestamps can list a refund before its funding.
        BigDecimal matched = unmatchedDebits.min(amount);
        unmatchedDebits = unmatchedDebits.subtract(matched);
        BigDecimal available = amount.subtract(matched);
        if (available.signum() > 0) days.merge(date, available, BigDecimal::add);
        return;
      }
      if (movement == Movement.CLOSING_DEBIT || movement == Movement.CLOSING_SHORTAGE) {
        // Linked settlements and recorded shortages belong solely to the closing's business date.
        debit(date, amount);
        return;
      }
      // A linked movement belongs to its own business date. An unassigned native return
      // consumes the oldest cash still held by this drawer and currency.
      BigDecimal remaining = amount;
      if (movement == Movement.DEBIT) {
        remaining = debit(date, amount);
      }
      while (remaining.signum() > 0 && !days.isEmpty()) {
        remaining = debit(days.firstKey(), remaining);
      }
      unmatchedDebits = unmatchedDebits.add(remaining);
    }

    private BigDecimal debit(LocalDate date, BigDecimal amount) {
      BigDecimal balance = days.getOrDefault(date, BigDecimal.ZERO);
      BigDecimal used = balance.min(amount);
      if (used.compareTo(balance) == 0) {
        days.remove(date);
      } else {
        days.put(date, balance.subtract(used));
      }
      return amount.subtract(used);
    }
  }
}
