/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.QueryParam;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryReconciliationMonitor.Filter;

/** Filters of statement entries and of movements to reconcile. Unsupported values are refused. */
public class TreasuryReconciliationQuery {
  @QueryParam("businessDate")
  @Parameter(description = "yyyy-MM-dd: day of the operation, or day on which a movement was due")
  String businessDate;

  @QueryParam("channel")
  String channel;

  @QueryParam("accountReference")
  @Parameter(description = "Configured name of the institution's account")
  String accountReference;

  @QueryParam("officeId")
  @Parameter(description = "Office of the movement, within those of the user")
  Long officeId;

  @QueryParam("transactionType")
  String transactionType;

  @QueryParam("classification")
  String classification;

  @QueryParam("direction")
  @Parameter(description = "INCOMING or OUTGOING, seen from the institution")
  String direction;

  @QueryParam("currencyCode")
  String currencyCode;

  @QueryParam("reference")
  @Parameter(description = "Internal reference of the movement")
  String reference;

  @QueryParam("externalReference")
  @Parameter(description = "Reference of the bank, or tracking reference")
  String externalReference;

  Filter toFilter() {
    return new Filter(
        TreasuryApi.date("businessDate", businessDate),
        TreasuryApi.option("channel", TreasuryChannel.class, channel),
        TreasuryApi.text(accountReference),
        officeId,
        TreasuryApi.option("transactionType", TreasuryTransactionType.class, transactionType),
        TreasuryApi.option("classification", TreasuryClassification.class, classification),
        TreasuryApi.option("direction", TreasuryDirection.class, direction),
        TreasuryApi.text(currencyCode),
        TreasuryApi.text(reference),
        TreasuryApi.text(externalReference));
  }
}
