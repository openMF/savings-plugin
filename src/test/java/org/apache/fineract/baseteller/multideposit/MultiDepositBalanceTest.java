/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Balance;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.NextAction;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.Test;

class MultiDepositBalanceTest {

  private static BigDecimal d(final String value) {
    return new BigDecimal(value);
  }

  @Test
  void remainingDeductsDepositsAndChangeAndAvailableExcludesReservedCash() {
    // RN-01/RN-03: MXN 5,000 received, 3,250 deposited, 500 in flight.
    final Balance balance = MultiDepositBalance.of(d("5000"), d("3250"), d("500"), d("0"), 2);
    assertEquals(d("1750.00"), balance.remaining());
    assertEquals(d("1250.00"), balance.available());
    assertEquals(d("5000.00"), balance.cashReceived());
    assertEquals(2, balance.remaining().scale());
  }

  @Test
  void completedSessionHasNothingRemaining() {
    final Balance balance = MultiDepositBalance.of(d("5000"), d("3250"), d("0"), d("1750"), 2);
    assertEquals(0, balance.remaining().signum());
    assertEquals(0, balance.available().signum());
  }

  @Test
  void inconsistentTotalsNeverProduceANegativeBalance() {
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> MultiDepositBalance.of(d("100"), d("90"), d("20"), d("0"), 2));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> MultiDepositBalance.of(d("100"), d("-1"), d("0"), d("0"), 2));
  }

  @Test
  void shortfallReportsTheExactAdditionalCashAndNextActions() {
    final Balance balance = MultiDepositBalance.of(d("1000"), d("400"), d("0"), d("0"), 2);
    final var shortfall = MultiDepositBalance.shortfall(balance, 7L, d("750.50"), "MXN", 2);
    assertEquals(d("750.50"), shortfall.requestedAmount());
    assertEquals(d("600.00"), shortfall.availableAmount());
    assertEquals(d("150.50"), shortfall.requiredAdditionalCash());
    assertEquals(
        List.of(NextAction.ADD_CASH, NextAction.MAKE_ANOTHER_DEPOSIT), shortfall.actions());
    assertNull(MultiDepositBalance.shortfall(balance, 7L, d("600"), "MXN", 2));
  }

  @Test
  void reservedCashCannotFundAnotherDeposit() {
    final Balance balance = MultiDepositBalance.of(d("1000"), d("0"), d("900"), d("0"), 2);
    assertEquals(
        d("100.00"),
        MultiDepositBalance.shortfall(balance, 1L, d("200"), "USD", 2).requiredAdditionalCash());
  }

  @Test
  void precisionIsRejectedInsteadOfRounded() {
    assertEquals(d("10.50"), MultiDepositBalance.requirePrecision(d("10.5"), 2, "amount"));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> MultiDepositBalance.requirePrecision(d("10.005"), 2, "amount"));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> MultiDepositBalance.requirePrecision(d("1.5"), 0, "amount"));
    assertEquals(d("15"), MultiDepositBalance.requirePrecision(d("15.000"), 0, "amount"));
  }

  @Test
  void currencyIncrementsAreEnforced() {
    MultiDepositBalance.requireIncrement(d("10.50"), 50, 2, "amount");
    MultiDepositBalance.requireIncrement(d("10.53"), null, 2, "amount");
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> MultiDepositBalance.requireIncrement(d("10.53"), 50, 2, "amount"));
  }

  @Test
  void actionsFollowRn03AndRn05() {
    final Balance partial = MultiDepositBalance.of(d("5000"), d("3250"), d("0"), d("0"), 2);
    assertEquals(
        List.of(
            NextAction.MAKE_ANOTHER_DEPOSIT,
            NextAction.ADD_CASH,
            NextAction.FINISH_AND_DELIVER_CHANGE),
        MultiDepositBalance.actions(SessionStatus.OPEN, partial, false));

    final Balance used = MultiDepositBalance.of(d("5000"), d("5000"), d("0"), d("0"), 2);
    assertEquals(
        List.of(NextAction.ADD_CASH, NextAction.COMPLETE),
        MultiDepositBalance.actions(SessionStatus.OPEN, used, false));

    final Balance fresh = MultiDepositBalance.of(d("5000"), d("0"), d("0"), d("0"), 2);
    assertEquals(
        List.of(
            NextAction.MAKE_ANOTHER_DEPOSIT,
            NextAction.ADD_CASH,
            NextAction.FINISH_AND_DELIVER_CHANGE,
            NextAction.CANCEL),
        MultiDepositBalance.actions(SessionStatus.OPEN, fresh, false));
  }

  @Test
  void unresolvedOrTerminalSessionsOfferOnlyReconciliationOrNothing() {
    final Balance balance = MultiDepositBalance.of(d("100"), d("0"), d("50"), d("0"), 2);
    assertEquals(
        List.of(NextAction.RECONCILE),
        MultiDepositBalance.actions(SessionStatus.RECONCILIATION_REQUIRED, balance, false));
    assertEquals(
        List.of(NextAction.RECONCILE),
        MultiDepositBalance.actions(SessionStatus.OPEN, balance, true));
    final Balance done = MultiDepositBalance.of(d("100"), d("100"), d("0"), d("0"), 2);
    assertEquals(List.of(), MultiDepositBalance.actions(SessionStatus.COMPLETED, done, false));
    assertEquals(List.of(), MultiDepositBalance.actions(SessionStatus.CANCELLED, done, false));
  }
}
