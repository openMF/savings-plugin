/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/clients/{clientId}/risk-profile")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class ClientRiskApiResource {
  private final PlatformSecurityContext security;
  private final EconomicActivityService service;

  @GET
  @Operation(
      tags = "Client Economic Activity",
      summary = "Read current risk or preview a proposed pair",
      description =
          "Provide both selection fields with preview=true. "
              + "Preview performs no writes. Overall risk is null when the authoritative transactional score is unavailable.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = EconomicActivityViews.RiskResult.class)))
  @ApiResponse(responseCode = "400", description = "The preview requires valid active selections.")
  public Response risk(
      @PathParam("clientId") long client,
      @QueryParam("preview") @DefaultValue("false") String preview,
      @QueryParam("occupationId") String occupationId,
      @QueryParam("industryClassCode") String industryClassCode) {
    var user = EconomicActivityApiResource.reader(security);
    if (!"true".equals(preview) && !"false".equals(preview)) {
      throw EconomicActivityErrors.invalid("preview", "preview.invalid", "Use true or false.");
    }
    Long occupation = null;
    if (occupationId != null) {
      try {
        occupation = Long.valueOf(occupationId);
      } catch (NumberFormatException ex) {
        throw EconomicActivityErrors.invalid(
            "occupationId", "occupation.invalid", "Select an active occupation.");
      }
    }
    return EconomicActivityApiResource.privateResponse(
        service.risk(client, Boolean.parseBoolean(preview), occupation, industryClassCode, user));
  }
}
