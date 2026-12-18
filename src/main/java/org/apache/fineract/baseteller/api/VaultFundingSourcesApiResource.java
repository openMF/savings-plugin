/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.VaultFundingSourceData;
import org.apache.fineract.baseteller.data.VaultFundingSourceRequest;
import org.apache.fineract.baseteller.service.VaultFundingSourcePlatformService;
import org.apache.fineract.baseteller.service.VaultSettings;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * Administration of where vault openings are funded from (WEB-1747). Each source names the GL
 * account an opening funded from it credits. The cash allocation context returns the active ones.
 */
@Path("/v2/base-teller/vault-funding-sources")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Vault Funding Sources")
@RequiredArgsConstructor
public class VaultFundingSourcesApiResource {

  private static final Gson GSON = new Gson();

  private final PlatformSecurityContext context;
  private final VaultFundingSourcePlatformService service;

  @GET
  @Operation(
      summary = "List vault funding sources, active and inactive",
      description = "Requires READ_BASE_TELLER_VAULT_SETTINGS.")
  public List<VaultFundingSourceData> retrieve() {
    context.authenticatedUser().validateHasReadPermission(VaultSettings.RESOURCE);
    return service.retrieve();
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Create a vault funding source",
      description =
          "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS. Body: {\"name\":\"...\",\"glAccountId\":n,"
              + " \"active\":true}. The name is unique regardless of case; the GL account must be"
              + " enabled and allow manual journal entries.")
  public VaultFundingSourceData create(final String jsonRequestBody) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    return service.create(parse(jsonRequestBody));
  }

  @PUT
  @Path("/{sourceId}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Change a vault funding source",
      description =
          "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS. Changes only the fields given; set active"
              + " to false to stop offering the source. Past openings keep the name and account"
              + " they used.")
  public VaultFundingSourceData update(
      @PathParam("sourceId") final Long sourceId, final String jsonRequestBody) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    return service.update(sourceId, parse(jsonRequestBody));
  }

  private static VaultFundingSourceRequest parse(final String json) {
    try {
      return GSON.fromJson(json, VaultFundingSourceRequest.class);
    } catch (JsonParseException | NumberFormatException malformed) {
      throw VaultSettings.failure(
          List.of(
              VaultSettings.error(
                  VaultFundingSourcePlatformService.VALIDATION_RESOURCE,
                  "request",
                  "invalid",
                  "Request body is not a valid funding source.")));
    }
  }
}
