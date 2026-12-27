/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import com.google.gson.Gson;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountBlockedException;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountDebitsBlockedException;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The native savings account and its hold, with the same checks as a teller withdrawal. */
@Component
@RequiredArgsConstructor
class NativeStpFunds implements StpFunds {
  private final SavingsAccountAssembler accounts;
  private final SavingsAccountWritePlatformService savings;
  private final FromJsonHelper json;
  private final EntityManager entityManager;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void requireAvailable(
      long savingsId, long clientId, String currencyCode, BigDecimal amount) {
    // The caller's customer was checked before; an account of somebody else looks like a missing
    // one.
    if (jdbc.queryForList(
            "SELECT id FROM m_savings_account WHERE id = ? AND client_id = ? FOR UPDATE",
            Long.class,
            savingsId,
            clientId)
        .isEmpty())
      throw refused("paying.account.not.found", "The account does not belong to this customer.");
    var account = accounts.assembleFrom(savingsId, false);
    // It may have been read before it was locked.
    entityManager.refresh(account);
    if (!isUsable(account) || !currencyCode.equals(account.getCurrency().getCode()))
      throw refused(
          "paying.account.not.available",
          "The account is not active, is blocked, or cannot pay in this currency.");
    if (account.getWithdrawableBalance().compareTo(amount) < 0)
      throw refused("insufficient.funds", "The account does not have the amount available.");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public long hold(
      long savingsId, long clientId, String currencyCode, BigDecimal amount, String reference) {
    requireAvailable(savingsId, clientId, currencyCode, amount);
    var command =
        command(
            savingsId,
            Map.of(
                "locale",
                "en",
                "dateFormat",
                "yyyy-MM-dd",
                "transactionDate",
                TreasuryAccess.today().toString(),
                "transactionAmount",
                amount,
                "reasonForBlock",
                "STP " + reference));
    return savings.holdAmount(savingsId, command).getResourceId();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void release(long savingsId, long holdId) {
    savings.releaseAmount(savingsId, holdId, command(savingsId, Map.of()));
  }

  private static boolean isUsable(SavingsAccount account) {
    try {
      account.validateForAccountBlock();
      account.validateForDebitBlock();
    } catch (SavingsAccountBlockedException | SavingsAccountDebitsBlockedException e) {
      return false;
    }
    LocalDate today = TreasuryAccess.today();
    return account.isActive()
        && account.depositAccountType() == DepositAccountType.SAVINGS_DEPOSIT
        && account.allowWithdrawal()
        && account.getActivationDate() != null
        && !today.isBefore(account.getActivationDate())
        && (account.getLockedInUntilDate() == null || today.isAfter(account.getLockedInUntilDate()))
        && account.getGsim() == null
        && account.groupId() == null;
  }

  private JsonCommand command(long savingsId, Map<String, ?> body) {
    return JsonCommand.fromJsonElement(savingsId, json.parse(new Gson().toJson(body)), json);
  }
}
