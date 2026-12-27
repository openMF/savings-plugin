/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox;
import org.apache.fineract.treasury.service.TreasuryTransactionStore;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/transactions")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury transactions",
    description = "Movements recorded for a batch. Recording one never moves money")
@RequiredArgsConstructor
public class TreasuryTransactionsApiResource {
  private final TreasuryTransactionStore transactions;
  private final TreasuryAuthorizationInbox inbox;

  @POST
  @Operation(
      summary = "Record a movement",
      description =
          "Needs CREATE_TREASURY_TRANSACTION. The classification comes from the approved rules and"
              + " cannot be stated. Repeating a request under its idempotencyKey returns the first"
              + " record.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryTransaction.class)))
  public Response record(
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.NewTransaction.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.NewTransaction.class);
          return inbox.masked(
              transactions.record(
                  new TreasuryTransactionStore.NewTransaction(
                      request.sourceSystem(),
                      request.sourceCategory(),
                      request.idempotencyKey(),
                      TreasuryApi.required("officeId", request.officeId()),
                      request.businessDate(),
                      request.direction(),
                      request.channel(),
                      request.executionMode(),
                      request.currencyCode(),
                      request.amount(),
                      request.clientId(),
                      request.loanId(),
                      request.accessoryFolio(),
                      request.sourceAccountReference(),
                      request.destinationAccountReference(),
                      request.externalReference())));
        });
  }

  @GET
  @Path("/{id}")
  @Operation(
      summary = "One movement",
      description = "Customer, loan and destination are withheld without READ_CLIENT.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryTransaction.class)))
  public Response get(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> inbox.masked(transactions.find(id)));
  }

  @GET
  @Path("/{id}/history")
  @Operation(
      summary = "Everything that happened to a movement, oldest first",
      description = "Continue after the last id with afterId.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = TreasuryAuthorizationData.Event.class))))
  public Response history(
      @PathParam("id") long id,
      @QueryParam("afterId") @DefaultValue("0") long afterId,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(
        () -> {
          // Otherwise an unknown movement would look like one without a history.
          transactions.find(id);
          return inbox.movementHistory(id, afterId, limit);
        });
  }

  @POST
  @Path("/{id}/classify")
  @Operation(
      summary = "Classify a movement that the approved rules could not, with a reason",
      description =
          "Needs CLASSIFY_TREASURY_TRANSACTION. The type must fit what is recorded, and a movement"
              + " that was in a batch keeps the classification that was signed.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryTransaction.class)))
  public Response classify(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.Classification.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.Classification.class);
          return inbox.masked(
              transactions.classify(
                  id,
                  TreasuryApi.required("version", request.version()),
                  request.type(),
                  request.reason()));
        });
  }

  @POST
  @Path("/{id}/cancel")
  @Operation(
      summary = "Discard a draft that is not in a batch, with a reason",
      description = "A wrong amount or destination is corrected by discarding and recording again.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryTransaction.class)))
  public Response cancel(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Cancellation.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.Cancellation.class);
          return inbox.masked(
              transactions.advance(
                  id,
                  TreasuryApi.required("version", request.version()),
                  TreasuryProcessingStatus.CANCELLED,
                  null,
                  request.reason()));
        });
  }
}
