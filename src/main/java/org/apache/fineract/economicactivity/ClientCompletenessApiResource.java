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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/clients/{clientId}/completeness")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class ClientCompletenessApiResource {
  private final PlatformSecurityContext security;
  private final ClientCompletenessService completeness;

  @GET
  @Operation(
      tags = "Client Economic Activity",
      summary = "Calculate KYC field completeness",
      description =
          "Percentage is null if a required source is unavailable. "
              + "A complete file describes field coverage only.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = EconomicActivityViews.Completeness.class)))
  public Response completeness(@PathParam("clientId") long client) {
    return EconomicActivityApiResource.privateResponse(
        completeness.calculate(client, EconomicActivityApiResource.reader(security)));
  }
}
