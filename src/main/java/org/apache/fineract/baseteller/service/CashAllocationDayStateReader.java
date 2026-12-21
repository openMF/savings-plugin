package org.apache.fineract.baseteller.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.CashAllocationDayStatus;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationTellerData;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads the day state the cash allocation screen shows: whether the vault and each drawer were
 * opened, the pieces they hold, and registers without a cashier. Read only, and it fails closed:
 * a composition that cannot be trusted is returned as null, never as zero.
 */
@Component
@RequiredArgsConstructor
public class CashAllocationDayStateReader {

  private static final String VAULT_KEY = "VAULT";

  private final JdbcTemplate jdbcTemplate;
  private final CashExchangeInventory inventory;

  /** True when a completed safe/vault opening exists for the office, date and currency. */
  public boolean vaultOpened(final Long officeId, final LocalDate date, final String currency) {
    final Integer count =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_cash_allocation WHERE office_id=? AND business_date=?"
                + " AND LOWER(currency_code)=LOWER(?) AND destination_key=? AND status='COMPLETED'",
            Integer.class,
            officeId,
            date,
            currency,
            VAULT_KEY);
    return count != null && count > 0;
  }

  /**
   * Pieces the vault holds, from the same movements as the vault balance: openings add pieces and
   * head-cashier allocations take them out. Null when the composition is negative or does not add
   * up to {@code vaultBalance}.
   */
  public List<CashAllocationHoldingData> vaultHoldings(
      final Long officeId,
      final LocalDate date,
      final String currency,
      final BigDecimal vaultBalance,
      final List<String> catalogOrder) {
    final Map<String, Long> quantities = new HashMap<>();
    final BigDecimal[] amount = {BigDecimal.ZERO};
    jdbcTemplate.query(
        "SELECT d.denomination_identifier identifier,"
            + " SUM(CASE WHEN a.operation_type='SAFE_VAULT_OPENING' THEN d.quantity"
            + " ELSE -d.quantity END) quantity,"
            + " SUM(CASE WHEN a.operation_type='SAFE_VAULT_OPENING' THEN d.line_total"
            + " ELSE -d.line_total END) amount"
            + " FROM m_cash_allocation a JOIN m_cash_allocation_denomination d"
            + " ON d.allocation_id=a.id"
            + " WHERE a.office_id=? AND a.business_date=? AND LOWER(a.currency_code)=LOWER(?)"
            + " AND a.status='COMPLETED'"
            + " AND a.operation_type IN ('SAFE_VAULT_OPENING','HEAD_CASHIER_ALLOCATION')"
            + " GROUP BY d.denomination_identifier",
        rs -> {
          quantities.put(rs.getString("identifier"), rs.getLong("quantity"));
          amount[0] = amount[0].add(rs.getBigDecimal("amount"));
        },
        officeId,
        date,
        currency);
    if (vaultBalance == null || amount[0].compareTo(vaultBalance) != 0) return null;
    return holdings(quantities, catalogOrder);
  }

  /** Amount each drawer received today, by cashier ID; drawers that received nothing are absent. */
  public Map<Long, BigDecimal> suppliedAmounts(
      final Long officeId, final LocalDate date, final String currency) {
    final Map<Long, BigDecimal> result = new HashMap<>();
    jdbcTemplate.query(
        "SELECT destination_cashier_id,SUM(amount) amount FROM m_cash_allocation"
            + " WHERE office_id=? AND business_date=? AND LOWER(currency_code)=LOWER(?)"
            + " AND status='COMPLETED' AND destination_cashier_id IS NOT NULL"
            + " GROUP BY destination_cashier_id",
        rs -> {
          result.put(rs.getLong("destination_cashier_id"), rs.getBigDecimal("amount"));
        },
        officeId,
        date,
        currency);
    return Map.copyOf(result);
  }

  /** Earliest opened session lacking a completed closing, per drawer in the office and currency. */
  public Map<Long, LocalDate> previousUnclosedBusinessDates(
      final Long officeId, final LocalDate date, final String currency) {
    final Map<Long, LocalDate> result = new HashMap<>();
    jdbcTemplate.query(
        """
        SELECT a.destination_cashier_id, MIN(a.business_date) business_date
        FROM m_cash_allocation a
        JOIN m_cashiers c ON c.id=a.destination_cashier_id
        JOIN m_tellers t ON t.id=c.teller_id AND t.office_id=a.office_id
        JOIN m_cashier_transactions ct ON ct.id=a.destination_cashier_transaction_id
          AND ct.cashier_id=c.id AND ct.txn_type=101 AND ct.txn_date=a.business_date
          AND LOWER(ct.currency_code)=LOWER(a.currency_code)
        WHERE a.office_id=? AND a.business_date<? AND LOWER(a.currency_code)=LOWER(?)
          AND a.status='COMPLETED'
          AND a.operation_type IN ('HEAD_CASHIER_ALLOCATION','OPERATIONAL_TELLER_ALLOCATION')
          AND NOT EXISTS (
            SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_id=c.id
              AND r.business_date=a.business_date AND LOWER(r.currency_code)=LOWER(a.currency_code)
              AND r.status='COMPLETED'
          )
        GROUP BY a.destination_cashier_id
        """,
        rs -> {
          result.put(rs.getLong(1), rs.getObject(2, LocalDate.class));
        },
        officeId,
        date,
        currency);
    return Map.copyOf(result);
  }

  /** IDs of the office's cashiers whose drawer is reconciled for the date and currency. */
  public Set<Long> closedCashiers(final Long officeId, final LocalDate date, final String currency) {
    return Set.copyOf(
        new HashSet<>(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT r.cashier_id FROM m_cashier_reconciliation r"
                    + " JOIN m_cashiers c ON c.id=r.cashier_id"
                    + " JOIN m_tellers t ON t.id=c.teller_id"
                    + " WHERE t.office_id=? AND r.business_date=?"
                    + " AND LOWER(r.currency_code)=LOWER(?)",
                Long.class,
                officeId,
                date,
                currency)));
  }

  /** Same precedence the allocation rules apply: a reconciled drawer is closed before supplied. */
  public static CashAllocationDayStatus dayStatus(
      final Long cashierId, final Map<Long, BigDecimal> supplied, final Set<Long> closed) {
    if (closed.contains(cashierId)) return CashAllocationDayStatus.CLOSED;
    return supplied.containsKey(cashierId)
        ? CashAllocationDayStatus.SUPPLIED
        : CashAllocationDayStatus.NOT_SUPPLIED;
  }

  /**
   * Pieces a drawer holds, from the composition every Base Teller cash operation records. Null when
   * that composition is unavailable: a closed drawer, an open multi-deposit session, or movements
   * without a recorded composition.
   */
  public List<CashAllocationHoldingData> cashierHoldings(
      final Long cashierId,
      final String currency,
      final LocalDate date,
      final List<String> catalogOrder) {
    final Map<String, Long> quantities;
    try {
      quantities = inventory.quantities(cashierId, currency, date);
    } catch (GeneralPlatformDomainRuleException unavailable) {
      return null;
    }
    return holdings(quantities, catalogOrder);
  }

  /** Active tellers of the office that have no cashier assigned for the date. */
  public List<CashAllocationTellerData> unassignedTellers(final Long officeId, final LocalDate date) {
    return jdbcTemplate.query(
        "SELECT t.id,t.name FROM m_tellers t"
            + " WHERE t.office_id=? AND t.state=300"
            + " AND (t.valid_from IS NULL OR t.valid_from<=?)"
            + " AND (t.valid_to IS NULL OR t.valid_to>=?)"
            + " AND NOT EXISTS (SELECT 1 FROM m_cashiers c WHERE c.teller_id=t.id"
            + " AND (c.start_date IS NULL OR c.start_date<=?)"
            + " AND (c.end_date IS NULL OR c.end_date>=?))"
            + " ORDER BY t.name,t.id",
        (rs, row) -> new CashAllocationTellerData(rs.getLong("id"), rs.getString("name")),
        officeId,
        date,
        date,
        date,
        date);
  }

  /**
   * Lists every catalog denomination in catalog order, zero when none are held, then any held
   * denomination missing from the catalog so recorded pieces are never dropped. Null when a quantity
   * is negative.
   */
  static List<CashAllocationHoldingData> holdings(
      final Map<String, Long> quantities, final List<String> catalogOrder) {
    if (quantities.values().stream().anyMatch(quantity -> quantity < 0)) return null;
    final Set<String> identifiers = new LinkedHashSet<>(catalogOrder);
    quantities.entrySet().stream()
        .filter(entry -> entry.getValue() > 0)
        .map(Map.Entry::getKey)
        .sorted()
        .forEach(identifiers::add);
    final List<CashAllocationHoldingData> result = new ArrayList<>(identifiers.size());
    for (final String identifier : identifiers)
      result.add(new CashAllocationHoldingData(identifier, quantities.getOrDefault(identifier, 0L)));
    return List.copyOf(result);
  }
}
