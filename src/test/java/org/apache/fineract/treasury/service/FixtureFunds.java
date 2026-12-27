/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.math.BigDecimal;
import org.springframework.jdbc.core.JdbcTemplate;

/** Holds in a table of their own, with the rules of the port and the transaction of the caller. */
final class FixtureFunds implements StpFunds {
  private final JdbcTemplate jdbc;

  FixtureFunds(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void requireAvailable(
      long savingsId, long clientId, String currencyCode, BigDecimal amount) {
    var accounts =
        jdbc.queryForList(
            "SELECT account_balance_derived, status_enum, currency_code FROM m_savings_account"
                + " WHERE id = ? AND client_id = ? FOR UPDATE",
            savingsId,
            clientId);
    if (accounts.isEmpty()) throw refused("paying.account.not.found", "Not found.");
    var account = accounts.getFirst();
    if (((Number) account.get("status_enum")).intValue() != 300
        || !currencyCode.equals(account.get("currency_code")))
      throw refused("paying.account.not.available", "Not available.");
    var held =
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(amount), 0) FROM test_hold WHERE savings_id = ? AND NOT"
                + " released",
            BigDecimal.class,
            savingsId);
    if (((BigDecimal) account.get("account_balance_derived")).subtract(held).compareTo(amount) < 0)
      throw refused("insufficient.funds", "Too little.");
  }

  @Override
  public long hold(
      long savingsId, long clientId, String currencyCode, BigDecimal amount, String reference) {
    requireAvailable(savingsId, clientId, currencyCode, amount);
    return TreasuryJdbc.insert(
        jdbc,
        "INSERT INTO test_hold(savings_id, amount, reference) VALUES (?, ?, ?)",
        savingsId,
        amount,
        reference);
  }

  @Override
  public void release(long savingsId, long holdId) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE test_hold SET released = true WHERE id = ? AND savings_id = ? AND NOT"
                + " released",
            holdId,
            savingsId));
  }
}
