/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.provider;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryTransaction;

/**
 * How the institution books a movement once its bank confirmed it, registered as a Spring bean.
 * This module registers none: which accounts are debited and credited, with which charges and on
 * which date, belongs to the accounting policy of each institution, and nothing here guesses it.
 *
 * <p>A rule is used only where the approved configuration names its exact version. It decides
 * neither what is matched nor what is settled.
 */
public interface TreasurySettlementRule {

  /** Which the approved configuration names exactly. */
  String version();

  Assurance assurance();

  /** Whether the policy defines how such a movement is booked. */
  boolean covers(TreasuryTransaction movement);

  /**
   * Books one movement with the platform's own services, inside the database transaction in
   * progress. Nothing else books it: it is called once, and whatever fails undoes all of it. Funds
   * that were held for the payment have been released in the same transaction.
   *
   * @return references of what was posted, or of the earlier posting that already covers it; at
   *     least one
   */
  List<String> book(Settlement settlement);

  /**
   * @param savingsAccountId customer's account that pays or receives, when treasury knows it
   * @param operationDate when the bank booked it
   * @param valueDate as the bank stated it, or null
   * @param businessDate current business date
   * @param evidence statement entry that confirmed it
   */
  record Settlement(
      TreasuryTransaction movement,
      Long savingsAccountId,
      LocalDate operationDate,
      LocalDate valueDate,
      LocalDate businessDate,
      String evidence) {}
}
