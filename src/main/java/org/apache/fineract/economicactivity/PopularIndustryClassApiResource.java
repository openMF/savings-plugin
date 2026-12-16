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
import org.apache.fineract.classification.IndustryCatalogReadService;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/industry-catalog/classes/popular")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class PopularIndustryClassApiResource {
  private final PlatformSecurityContext security;
  private final EconomicActivityRepository repository;
  private final IndustryCatalogReadService industries;

  @GET
  @Operation(
      tags = "Industry Catalog",
      summary = "Popular SCIAN classes for the authenticated office",
      description =
          "Uses committed saves dated within the most recent 180 tenant business dates. "
              + "The optional officeId must be the caller's office. Limit defaults to 3 and accepts 1 through 50. "
              + "An empty branch falls back to the tenant. Ties follow class code.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = EconomicActivityViews.PopularClasses.class)))
  @ApiResponse(
      responseCode = "403",
      description = "Caller lacks catalog read permission or officeId is not the caller's office.")
  public Response popular(
      @QueryParam("officeId") Long office, @QueryParam("limit") @DefaultValue("3") String limit) {
    var user = security.authenticatedUser();
    user.validateHasReadPermission("CLASSIFICATION_CATALOG");
    long officeId = user.getOffice().getId();
    if (office != null && office != officeId) {
      throw new NoAuthorizationException(
          "The requested office must be the authenticated user's office.");
    }
    int count = limit.matches("[0-9]{1,2}") ? Integer.parseInt(limit) : 0;
    if (count < 1 || count > 50) {
      throw EconomicActivityErrors.invalid(
          "limit", "popular.limit.invalid", "Limit must be between 1 and 50.");
    }
    var businessDate = DateUtils.getBusinessLocalDate();
    var ids = repository.popular(officeId, businessDate, count);
    boolean fallback = ids.isEmpty();
    if (fallback) {
      ids = repository.popular(null, businessDate, count);
    }
    return EconomicActivityApiResource.privateResponse(
        new EconomicActivityViews.PopularClasses(
            officeId, fallback, ids.stream().map(industries::classById).toList()));
  }
}
