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
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.VaultLimitData;
import org.apache.fineract.baseteller.data.VaultLimitRequest;
import org.apache.fineract.baseteller.service.VaultLimitPlatformService;
import org.apache.fineract.baseteller.service.VaultSettings;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * Administration of the most cash each office's vault may be opened with, per currency (WEB-1747).
 * The cash allocation context returns the limit to tellers; only this API changes it.
 */
@Path("/v2/base-teller/vault-limits")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Vault Limits")
@RequiredArgsConstructor
public class VaultLimitsApiResource {

  private static final Gson GSON = new Gson();

  private final PlatformSecurityContext context;
  private final VaultLimitPlatformService service;

  @GET
  @Operation(
      summary = "List vault limits",
      description =
          "Requires READ_BASE_TELLER_VAULT_SETTINGS. Lists the offices in the user's hierarchy;"
              + " officeId and currencyCode are optional filters.")
  public List<VaultLimitData> retrieve(
      @QueryParam("officeId") final Long officeId,
      @QueryParam("currencyCode") final String currencyCode) {
    context.authenticatedUser().validateHasReadPermission(VaultSettings.RESOURCE);
    return service.retrieve(officeId, currencyCode);
  }

  @PUT
  @Path("/{officeId}/{currencyCode}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Set the vault limit of an office and currency",
      description =
          "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS. Creates or replaces the limit. Later vault"
              + " openings above it are rejected; an opening already made today is unchanged.")
  public VaultLimitData set(
      @PathParam("officeId") final Long officeId,
      @PathParam("currencyCode") final String currencyCode,
      final String jsonRequestBody) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    return service.set(officeId, currencyCode, parse(jsonRequestBody));
  }

  @DELETE
  @Path("/{officeId}/{currencyCode}")
  @Operation(
      summary = "Remove the vault limit of an office and currency",
      description = "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS. The vault is then not limited.")
  public Response delete(
      @PathParam("officeId") final Long officeId,
      @PathParam("currencyCode") final String currencyCode) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    service.delete(officeId, currencyCode);
    return Response.noContent().build();
  }

  private static VaultLimitRequest parse(final String json) {
    try {
      return GSON.fromJson(json, VaultLimitRequest.class);
    } catch (JsonParseException | NumberFormatException malformed) {
      throw VaultSettings.failure(
          List.of(
              VaultSettings.error(
                  VaultLimitPlatformService.VALIDATION_RESOURCE,
                  "request", "invalid", "Request body is not a valid vault limit.")));
    }
  }
}
