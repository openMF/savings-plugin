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
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.CreditAccessoryReference.Status;
import org.apache.fineract.treasury.domain.CreditAccessoryReference.Type;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.CreditAccessoryMonitor;
import org.apache.fineract.treasury.service.CreditAccessoryMonitor.CreditAccessory;
import org.apache.fineract.treasury.service.CreditAccessoryReferenceGenerator;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/accessories")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Credit accessories",
    description =
        "Expenses of a credit, such as commissions, and the folio that follows their payment. They"
            + " change neither the balance nor the charges of the credit")
@RequiredArgsConstructor
public class CreditAccessoriesApiResource {
  private final CreditAccessoryReferenceGenerator references;
  private final CreditAccessoryMonitor monitor;

  record NewAccessory(
      Long clientId,
      Long loanId,
      Type type,
      String currencyCode,
      BigDecimal amount,
      String idempotencyKey) {}

  @POST
  @Operation(
      summary = "Issue the folio of an expense",
      description =
          "Needs CREATE_TREASURY_TRANSACTION. The credit must belong to the customer. Repeating a"
              + " request under its idempotencyKey returns the same folio.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditAccessoryReference.class)))
  @ApiResponse(responseCode = "409", description = "The idempotencyKey stands for another request")
  public Response generate(
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = NewAccessory.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, NewAccessory.class);
          return references.generate(
              new CreditAccessoryReferenceGenerator.NewAccessory(
                  TreasuryApi.required("clientId", request.clientId()),
                  TreasuryApi.required("loanId", request.loanId()),
                  request.type(),
                  request.currencyCode(),
                  request.amount(),
                  request.idempotencyKey()));
        });
  }

  @GET
  @Operation(
      summary = "Expenses with how far their payment came",
      description =
          "Needs READ_TREASURY and READ_CLIENT. orderBy: createdAt, businessDate, folio, amount or"
              + " status.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = CreditAccessory.class)))
  public Response accessories(
      @QueryParam("businessDate") String businessDate,
      @QueryParam("clientId") Long clientId,
      @QueryParam("loanId") Long loanId,
      @QueryParam("type") String type,
      @QueryParam("status") String status,
      @QueryParam("currencyCode") String currencyCode,
      @QueryParam("channel") String channel,
      @QueryParam("processingStatus") String processingStatus,
      @QueryParam("externalReference") String externalReference,
      @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(
        () ->
            monitor.accessories(
                new CreditAccessoryMonitor.Filter(
                    TreasuryApi.date("businessDate", businessDate),
                    clientId,
                    loanId,
                    TreasuryApi.option("type", Type.class, type),
                    TreasuryApi.option("status", Status.class, status),
                    TreasuryApi.text(currencyCode),
                    TreasuryApi.option("channel", TreasuryChannel.class, channel),
                    TreasuryApi.option(
                        "processingStatus", TreasuryProcessingStatus.class, processingStatus),
                    TreasuryApi.text(externalReference)),
                page.toWindow()));
  }

  @GET
  @Path("/{folio}")
  @Operation(summary = "One expense and its payment")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditAccessory.class)))
  public Response accessory(@PathParam("folio") String folio) {
    return TreasuryApi.respond(() -> monitor.accessory(folio));
  }

  @POST
  @Path("/{folio}/cancel")
  @Operation(
      summary = "Cancel a folio that no payment uses, with a reason",
      description = "Needs CREATE_TREASURY_TRANSACTION. A cancelled folio is never issued again.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditAccessoryReference.class)))
  public Response cancel(
      @PathParam("folio") String folio,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Reason.class)))
          String json) {
    return TreasuryApi.respond(
        () -> references.cancel(folio, TreasuryApi.parse(json, TreasuryApi.Reason.class).reason()));
  }
}
