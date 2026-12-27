/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;

/**
 * The customer's money behind an outgoing payment. It stays in the native account: a hold only
 * reserves it. Nothing here debits an account or posts an entry.
 */
interface StpFunds {

  /**
   * Requires that this customer could pay the amount from this account now. Nothing is reserved.
   *
   * @throws org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException
   *     when the account is not theirs, is blocked or has too little
   */
  void requireAvailable(long savingsId, long clientId, String currencyCode, BigDecimal amount);

  /** Checks the same again, reserves the amount and returns the native hold. */
  long hold(
      long savingsId, long clientId, String currencyCode, BigDecimal amount, String reference);

  void release(long savingsId, long holdId);
}
