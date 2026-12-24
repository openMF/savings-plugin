/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.util.EnumSet;

/** Matching against bank evidence. {@link #RECONCILED} additionally requires settled funds. */
public enum TreasuryReconciliationStatus {
  PENDING,
  /** A counterpart was proposed and awaits confirmation. */
  SUGGESTED,
  DISCREPANCY,
  RECONCILED;

  public boolean canTransitionTo(
      TreasuryReconciliationStatus next, TreasuryProcessingStatus processing) {
    boolean allowed =
        switch (this) {
          case PENDING -> EnumSet.of(SUGGESTED, DISCREPANCY, RECONCILED).contains(next);
          case SUGGESTED -> EnumSet.of(PENDING, DISCREPANCY, RECONCILED).contains(next);
          case DISCREPANCY -> EnumSet.of(SUGGESTED, RECONCILED).contains(next);
          case RECONCILED -> false;
        };
    return allowed && (next != RECONCILED || processing == TreasuryProcessingStatus.SETTLED);
  }
}
