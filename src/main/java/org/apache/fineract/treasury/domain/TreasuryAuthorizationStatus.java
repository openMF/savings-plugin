/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.util.EnumSet;

/** Signature progress. Only {@link #AUTHORIZED} content can be made ready for transmission. */
public enum TreasuryAuthorizationStatus {
  /** Recorded movements that were executed, and controlled, elsewhere. */
  NOT_REQUIRED,
  UNSUBMITTED,
  PENDING_CHECKER,
  /** Approved by the checker but over a limit: waits for the exception approver. */
  PENDING_EXCEPTION,
  AUTHORIZED,
  REJECTED,
  /** Withdrawn before transmission. */
  VOIDED;

  public boolean canTransitionTo(TreasuryAuthorizationStatus next) {
    return switch (this) {
      case UNSUBMITTED -> EnumSet.of(PENDING_CHECKER, VOIDED).contains(next);
      case PENDING_CHECKER ->
          EnumSet.of(PENDING_EXCEPTION, AUTHORIZED, REJECTED, VOIDED).contains(next);
      case PENDING_EXCEPTION -> EnumSet.of(AUTHORIZED, REJECTED, VOIDED).contains(next);
      case AUTHORIZED -> next == VOIDED;
      case NOT_REQUIRED, REJECTED, VOIDED -> false;
    };
  }
}
