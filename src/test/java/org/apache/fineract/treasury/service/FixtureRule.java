/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.provider.TreasurySettlementRule;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * An accounting policy made up for the tests: one entry per movement, and the balance of the
 * customer when the account is known. It is no suggestion for any institution.
 */
final class FixtureRule implements TreasurySettlementRule {
  static final String VERSION = "TEST-GL-1";

  private final JdbcTemplate jdbc;

  /** Happens after the entry was written, and before anything is committed. */
  volatile Runnable afterwards = () -> {};

  FixtureRule(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String version() {
    return VERSION;
  }

  @Override
  public Assurance assurance() {
    return Assurance.SYNTHETIC;
  }

  @Override
  public boolean covers(TreasuryTransaction movement) {
    return movement.classification() == TreasuryClassification.CUSTOMER;
  }

  @Override
  public List<String> book(Settlement settlement) {
    var movement = settlement.movement();
    var amount =
        movement.direction() == TreasuryDirection.INCOMING
            ? movement.amount()
            : movement.amount().negate();
    if (settlement.savingsAccountId() != null)
      jdbc.update(
          "UPDATE m_savings_account SET account_balance_derived = account_balance_derived + ? WHERE"
              + " id = ?",
          amount,
          settlement.savingsAccountId());
    jdbc.update(
        "INSERT INTO acc_gl_journal_entry(id, amount, transaction_id) SELECT MAX(id) + 1, ?, ?"
            + " FROM acc_gl_journal_entry",
        amount,
        movement.internalReference());
    afterwards.run();
    return List.of("JE-" + movement.internalReference());
  }
}
