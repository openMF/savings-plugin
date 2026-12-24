/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

/**
 * Whose money a movement is. Groups never share a batch, and only {@link #isTransmissible()} groups
 * can ever reach a bank file: payroll and unknown movements are excluded by construction.
 */
public enum TreasuryClassification {
  /** Movements performed by customers, against the account that holds customer funds. */
  CUSTOMER(true),
  /** Expenses of one credit, identified by a folio and charged to that credit's customer. */
  CREDIT_ACCESSORY(true),
  /** The institution's own income, expenses, suppliers and internal movements. */
  ENTITY(true),
  /** Payroll and other administrative movements. Recorded for separation, never transmitted. */
  ADMINISTRATIVE(false),
  /** No approved rule identified the movement. Needs a person before anything else happens. */
  UNCLASSIFIED(false);

  private final boolean transmissible;

  TreasuryClassification(boolean transmissible) {
    this.transmissible = transmissible;
  }

  public boolean isTransmissible() {
    return transmissible;
  }
}
