/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Execution progress, independent of signatures ({@link TreasuryAuthorizationStatus}) and matching
 * ({@link TreasuryReconciliationStatus}). Receipt of a file is only {@link #ACKNOWLEDGED}; it is
 * never settlement.
 */
public enum TreasuryProcessingStatus {
  DRAFT,
  READY_FOR_TRANSMISSION,
  /** Claimed and committed before any I/O, so a crash can never lead to a silent second send. */
  TRANSMITTING,
  TRANSMITTED,
  /** The bank confirmed it received the file. */
  ACKNOWLEDGED,
  /**
   * The bank may or may not have the instruction. It only leaves this state with evidence from the
   * bank, and never back to {@link #READY_FOR_TRANSMISSION}.
   */
  UNCERTAIN,
  /** The bank reported the operation as applied. */
  ACCEPTED,
  /** The movement of funds is confirmed. */
  SETTLED,
  REJECTED,
  /** Confirmed never to have reached the bank. */
  FAILED,
  CANCELLED;

  /** Statuses after which the same transaction may be corrected and sent again. */
  public boolean isReleased() {
    return this == REJECTED || this == FAILED || this == CANCELLED;
  }

  public boolean canTransitionTo(TreasuryProcessingStatus next, TreasuryExecutionMode mode) {
    return (mode == TreasuryExecutionMode.EXTERNAL ? external() : instruction()).contains(next);
  }

  /** The same for a file to Banorte and an order to STP. */
  private Set<TreasuryProcessingStatus> instruction() {
    return switch (this) {
      case DRAFT -> EnumSet.of(READY_FOR_TRANSMISSION, CANCELLED);
      case READY_FOR_TRANSMISSION -> EnumSet.of(TRANSMITTING, CANCELLED);
      case TRANSMITTING -> EnumSet.of(TRANSMITTED, UNCERTAIN, FAILED);
      case TRANSMITTED -> EnumSet.of(ACKNOWLEDGED, ACCEPTED, REJECTED, UNCERTAIN);
      case UNCERTAIN -> EnumSet.of(TRANSMITTED, ACKNOWLEDGED, ACCEPTED, REJECTED, FAILED);
      case ACKNOWLEDGED -> EnumSet.of(ACCEPTED, REJECTED);
      case ACCEPTED -> EnumSet.of(SETTLED, REJECTED);
      case SETTLED, REJECTED, FAILED, CANCELLED -> EnumSet.noneOf(TreasuryProcessingStatus.class);
    };
  }

  private Set<TreasuryProcessingStatus> external() {
    return switch (this) {
      case DRAFT -> EnumSet.of(ACCEPTED, REJECTED, CANCELLED);
      case ACCEPTED -> EnumSet.of(SETTLED, REJECTED);
      default -> EnumSet.noneOf(TreasuryProcessingStatus.class);
    };
  }
}
