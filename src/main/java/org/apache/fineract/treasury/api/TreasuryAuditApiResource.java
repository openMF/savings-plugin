/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.service.TreasuryAuditLog;
import org.apache.fineract.treasury.service.TreasuryAuditLog.Filter;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/audit")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury audit history",
    description =
        "Everything recorded about movements, signatures, files, STP, reconciliation, recovery,"
            + " configuration and exports, for users with READ_TREASURY and within their offices."
            + " It can only be read: the database refuses to change or delete an audit event")
@RequiredArgsConstructor
public class TreasuryAuditApiResource {
  private final TreasuryAuditLog log;

  @GET
  @Operation(
      summary = "Events of a period, the newest first",
      description =
          "Days are calendar days in the time zone of the tenant. orderBy: recordedAt, eventType or"
              + " actor.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = TreasuryAuditLog.Entry.class)))
  public Response entries(
      @QueryParam("fromDate") @Parameter(description = "yyyy-MM-dd; as toDate when omitted")
          String fromDate,
      @QueryParam("toDate") @Parameter(description = "yyyy-MM-dd; today when omitted")
          String toDate,
      @QueryParam("actorId") Long actorId,
      @QueryParam("eventType") @Parameter(description = "One of /filters") String eventType,
      @QueryParam("dimension")
          @Parameter(
              description =
                  "CLASSIFICATION, PROCESSING, AUTHORIZATION (signatures) or RECONCILIATION")
          String dimension,
      @QueryParam("resource") @Parameter(description = "One of /filters") String resource,
      @QueryParam("resourceId") Long resourceId,
      @QueryParam("reference")
          @Parameter(description = "Part of the reference of a movement, batch, file or folio")
          String reference,
      @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(
        () ->
            log.entries(
                new Filter(
                    TreasuryApi.date("fromDate", fromDate),
                    TreasuryApi.date("toDate", toDate),
                    actorId,
                    TreasuryApi.text(eventType),
                    TreasuryApi.option("dimension", Dimension.class, dimension),
                    TreasuryApi.text(resource),
                    resourceId,
                    TreasuryApi.text(reference)),
                page.toWindow()));
  }

  @GET
  @Path("/filters")
  @Operation(summary = "Values of the filters, with everybody who left an event in the period")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuditLog.Options.class)))
  public Response filters(
      @QueryParam("fromDate") String fromDate, @QueryParam("toDate") String toDate) {
    return TreasuryApi.respond(
        () ->
            log.options(
                TreasuryApi.date("fromDate", fromDate), TreasuryApi.date("toDate", toDate)));
  }
}
