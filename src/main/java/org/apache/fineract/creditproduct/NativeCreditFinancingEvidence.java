/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountReadPlatformService;
import org.springframework.stereotype.Component;

/**
 * Reuses native read services: the payoff is the amount native Fineract quotes for a full
 * prepayment (as {@code GET /loans/{id}/transactions/template?command=prepayLoan}), and the
 * collateral balance is the native available balance. Calls run in the native services' own
 * read-only transactions; a native failure becomes missing evidence, never a guessed amount.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NativeCreditFinancingEvidence implements CreditFinancingEvidence {
  private final LoanReadPlatformService loans;
  private final SavingsAccountReadPlatformService savings;

  @Override
  public BigDecimal renewalSettlement(long loanId, LocalDate asOf) {
    try {
      var template =
          loans.retrieveLoanPrePaymentTemplate(LoanTransactionType.REPAYMENT, loanId, asOf);
      return template == null ? null : template.getAmount();
    } catch (RuntimeException e) {
      log.warn("Native payoff unavailable for loan {}: {}", loanId, e.getClass().getSimpleName());
      return null;
    }
  }

  @Override
  public BigDecimal availableBalance(long savingsAccountId) {
    try {
      var account = savings.retrieveOne(savingsAccountId);
      if (account == null
          || account.getStatus() == null
          || !account.getStatus().isActive()
          || account.getSummary() == null
          || account.getSubStatus() == null
          || (!account.getSubStatus().isNone() && !account.getSubStatus().isBlockCredit()))
        return null;
      var available = account.getSummary().getAvailableBalance();
      if (available == null) return null;
      if (account.isEnforceMinRequiredBalance() && account.getMinRequiredBalance() != null)
        available = available.subtract(account.getMinRequiredBalance());
      return available.max(BigDecimal.ZERO);
    } catch (RuntimeException e) {
      log.warn(
          "Native balance unavailable for savings account {}: {}",
          savingsAccountId,
          e.getClass().getSimpleName());
      return null;
    }
  }
}
