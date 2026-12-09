/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Authoritative native evidence for a financing preview. Implementations only read: they never
 * settle, reserve, hold or transfer anything.
 */
public interface CreditFinancingEvidence {
  /** Native payoff of an active loan on a date, or null when native cannot provide it. */
  BigDecimal renewalSettlement(long loanId, LocalDate asOf);

  /** Native available balance of a savings account, or null when unavailable. */
  BigDecimal availableBalance(long savingsAccountId);
}
