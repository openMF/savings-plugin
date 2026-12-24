/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Folio of one expense of one credit. The customer and credit are the native records; without a
 * folio an accessory payment cannot be recorded, and so cannot enter a batch.
 *
 * @param transactionId treasury transaction that pays it, once recorded
 */
public record CreditAccessoryReference(
    long id,
    String folio,
    long officeId,
    long clientId,
    long loanId,
    Type type,
    String currencyCode,
    BigDecimal amount,
    LocalDate businessDate,
    Status status,
    Long transactionId,
    long createdBy,
    Instant createdAt) {

  public enum Type {
    APPRAISAL,
    GPS,
    INSURANCE,
    LEGAL,
    COMMISSION,
    OTHER
  }

  public enum Status {
    GENERATED,
    LINKED,
    CANCELLED
  }
}
