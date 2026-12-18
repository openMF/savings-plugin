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
import org.apache.fineract.baseteller.data.VaultStandardFundData;
import org.apache.fineract.baseteller.data.VaultStandardFundRequest;
import org.apache.fineract.baseteller.service.VaultSettings;
import org.apache.fineract.baseteller.service.VaultStandardFundPlatformService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * Administration of the bill and coin mix each office's vault is usually opened with, per currency
 * (WEB-1747). The cash allocation context returns the usable fund to tellers.
 */
@Path("/v2/base-teller/vault-standard-funds")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Vault Standard Funds")
@RequiredArgsConstructor
public class VaultStandardFundsApiResource {

  private static final Gson GSON = new Gson();

  private final PlatformSecurityContext context;
  private final VaultStandardFundPlatformService service;

  @GET
  @Operation(
      summary = "List vault standard funds",
      description =
          "Requires READ_BASE_TELLER_VAULT_SETTINGS. Lists the offices in the user's hierarchy;"
              + " officeId and currencyCode are optional filters. A fund whose denomination is no"
              + " longer active is returned with usable false and no amount.")
  public List<VaultStandardFundData> retrieve(
      @QueryParam("officeId") final Long officeId,
      @QueryParam("currencyCode") final String currencyCode) {
    context.authenticatedUser().validateHasReadPermission(VaultSettings.RESOURCE);
    return service.retrieve(officeId, currencyCode);
  }

  @PUT
  @Path("/{officeId}/{currencyCode}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Set the standard fund of an office and currency",
      description =
          "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS. Body: {\"denominations\":"
              + " [{\"denominationId\":\"...\",\"quantity\":n}]}. Every denomination must be active"
              + " in the currency's catalog; zero quantities are left out.")
  public VaultStandardFundData set(
      @PathParam("officeId") final Long officeId,
      @PathParam("currencyCode") final String currencyCode,
      final String jsonRequestBody) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    return service.set(officeId, currencyCode, parse(jsonRequestBody));
  }

  @DELETE
  @Path("/{officeId}/{currencyCode}")
  @Operation(
      summary = "Remove the standard fund of an office and currency",
      description = "Requires UPDATE_BASE_TELLER_VAULT_SETTINGS.")
  public Response delete(
      @PathParam("officeId") final Long officeId,
      @PathParam("currencyCode") final String currencyCode) {
    context.authenticatedUser().validateHasPermissionTo(VaultSettings.UPDATE_PERMISSION);
    service.delete(officeId, currencyCode);
    return Response.noContent().build();
  }

  private static VaultStandardFundRequest parse(final String json) {
    try {
      return GSON.fromJson(json, VaultStandardFundRequest.class);
    } catch (JsonParseException | NumberFormatException malformed) {
      throw VaultSettings.failure(
          List.of(
              VaultSettings.error(
                  VaultStandardFundPlatformService.VALIDATION_RESOURCE,
                  "request",
                  "invalid",
                  "Request body is not a valid standard fund.")));
    }
  }
}
