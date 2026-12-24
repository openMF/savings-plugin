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
import org.apache.fineract.treasury.service.TreasuryAuthorizationData;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox;
import org.apache.fineract.treasury.service.TreasuryAuthorizationService;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/authorizations")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury authorizations",
    description =
        "Signatures of submitted treasury batches. Signing never sends a file or moves money")
@RequiredArgsConstructor
public class TreasuryAuthorizationsApiResource {
  private final TreasuryAuthorizationInbox inbox;
  private final TreasuryAuthorizationService authorizations;

  @GET
  @Operation(
      summary = "Submitted batches of the user's offices",
      description =
          "Needs READ_TREASURY. The checker inbox is status=PENDING_CHECKER; a maker follows their"
              + " own with submittedByMe=true. permittedActions lists what this user may do with"
              + " each request.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content =
          @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Request.class)))
  public Response search(@BeanParam TreasuryAuthorizationQuery query) {
    return TreasuryApi.respond(() -> inbox.requests(query.toQuery()));
  }

  @GET
  @Path("/{id}")
  @Operation(summary = "Amounts, limits, risk and signatures of one request")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Detail.class)))
  public Response detail(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> inbox.detail(inbox.batchOf(id)));
  }

  @GET
  @Path("/{id}/transactions")
  @Operation(
      summary = "Movements of one request, in file order",
      description = "Customer, loan, folio and destination are withheld without READ_CLIENT.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Line.class)))
  public Response transactions(
      @PathParam("id") long id,
      @QueryParam("offset") @DefaultValue("0") int offset,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(() -> inbox.lines(inbox.batchOf(id), offset, limit));
  }

  @GET
  @Path("/{id}/history")
  @Operation(
      summary = "Append-only history, oldest first",
      description = "Continue with afterId, the id of the last event received.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Event.class)))
  public Response history(
      @PathParam("id") long id,
      @QueryParam("afterId") @DefaultValue("0") long afterId,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(() -> inbox.history(inbox.batchOf(id), afterId, limit));
  }

  @POST
  @Path("/{id}/approve")
  @Operation(
      summary = "Checker's approval",
      description =
          "Needs APPROVE_TREASURY_BATCH and a user who took no part in the batch. A reason is"
              + " required for AMBER and RED requests. A request over a limit then waits for the"
              + " exception approver.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Detail.class)))
  public Response approve(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Decision.class)))
          String json) {
    return decide(id, true, json);
  }

  @POST
  @Path("/{id}/reject")
  @Operation(
      summary = "Checker's rejection, always with a reason",
      description = "Closes the batch and returns its movements to draft for correction.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Detail.class)))
  public Response reject(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Decision.class)))
          String json) {
    return decide(id, false, json);
  }

  private Response decide(long id, boolean approve, String json) {
    return TreasuryApi.respond(
        () -> {
          var decision = TreasuryApi.parse(json, TreasuryApi.Decision.class);
          long batchId = inbox.batchOf(id);
          authorizations.decide(
              batchId,
              decision.contentHash(),
              approve,
              decision.reason(),
              decision.idempotencyKey());
          return inbox.detail(batchId);
        });
  }
}
