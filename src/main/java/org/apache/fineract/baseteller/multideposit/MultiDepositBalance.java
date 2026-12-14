/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.apache.fineract.baseteller.multideposit.MultiDepositValidation.invalid;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Balance;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.NextAction;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Shortfall;

/**
 * Remaining-balance arithmetic (RN-01..RN-05). Every figure is an exact {@link BigDecimal} in the
 * session currency's precision; nothing is rounded silently.
 */
public final class MultiDepositBalance {

  private MultiDepositBalance() {}

  /**
   * {@code remaining = received - allocated - change}: the customer's cash still at the counter.
   * {@code available = remaining - reserved}: what a new deposit may use, because reserved cash
   * belongs to an in-flight or uncertain deposit.
   */
  public static Balance of(
      final BigDecimal received,
      final BigDecimal allocated,
      final BigDecimal reserved,
      final BigDecimal change,
      final int decimalPlaces) {
    final BigDecimal remaining = received.subtract(allocated).subtract(change);
    final BigDecimal available = remaining.subtract(reserved);
    if (received.signum() < 0
        || allocated.signum() < 0
        || reserved.signum() < 0
        || change.signum() < 0
        || available.signum() < 0) {
      throw invalid(
          "balance.inconsistent",
          "Session totals are inconsistent; reconcile the session before continuing.");
    }
    return new Balance(
        scale(received, decimalPlaces),
        scale(allocated, decimalPlaces),
        scale(reserved, decimalPlaces),
        scale(change, decimalPlaces),
        scale(available, decimalPlaces),
        scale(remaining, decimalPlaces));
  }

  /** RN-04: a deposit larger than the available cash is never posted. */
  public static Shortfall shortfall(
      final Balance balance,
      final Long savingsAccountId,
      final BigDecimal requested,
      final String currencyCode,
      final int decimalPlaces) {
    if (requested.compareTo(balance.available()) <= 0) {
      return null;
    }
    return new Shortfall(
        savingsAccountId,
        scale(requested, decimalPlaces),
        balance.available(),
        scale(requested.subtract(balance.available()), decimalPlaces),
        currencyCode,
        List.of(NextAction.ADD_CASH, NextAction.MAKE_ANOTHER_DEPOSIT));
  }

  /** Rejects amounts finer than the currency precision instead of rounding them. */
  public static BigDecimal requirePrecision(
      final BigDecimal amount, final int decimalPlaces, final String field) {
    if (amount.stripTrailingZeros().scale() > decimalPlaces) {
      throw invalid(
          field + ".precision",
          field + " has more decimal places than the currency allows (" + decimalPlaces + ").");
    }
    return scale(amount, decimalPlaces);
  }

  /** Rejects amounts that are not a multiple of the currency increment, if one is configured. */
  public static void requireIncrement(
      final BigDecimal amount,
      final Integer inMultiplesOf,
      final int decimalPlaces,
      final String field) {
    if (inMultiplesOf == null || inMultiplesOf <= 0) {
      return;
    }
    final BigDecimal increment = BigDecimal.valueOf(inMultiplesOf).movePointLeft(decimalPlaces);
    if (amount.remainder(increment).signum() != 0) {
      throw invalid(field + ".multiple", field + " must be a multiple of the currency increment.");
    }
  }

  /** Actions the teller may take next; empty for terminal sessions. */
  public static List<NextAction> actions(
      final SessionStatus status, final Balance balance, final boolean unresolved) {
    final List<NextAction> actions = new ArrayList<>();
    if (status == SessionStatus.RECONCILIATION_REQUIRED || unresolved) {
      actions.add(NextAction.RECONCILE);
      return List.copyOf(actions);
    }
    if (!status.acceptsOperations()) {
      return List.of();
    }
    if (balance.available().signum() > 0) {
      actions.add(NextAction.MAKE_ANOTHER_DEPOSIT);
    }
    actions.add(NextAction.ADD_CASH);
    if (balance.remaining().signum() > 0) {
      actions.add(NextAction.FINISH_AND_DELIVER_CHANGE);
    } else if (balance.allocated().signum() > 0) {
      actions.add(NextAction.COMPLETE);
    }
    if (balance.allocated().signum() == 0 && balance.reserved().signum() == 0) {
      actions.add(NextAction.CANCEL);
    }
    return List.copyOf(actions);
  }

  static BigDecimal scale(final BigDecimal amount, final int decimalPlaces) {
    try {
      return amount.setScale(decimalPlaces, RoundingMode.UNNECESSARY);
    } catch (ArithmeticException e) {
      throw invalid("amount.precision", "An amount exceeds the precision of the session currency.");
    }
  }
}
