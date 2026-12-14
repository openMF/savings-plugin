/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.apache.fineract.baseteller.multideposit.MultiDepositValidation.invalid;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Denomination;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashLine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Validates counted cash against the active denomination catalog of the session currency. */
@Component
@RequiredArgsConstructor
public class MultiDepositCashCounter {

  private final JdbcTemplate jdbc;

  /**
   * Returns the counted lines with catalog values. {@code SUM(value x quantity)} must equal {@code
   * declared} exactly; unknown, inactive, duplicate or mis-valued denominations are rejected.
   */
  public List<Denomination> count(
      final String currencyCode, final List<CashLine> lines, final BigDecimal declared) {
    MultiDepositValidation.validateCashLines(lines, true);
    final Map<String, Catalog> catalog = catalog(currencyCode);
    final List<Denomination> counted = new ArrayList<>();
    BigDecimal total = BigDecimal.ZERO;
    for (CashLine line : lines) {
      final Catalog item = catalog.get(line.denominationId().trim());
      if (item == null) {
        throw invalid(
            "denomination.invalid",
            "Denomination is disabled, unknown or belongs to another currency.");
      }
      if (line.value() != null && line.value().compareTo(item.value()) != 0) {
        throw invalid(
            "denomination.value.mismatch",
            "Denomination value does not match the configured catalog.");
      }
      final long quantity = MultiDepositValidation.quantity(line.quantity());
      if (quantity == 0) {
        continue;
      }
      final BigDecimal lineTotal = item.value().multiply(BigDecimal.valueOf(quantity));
      if (lineTotal.compareTo(MultiDepositValidation.MAX_AMOUNT) >= 0) {
        throw invalid("denomination.overflow", "Counted cash exceeds the supported range.");
      }
      total = total.add(lineTotal);
      counted.add(
          new Denomination(item.identifier(), item.type(), item.value(), quantity, lineTotal));
    }
    if (total.compareTo(declared) != 0) {
      throw invalid(
          "denomination.total",
          "The counted denominations must exactly equal the declared cash amount.");
    }
    counted.sort(
        Comparator.comparing(Denomination::value)
            .reversed()
            .thenComparing(Denomination::denominationId));
    return List.copyOf(counted);
  }

  private Map<String, Catalog> catalog(final String currencyCode) {
    final Map<String, Catalog> catalog = new HashMap<>();
    jdbc.query(
        "SELECT d.identifier,d.denomination_type,d.value,c.decimal_places FROM"
            + " m_service_payment_denomination d JOIN m_organisation_currency c ON"
            + " c.code=d.currency_code WHERE d.currency_code=? AND d.active=true",
        rs -> {
          final BigDecimal value = rs.getBigDecimal(3);
          final String type = rs.getString(2);
          if (value == null
              || value.signum() <= 0
              || value.stripTrailingZeros().scale() > rs.getInt(4)
              || !List.of("BANKNOTE", "BILL", "NOTE", "COIN").contains(type)) {
            throw invalid("denomination.configuration", "Invalid configured cash denomination.");
          }
          catalog.put(
              rs.getString(1),
              new Catalog(rs.getString(1), "COIN".equals(type) ? "COIN" : "BANKNOTE", value));
        },
        currencyCode);
    if (catalog.isEmpty()) {
      throw invalid(
          "denomination.catalog.missing",
          "No active cash denominations are configured for this currency.");
    }
    return catalog;
  }

  private record Catalog(String identifier, String type, BigDecimal value) {}
}
