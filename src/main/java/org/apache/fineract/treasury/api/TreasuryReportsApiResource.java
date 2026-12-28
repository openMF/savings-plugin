/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.service.TreasuryReportData;
import org.apache.fineract.treasury.service.TreasuryReportExport;
import org.apache.fineract.treasury.service.TreasuryReports;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/reports")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury reports",
    description =
        "What was recorded about treasury movements, for users with READ_TREASURY and within their"
            + " offices. Money is stated per currency and per owner of the funds. Payroll and other"
            + " administrative movements are not part of any report. Customers, loans and folios"
            + " need READ_CLIENT")
@RequiredArgsConstructor
public class TreasuryReportsApiResource {
  static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

  private final TreasuryReports reports;
  private final TreasuryReportExport exports;

  @GET
  @Path("/filters")
  @Operation(summary = "Values of the filters, limits, and what the current user may see")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryReportData.Options.class)))
  public Response filters() {
    return TreasuryApi.respond(reports::options);
  }

  @GET
  @Path("/summary")
  @Operation(
      summary = "Numbers of the dashboard",
      description =
          "totals has every movement once, by currency, owner and direction. figures overlap and"
              + " must not be added up. A number that is not known is null, and unavailable says"
              + " why.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryReportData.Summary.class)))
  public Response summary(@BeanParam TreasuryReportQuery query) {
    return TreasuryApi.respond(() -> reports.summary(query.toFilter()));
  }

  @GET
  @Path("/transactions")
  @Operation(
      summary = "Movements of a report",
      description =
          "orderBy: recordedAt, businessDate, reference, transactionType, classification, channel,"
              + " direction, currencyCode, amount, authorizationStatus, processingStatus or"
              + " reconciliationStatus.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = TreasuryReportData.Row.class)))
  public Response transactions(
      @BeanParam TreasuryReportQuery query, @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(() -> reports.transactions(query.toFilter(), page.toWindow()));
  }

  @GET
  @Path("/days/{businessDate}")
  @Operation(
      summary = "How one business date stands now",
      description =
          "For head office users. status is COMPLETED only when nothing of the date is outstanding,"
              + " including its reconciliation. recorded is the latest summary of the end of day."
              + " Reading it closes nothing and moves no business date.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryReportData.DayReport.class)))
  public Response day(@PathParam("businessDate") String businessDate) {
    return TreasuryApi.respond(() -> reports.day(TreasuryApi.date("businessDate", businessDate)));
  }

  @GET
  @Path("/export")
  @Produces({XLSX, MediaType.APPLICATION_JSON})
  @Operation(
      summary = "The report as a spreadsheet",
      description =
          "Needs EXPORT_TREASURY_REPORT too. It has the movements of /transactions under the same"
              + " filters. A report over the limit is refused, never cut off. Each export is an"
              + " event of the audit history.")
  @ApiResponse(
      responseCode = "200",
      description = "An XLSX file, with its name in Content-Disposition",
      content = @Content(mediaType = XLSX))
  public Response export(@BeanParam TreasuryReportQuery query) {
    var document = exports.export(query.toFilter());
    return Response.ok(document.content(), XLSX)
        .header("Content-Disposition", "attachment; filename=\"" + document.fileName() + "\"")
        .header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .build();
  }
}
