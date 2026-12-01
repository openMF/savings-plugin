/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.Blocker;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepositoryWrapper;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountBlockedException;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountDebitsBlockedException;
import org.apache.fineract.savings.productpolicy.MainAccountService;
import org.apache.fineract.savings.productpolicy.ProductTransactionPolicyData.Operation;
import org.apache.fineract.savings.productpolicy.ProductTransactionPolicyData.Outcome;
import org.apache.fineract.savings.productpolicy.ProductTransactionPolicyEvaluator;
import org.apache.fineract.savings.productpolicy.ProductTransactionPolicyResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads the native account through the same transaction manager as MainAccountService. */
@Service
@RequiredArgsConstructor
public class InvestmentFundingAssessment {
  private final MainAccountService mainAccounts;
  private final SavingsAccountRepositoryWrapper accounts;
  private final ProductTransactionPolicyResolver policies;
  private final ProductTransactionPolicyEvaluator evaluator;

  @Transactional
  public List<Blocker> assess(
      InvestmentApplicationData.Request request, String currency, int digits, Integer multiple) {
    var main = mainAccounts.get(request.clientId());
    if (main == null || main.savingsAccountId() != request.fundingAccountId())
      return List.of(Blocker.MAIN_ACCOUNT_UNAVAILABLE);
    var account = accounts.findOneWithNotFoundDetection(request.fundingAccountId());
    if (!Long.valueOf(request.clientId()).equals(account.clientId())
        || account.groupId() != null
        || account.depositAccountType() != DepositAccountType.SAVINGS_DEPOSIT)
      return List.of(Blocker.MAIN_ACCOUNT_UNAVAILABLE);
    if (!main.active()) return List.of(Blocker.MAIN_ACCOUNT_DEBIT_RESTRICTED);
    var nativeCurrency = account.getCurrency();
    if (!currency.equals(nativeCurrency.getCode())
        || digits != nativeCurrency.getDigitsAfterDecimal()
        || (digits == 0
            && !Objects.equals(
                denomination(multiple), denomination(nativeCurrency.getInMultiplesOf()))))
      return List.of(Blocker.MAIN_ACCOUNT_CURRENCY_MISMATCH);
    var today = ThreadLocalContextUtil.getBusinessDate();
    var policy = policies.resolve(account);
    if (policy.decision().outcome() != Outcome.ALLOW
        || evaluator
                .evaluate(
                    policy.policy(),
                    Operation.WITHDRAWAL,
                    request.investmentAmount(),
                    digits,
                    today,
                    today)
                .outcome()
            != Outcome.ALLOW) return List.of(Blocker.MAIN_ACCOUNT_DEBIT_RESTRICTED);
    return debit(account, request.investmentAmount(), today);
  }

  static List<Blocker> debit(SavingsAccount account, BigDecimal amount, LocalDate businessDate) {
    if (!account.isActive()
        || !account.allowWithdrawal()
        || businessDate == null
        || account.getActivationDate() == null
        || businessDate.isBefore(account.getActivationDate())
        || (account.getLockedInUntilDate() != null
            && businessDate.isBefore(account.getLockedInUntilDate())))
      return List.of(Blocker.MAIN_ACCOUNT_DEBIT_RESTRICTED);
    try {
      account.validateForAccountBlock();
      account.validateForDebitBlock();
    } catch (SavingsAccountBlockedException | SavingsAccountDebitsBlockedException e) {
      return List.of(Blocker.MAIN_ACCOUNT_DEBIT_RESTRICTED);
    }
    // Read a native balance. Charges on the target, withdrawal event policy and availability at
    // execution are separate prerequisites, which remain blocked.
    var sourceFee =
        account.isWithdrawalFeeApplicableForTransfer()
            ? account.calculateWithdrawalFee(amount)
            : BigDecimal.ZERO;
    return account.getWithdrawableBalance().compareTo(amount.add(sourceFee)) < 0
        ? List.of(Blocker.INSUFFICIENT_AVAILABLE_FUNDS)
        : List.of();
  }

  private static Integer denomination(Integer value) {
    return value == null ? 0 : value;
  }
}
