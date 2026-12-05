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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.baseteller.service.DenominationCatalogPlatformService;
import org.apache.fineract.baseteller.validation.DenominationCatalogValidator;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * Tenant-level administration of the shared cash denomination catalog. Teller workflows keep
 * reading active denominations from their own context endpoints; none of them is granted access
 * here by its operational permissions.
 */
@Path("/v2/base-teller/denominations")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Denomination Catalog")
@RequiredArgsConstructor
public class DenominationCatalogApiResource {

  private static final Gson GSON = new Gson();

  private final PlatformSecurityContext context;
  private final DenominationCatalogPlatformService service;

  @GET
  @Operation(
      summary = "List registered banknotes and coins, active and inactive",
      description =
          "Requires READ_BASE_TELLER_DENOMINATION_CATALOG. currencyCode is optional and must be"
              + " an enabled currency when given.")
  public List<DenominationCatalogData> retrieve(
      @QueryParam("currencyCode") final String currencyCode) {
    context
        .authenticatedUser()
        .validateHasReadPermission(DenominationCatalogPlatformService.RESOURCE);
    return service.retrieve(currencyCode);
  }

  @POST
  @Operation(
      summary = "Register an approved banknote or coin",
      description =
          "Requires CREATE_BASE_TELLER_DENOMINATION_CATALOG. The identifier and value must be new"
              + " for the currency. Performs no financial posting.")
  public DenominationCatalogData register(final String jsonRequestBody) {
    context
        .authenticatedUser()
        .validateHasPermissionTo(DenominationCatalogPlatformService.CREATE_PERMISSION);
    return service.register(parse(jsonRequestBody));
  }

  @POST
  @Path("/{denominationId}/activate")
  @Operation(
      summary = "Activate an inactive banknote or coin",
      description =
          "Requires ACTIVATE_BASE_TELLER_DENOMINATION_CATALOG. Never changes the identifier, value"
              + " or type; repeating it on an active denomination changes nothing.")
  public DenominationCatalogData activate(@PathParam("denominationId") final Long denominationId) {
    context
        .authenticatedUser()
        .validateHasPermissionTo(DenominationCatalogPlatformService.ACTIVATE_PERMISSION);
    return service.activate(denominationId);
  }

  private static DenominationRegistrationRequest parse(final String json) {
    try {
      return GSON.fromJson(json, DenominationRegistrationRequest.class);
    } catch (JsonParseException | NumberFormatException malformed) {
      throw DenominationCatalogValidator.failure(
          List.of(
              DenominationCatalogValidator.error(
                  "request", "invalid", "Request body is not a valid denomination.")));
    }
  }
}
