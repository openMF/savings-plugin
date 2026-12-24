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
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.service.TreasuryConfigurationService;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/configuration/versions")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury configuration",
    description =
        "Limits, services and accounts. Every change is proposed and decided by two users")
@RequiredArgsConstructor
public class TreasuryConfigurationApiResource {
  private final TreasuryConfigurationService configurations;

  @GET
  @Operation(
      summary = "Every version, newest first",
      description =
          "Needs READ_TREASURY. The newest APPROVED version is in force. References to keys and to"
              + " the transport profile are withheld from users who cannot change or approve it.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryConfigurationVersion.class)))
  public Response versions() {
    return TreasuryApi.respond(
        () -> configurations.versions().stream().map(configurations::masked).toList());
  }

  @POST
  @Operation(
      summary = "Propose a complete replacement",
      description =
          "Needs UPDATE_TREASURY_CONFIGURATION. baseVersion is the version the proposal was edited"
              + " from, or 0 when none is in force.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryConfigurationVersion.class)))
  public Response propose(
      @QueryParam("baseVersion") @DefaultValue("0") long baseVersion,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryConfiguration.class)))
          String json) {
    return TreasuryApi.respond(
        () -> configurations.masked(configurations.propose(baseVersion, json)));
  }

  @POST
  @Path("/{version}/approve")
  @Operation(
      summary = "Put a proposal in force",
      description =
          "Needs APPROVE_TREASURY_CONFIGURATION and another user than the proposer. Batches that"
              + " were not sent yet must then be built and signed again.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryConfigurationVersion.class)))
  public Response approve(
      @PathParam("version") long version,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Reason.class)))
          String json) {
    return decide(version, true, json);
  }

  @POST
  @Path("/{version}/reject")
  @Operation(summary = "Reject a proposal, always with a reason")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryConfigurationVersion.class)))
  public Response reject(
      @PathParam("version") long version,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.Reason.class)))
          String json) {
    return decide(version, false, json);
  }

  private Response decide(long version, boolean approve, String json) {
    return TreasuryApi.respond(
        () ->
            configurations.masked(
                configurations.decide(
                    version, approve, TreasuryApi.parse(json, TreasuryApi.Reason.class).reason())));
  }
}
