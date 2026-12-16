/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Path("/v1/occupations")
@Produces(MediaType.APPLICATION_JSON)
@Component
@RequiredArgsConstructor
@Tag(
    name = "Occupation Catalog",
    description =
        "SINCO occupation catalog of the tenant (grupos unitarios). Requires"
            + " READ_CLASSIFICATION_CATALOG (or ALL_FUNCTIONS_READ). Search responses carry an"
            + " ETag and Cache-Control: private, no-cache. 404"
            + " error.msg.classification.catalog.unavailable until a version is active.")
public class OccupationCatalogApiResource {
  private static final Family FAMILY = Family.OCCUPATION;

  private final PlatformSecurityContext context;
  private final OccupationCatalogReadService read;

  @GET
  @Path("metadata")
  @Operation(summary = "Catalog versions and active occupation counts")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ClassificationViews.Metadata.class)))
  public Response metadata() {
    authorize();
    return ClassificationResponses.uncached(ClassificationResponses.storage(read::metadata));
  }

  @GET
  @Path("search")
  @Operation(
      summary = "Search occupations by name or code",
      description =
          "An all-digit q (1 to 4 digits) matches SINCO codes by prefix in code order. Other"
              + " text matches names containing every word, ignoring accents and case, ranked as"
              + " in the SCIAN class search.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ClassificationViews.SearchResult.class)))
  @ApiResponse(
      responseCode = "400",
      description =
          "error.msg.classification.search.query.invalid, search.code.too.long or"
              + " search.limit.invalid")
  public Response search(
      @Context Request request,
      @QueryParam("q") @Parameter(example = "ingeniero") String query,
      @QueryParam("limit") @DefaultValue("20") @Parameter(description = "1 to 50", example = "20")
          String limit) {
    authorize();
    int count = limit.matches("[0-9]{1,3}") ? Integer.parseInt(limit) : -1;
    var catalog = ClassificationResponses.storage(read::activeCatalog);
    ClassificationSearch.of(query, count, FAMILY.entryCodeLength);
    return ClassificationResponses.conditional(
        request, FAMILY, catalog, () -> read.search(catalog, query, count));
  }

  @GET
  @Path("id/{id}")
  @Operation(
      summary = "Get an occupation by its internal id",
      description = "Resolves ids stored by other records, in any imported version.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ClassificationViews.Occupation.class)))
  @ApiResponse(responseCode = "404", description = "error.msg.classification.occupation.not.found")
  public Response byId(@PathParam("id") long id) {
    authorize();
    return ClassificationResponses.uncached(ClassificationResponses.storage(() -> read.byId(id)));
  }

  private void authorize() {
    context.authenticatedUser().validateHasReadPermission("CLASSIFICATION_CATALOG");
  }
}
