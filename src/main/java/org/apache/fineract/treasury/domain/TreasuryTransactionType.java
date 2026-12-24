/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import static org.apache.fineract.treasury.domain.TreasuryClassification.*;
import static org.apache.fineract.treasury.domain.TreasuryDirection.*;

/** Business meaning of a movement. Each type belongs to exactly one classification. */
public enum TreasuryTransactionType {
  REFERENCED_DEPOSIT(CUSTOMER, INCOMING, null, false),
  CUSTOMER_WITHDRAWAL(CUSTOMER, OUTGOING, null, false),
  CREDIT_DISBURSEMENT(CUSTOMER, OUTGOING, null, true),
  STP_INCOMING(CUSTOMER, INCOMING, TreasuryChannel.STP, false),
  STP_OUTGOING(CUSTOMER, OUTGOING, TreasuryChannel.STP, false),
  CREDIT_ACCESSORY(TreasuryClassification.CREDIT_ACCESSORY, OUTGOING, null, true),
  OPERATIONAL_INCOME(ENTITY, INCOMING, null, false),
  OPERATIONAL_EXPENSE(ENTITY, OUTGOING, null, false),
  SUPPLIER_PAYMENT(ENTITY, OUTGOING, null, false),
  SERVICE_PAYMENT(ENTITY, OUTGOING, null, false),
  INTERNAL_TREASURY_MOVEMENT(ENTITY, null, null, false),
  PAYROLL(ADMINISTRATIVE, null, null, false),
  OTHER_ADMINISTRATIVE(ADMINISTRATIVE, null, null, false),
  UNCLASSIFIED(TreasuryClassification.UNCLASSIFIED, null, null, false);

  private final TreasuryClassification classification;
  private final TreasuryDirection direction;
  private final TreasuryChannel channel;
  private final boolean loanRequired;

  TreasuryTransactionType(
      TreasuryClassification classification,
      TreasuryDirection direction,
      TreasuryChannel channel,
      boolean loanRequired) {
    this.classification = classification;
    this.direction = direction;
    this.channel = channel;
    this.loanRequired = loanRequired;
  }

  public TreasuryClassification classification() {
    return classification;
  }

  /**
   * Why evidence contradicts this type, or {@code null} when it fits. Customer types need their
   * customer, accessories also their credit and folio, and the institution's own movements must not
   * carry any customer data.
   */
  public String contradiction(
      TreasuryDirection actualDirection,
      TreasuryChannel actualChannel,
      boolean hasClient,
      boolean hasLoan,
      boolean hasAccessory) {
    if (this == UNCLASSIFIED) return null;
    if (direction != null && direction != actualDirection) return "DIRECTION_MISMATCH";
    if (channel != null && channel != actualChannel) return "CHANNEL_MISMATCH";
    if ((this == CREDIT_ACCESSORY) != hasAccessory)
      return hasAccessory ? "UNEXPECTED_FOLIO" : "FOLIO_REQUIRED";
    boolean customerFunds =
        classification == CUSTOMER || classification == TreasuryClassification.CREDIT_ACCESSORY;
    if (customerFunds && !hasClient) return "CUSTOMER_REQUIRED";
    if (loanRequired && !hasLoan) return "CREDIT_REQUIRED";
    if (!customerFunds && (hasClient || hasLoan)) return "UNEXPECTED_CUSTOMER";
    return null;
  }
}
