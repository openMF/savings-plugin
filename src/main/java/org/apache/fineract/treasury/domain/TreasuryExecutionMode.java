/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

/** How the money moves: this decides which lifecycle applies and whether signatures are needed. */
public enum TreasuryExecutionMode {
  /** An instruction this system will send to Banorte, only inside an authorized batch. */
  HOST_TO_HOST,
  /** A payment order this system will send to STP one by one, only inside an authorized batch. */
  PAYMENT_ORDER,
  /**
   * A movement executed elsewhere (customer deposits, incoming STP, bank fees, native postings) and
   * recorded here for control and reconciliation. It can never be transmitted.
   */
  EXTERNAL
}
