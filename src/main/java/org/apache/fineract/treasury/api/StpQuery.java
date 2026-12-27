/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.QueryParam;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpMonitor.Filter;

/** Filters of the list of STP movements. Unsupported values are refused. */
public class StpQuery {
  @QueryParam("businessDate")
  @Parameter(description = "yyyy-MM-dd")
  String businessDate;

  @QueryParam("direction")
  @Parameter(description = "INCOMING or OUTGOING")
  String direction;

  @QueryParam("clientId")
  @Parameter(description = "Needs READ_CLIENT")
  Long clientId;

  @QueryParam("loanId")
  @Parameter(description = "Needs READ_CLIENT")
  Long loanId;

  @QueryParam("processingStatus")
  String processingStatus;

  @QueryParam("currencyCode")
  String currencyCode;

  @QueryParam("classification")
  String classification;

  @QueryParam("reference")
  @Parameter(description = "Internal reference of the movement")
  String reference;

  @QueryParam("externalReference")
  @Parameter(description = "Tracking reference, or the reference that STP assigned")
  String externalReference;

  @QueryParam("batchId")
  Long batchId;

  @QueryParam("unmatched")
  @Parameter(description = "true for movements that a person has to classify")
  Boolean unmatched;

  Filter toFilter() {
    return new Filter(
        TreasuryApi.date("businessDate", businessDate),
        TreasuryApi.option("direction", TreasuryDirection.class, direction),
        clientId,
        loanId,
        TreasuryApi.option("processingStatus", TreasuryProcessingStatus.class, processingStatus),
        TreasuryApi.text(currencyCode),
        TreasuryApi.option("classification", TreasuryClassification.class, classification),
        TreasuryApi.text(reference),
        TreasuryApi.text(externalReference),
        batchId,
        unmatched);
  }
}
