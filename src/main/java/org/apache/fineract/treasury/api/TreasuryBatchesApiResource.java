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
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox;
import org.apache.fineract.treasury.service.TreasuryAuthorizationService;
import org.apache.fineract.treasury.service.TreasuryBatchStore;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/batches")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury batches",
    description =
        "The maker's side: build a batch, check its limits, submit it for signature or withdraw it")
@RequiredArgsConstructor
public class TreasuryBatchesApiResource {
  private final TreasuryBatchStore batches;
  private final TreasuryAuthorizationService authorizations;
  private final TreasuryAuthorizationInbox inbox;

  @POST
  @Operation(
      summary = "Build a draft batch from recorded movements",
      description =
          "Needs CREATE_TREASURY_BATCH. The content of a batch never changes: a correction is a new"
              + " batch, which needs its own signatures.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryBatch.class)))
  public Response create(
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.NewBatch.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.NewBatch.class);
          return batches.create(
              new TreasuryBatchStore.NewBatch(
                  request.serviceCode(), request.idempotencyKey(), request.transactionIds()));
        });
  }

  @GET
  @Operation(
      summary = "Batches of the user's offices, in order of creation",
      description = "Continue with afterId, the id of the last batch received.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryBatch.class)))
  public Response search(
      @QueryParam("businessDate") String businessDate,
      @QueryParam("processingStatus") String processingStatus,
      @QueryParam("authorizationStatus") String authorizationStatus,
      @QueryParam("afterId") @DefaultValue("0") long afterId,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(
        () ->
            batches.search(
                new TreasuryBatchStore.Query(
                    TreasuryApi.date("businessDate", businessDate),
                    TreasuryApi.option(
                        "processingStatus", TreasuryProcessingStatus.class, processingStatus),
                    TreasuryApi.option(
                        "authorizationStatus",
                        TreasuryAuthorizationStatus.class,
                        authorizationStatus),
                    afterId,
                    limit)));
  }

  @GET
  @Path("/{id}")
  @Operation(summary = "One batch")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryBatch.class)))
  public Response get(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> batches.find(id));
  }

  @GET
  @Path("/{id}/limits")
  @Operation(
      summary = "Limits and risk if the batch were submitted now",
      description =
          "Nothing is reserved. A requirement of null means that the batch cannot be submitted.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryLimitEvaluation.class)))
  public Response limits(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> authorizations.evaluate(id));
  }

  @POST
  @Path("/{id}/submit")
  @Operation(
      summary = "Submit a draft for signature",
      description =
          "State the version that was read. exceptionReason is required when a limit is exceeded. A"
              + " submitted batch uses the daily limits until it is rejected or withdrawn.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Detail.class)))
  public Response submit(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Submission.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.Submission.class);
          // The answer needs READ_TREASURY, so its absence must be noticed before submitting.
          batches.find(id);
          authorizations.submit(
              id,
              TreasuryApi.required("version", request.version()),
              request.exceptionReason(),
              request.idempotencyKey());
          return inbox.detail(id);
        });
  }

  @POST
  @Path("/{id}/cancel")
  @Operation(
      summary = "Withdraw a batch before it is sent, with a reason",
      description = "Voids its signatures and returns its movements to draft for correction.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryBatch.class)))
  public Response cancel(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Cancellation.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.Cancellation.class);
          return batches.cancel(
              id, TreasuryApi.required("version", request.version()), request.reason());
        });
  }
}
