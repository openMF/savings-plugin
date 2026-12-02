/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.time.LocalDate;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.DepositAccountAssembler;
import org.apache.fineract.portfolio.savings.domain.FixedDepositAccount;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.portfolio.savings.service.DepositAccountInterestCalculationService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

@Component
@ConditionalOnClass(
    name = "org.apache.fineract.portfolio.savings.service.DepositAccountInterestCalculationService")
@RequiredArgsConstructor
class InvestmentCancellationNativeQuote implements InvestmentCancellationQuote {
  private final DepositAccountAssembler accounts;
  private final DepositAccountInterestCalculationService interest;
  private final ConfigurationDomainService configuration;
  private final InvestmentApplicationAccess access;

  @Override
  @Transactional(
      transactionManager = "jpaTransactionManager",
      propagation = Propagation.REQUIRES_NEW,
      readOnly = true)
  public Quote calculate(InvestmentServicingAccess.Context context) {
    access.authorize("READ_FIXEDDEPOSITACCOUNT");
    // Core interest calculation updates the in-memory summary. Always discard the persistence
    // context.
    TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
    var observed = context.nativeAccount();
    var request = context.application().request();
    FixedDepositAccount account;
    try {
      account =
          (FixedDepositAccount)
              accounts.assembleFromInUserScope(observed.id(), DepositAccountType.FIXED_DEPOSIT);
    } catch (SavingsAccountNotFoundException e) {
      return null;
    }
    var businessDate = context.businessDate();
    if (!account.isActive()
        || account.getAccountBalance().signum() <= 0
        || !Objects.equals(account.clientId(), request.clientId())
        || account.groupId() != null
        || !Objects.equals(account.productId(), request.productId())
        || !observed.currency().equals(account.getCurrency().getCode())
        || !LocalDate.parse(observed.activationDate()).equals(account.getActivationDate())
        || !LocalDate.parse(observed.maturityDate()).equals(account.maturityDate())
        || !businessDate.isBefore(account.maturityDate())) return null;
    var through = businessDate.minusDays(1);
    var month = configuration.retrieveFinancialYearBeginningMonth();
    boolean periodEnd = configuration.isSavingsInterestPostingAtCurrentPeriodEnd();
    var base = account.getAccountBalance().subtract(account.totalInterestPosted().getAmount());
    var gross = interest.calculatePreMatureAmount(account, through, false, periodEnd, month);
    var nativeAmount = interest.calculatePreMatureAmount(account, through, true, periodEnd, month);
    var earned = gross.subtract(base);
    return earned.signum() < 0
        ? null
        : new Quote(earned, nativeAmount, gross.subtract(nativeAmount));
  }
}
