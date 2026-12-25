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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox;
import org.apache.fineract.treasury.service.TreasuryAuthorizationService;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/exceptions")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury limit exceptions",
    description =
        "Batches over a limit that a checker referred to an executive. An approval covers one exact"
            + " batch, and never a limit ceiling, a disabled service or a changed configuration")
@RequiredArgsConstructor
public class TreasuryExceptionsApiResource {
  private final TreasuryAuthorizationInbox inbox;
  private final TreasuryAuthorizationService authorizations;

  @GET
  @Operation(
      summary = "Referred batches of the user's offices",
      description =
          "Needs APPROVE_TREASURY_EXCEPTION. The executive inbox is status=PENDING_EXCEPTION. The"
              + " detail, movements and history are those of /v2/treasury/authorizations, which need"
              + " READ_TREASURY, as deciding does.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content =
          @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Request.class)))
  public Response search(@BeanParam TreasuryAuthorizationQuery query) {
    return TreasuryApi.respond(() -> inbox.exceptions(query.toQuery()));
  }

  @POST
  @Path("/{id}/approve")
  @Operation(
      summary = "Executive approval, always with a justification",
      description = "The third signature: neither the maker nor the checker may give it.")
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
  @Operation(summary = "Executive rejection, always with a justification")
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
          authorizations.decideException(
              batchId,
              decision.contentHash(),
              approve,
              decision.reason(),
              decision.idempotencyKey());
          return inbox.detail(batchId);
        });
  }
}
