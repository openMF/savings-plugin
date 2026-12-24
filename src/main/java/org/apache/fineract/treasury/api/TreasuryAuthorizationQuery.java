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
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox.Query;

/** Filters of the checker and exception inboxes. Unsupported values are refused, never ignored. */
public class TreasuryAuthorizationQuery {
  @QueryParam("businessDate")
  @Parameter(description = "yyyy-MM-dd")
  String businessDate;

  @QueryParam("transactionType")
  @Parameter(description = "Batches that contain a movement of this type")
  String transactionType;

  @QueryParam("classification")
  String classification;

  @QueryParam("channel")
  String channel;

  @QueryParam("currencyCode")
  String currencyCode;

  @QueryParam("officeId")
  @Parameter(description = "Exactly this office. Requests are always limited to visible offices")
  Long officeId;

  @QueryParam("status")
  @Parameter(
      description =
          "PENDING_CHECKER, PENDING_EXCEPTION, AUTHORIZED, REJECTED or VOIDED. All when omitted")
  String status;

  @QueryParam("reference")
  @Parameter(description = "Part of the reference of the batch or of one of its movements")
  String reference;

  @QueryParam("submittedByMe")
  @DefaultValue("false")
  boolean submittedByMe;

  @QueryParam("offset")
  @DefaultValue("0")
  int offset;

  @QueryParam("limit")
  @DefaultValue("50")
  @Parameter(description = "1 to 200")
  int limit;

  @QueryParam("orderBy")
  @Parameter(
      description =
          "submittedAt (default), businessDate, reference, amount, transactionCount, currencyCode,"
              + " classification, serviceCode, officeName or status")
  String orderBy;

  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC (default)")
  String sortOrder;

  Query toQuery() {
    return new Query(
        TreasuryApi.date("businessDate", businessDate),
        TreasuryApi.option("transactionType", TreasuryTransactionType.class, transactionType),
        TreasuryApi.option("classification", TreasuryClassification.class, classification),
        TreasuryApi.option("channel", TreasuryChannel.class, channel),
        blankToNull(currencyCode),
        officeId,
        TreasuryApi.option("status", TreasuryAuthorizationStatus.class, status),
        blankToNull(reference),
        submittedByMe,
        offset,
        limit,
        blankToNull(orderBy),
        blankToNull(sortOrder));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
