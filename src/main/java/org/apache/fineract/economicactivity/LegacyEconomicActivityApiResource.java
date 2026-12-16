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
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/economic-activity-migration")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class LegacyEconomicActivityApiResource {
  private final PlatformSecurityContext security;
  private final LegacyEconomicActivity legacy;

  @GET
  @Operation(
      tags = "Client Economic Activity",
      summary = "Page through scoped legacy reconciliation",
      description =
          "Uses approved exact mappings in active catalog versions. Require READ_CLIENTECONOMICACTIVITY and native read permissions for source values.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegacyEconomicActivity.Page.class)))
  public Response report(
      @QueryParam("afterClientId") @DefaultValue("0") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    var user = EconomicActivityApiResource.reader(security);
    if (after < 0 || limit < 1 || limit > 100) {
      throw EconomicActivityErrors.invalid(
          "pagination",
          "migration.pagination.invalid",
          "Provide a nonnegative cursor and a limit from 1 to 100.");
    }
    return EconomicActivityApiResource.privateResponse(legacy.page(after, limit, user));
  }
}
