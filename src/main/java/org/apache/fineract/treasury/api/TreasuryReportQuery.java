/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.QueryParam;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryReportData.Filter;
import org.apache.fineract.treasury.service.TreasuryReportData.Report;

/**
 * Filters of the reports and their spreadsheet, which therefore show the same movements.
 * Unsupported values are refused.
 */
public class TreasuryReportQuery {
  @QueryParam("fromDate")
  @Parameter(description = "First business date, yyyy-MM-dd; as toDate when only that is stated")
  String fromDate;

  @QueryParam("toDate")
  @Parameter(description = "Last business date, yyyy-MM-dd; today when omitted")
  String toDate;

  @QueryParam("report")
  @Parameter(description = "One of the reports in /filters")
  String report;

  @QueryParam("classification")
  @Parameter(description = "CUSTOMER, CREDIT_ACCESSORY, ENTITY or UNCLASSIFIED")
  String classification;

  @QueryParam("transactionType")
  String transactionType;

  @QueryParam("channel")
  String channel;

  @QueryParam("direction")
  @Parameter(description = "INCOMING or OUTGOING")
  String direction;

  @QueryParam("currencyCode")
  String currencyCode;

  @QueryParam("officeId")
  @Parameter(description = "Exactly this branch, without those below it")
  Long officeId;

  @QueryParam("authorizationStatus")
  String authorizationStatus;

  @QueryParam("processingStatus")
  @Parameter(description = "Discarded drafts are left out unless this is CANCELLED")
  String processingStatus;

  @QueryParam("reconciliationStatus")
  String reconciliationStatus;

  @QueryParam("reference")
  @Parameter(description = "Part of the internal reference")
  String reference;

  @QueryParam("externalReference")
  @Parameter(description = "Exact reference of the bank or STP, or the tracking reference")
  String externalReference;

  @QueryParam("folio")
  @Parameter(description = "Exact folio of a credit accessory; needs READ_CLIENT")
  String folio;

  Filter toFilter() {
    return new Filter(
        TreasuryApi.date("fromDate", fromDate),
        TreasuryApi.date("toDate", toDate),
        TreasuryApi.option("report", Report.class, report),
        TreasuryApi.option("classification", TreasuryClassification.class, classification),
        TreasuryApi.option("transactionType", TreasuryTransactionType.class, transactionType),
        TreasuryApi.option("channel", TreasuryChannel.class, channel),
        TreasuryApi.option("direction", TreasuryDirection.class, direction),
        TreasuryApi.text(currencyCode),
        officeId,
        TreasuryApi.option(
            "authorizationStatus", TreasuryAuthorizationStatus.class, authorizationStatus),
        TreasuryApi.option("processingStatus", TreasuryProcessingStatus.class, processingStatus),
        TreasuryApi.option(
            "reconciliationStatus", TreasuryReconciliationStatus.class, reconciliationStatus),
        TreasuryApi.text(reference),
        TreasuryApi.text(externalReference),
        TreasuryApi.text(folio));
  }
}
