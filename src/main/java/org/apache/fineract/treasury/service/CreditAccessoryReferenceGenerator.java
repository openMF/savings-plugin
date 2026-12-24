/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;

/** Issues the folio that ties an accessory expense to its credit and customer. */
public interface CreditAccessoryReferenceGenerator {

  /** Issues one folio per loan and {@code idempotencyKey}, dated today. */
  CreditAccessoryReference generate(NewAccessory request);

  CreditAccessoryReference find(String folio);

  /** Cancels a folio that no transaction uses. */
  CreditAccessoryReference cancel(String folio, String reason);

  record NewAccessory(
      long clientId,
      long loanId,
      CreditAccessoryReference.Type type,
      String currencyCode,
      BigDecimal amount,
      String idempotencyKey) {}
}
