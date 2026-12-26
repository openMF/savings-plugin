/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.service.TreasuryProcessingMonitor.Filter;

/** Filters shared by the lists of the treasury jobs. Unsupported values are refused. */
public class TreasuryProcessingQuery {
  @QueryParam("businessDate")
  @Parameter(description = "yyyy-MM-dd")
  String businessDate;

  @QueryParam("serviceCode")
  @Parameter(description = "Service of the approved configuration")
  String serviceCode;

  @QueryParam("channel")
  String channel;

  @QueryParam("currencyCode")
  String currencyCode;

  @QueryParam("classification")
  @Parameter(description = "CUSTOMER, CREDIT_ACCESSORY or ENTITY")
  String classification;

  @QueryParam("offset")
  @DefaultValue("0")
  int offset;

  @QueryParam("limit")
  @DefaultValue("50")
  @Parameter(description = "1 to 200")
  int limit;

  @QueryParam("orderBy")
  @Parameter(description = "A field of the list; the newest first when omitted")
  String orderBy;

  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC (default)")
  String sortOrder;

  Filter toFilter() {
    return new Filter(
        TreasuryApi.date("businessDate", businessDate),
        blankToNull(serviceCode),
        TreasuryApi.option("channel", TreasuryChannel.class, channel),
        blankToNull(currencyCode),
        TreasuryApi.option("classification", TreasuryClassification.class, classification),
        offset,
        limit,
        blankToNull(orderBy),
        blankToNull(sortOrder));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
