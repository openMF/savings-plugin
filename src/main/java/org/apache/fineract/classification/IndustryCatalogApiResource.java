/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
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

@Path("/v1/industry-catalog")
@Produces(MediaType.APPLICATION_JSON)
@Component
@RequiredArgsConstructor
@Tag(
    name = "Industry Catalog",
    description =
        "SCIAN México economic activity catalog of the tenant: browse Sector, Subsector, Rama,"
            + " Subrama and Clase, or search classes. Only six-digit classes are selectable."
            + " Navigation and search serve the active version's active nodes. Requires"
            + " READ_CLASSIFICATION_CATALOG (or ALL_FUNCTIONS_READ). Lookup responses carry an"
            + " ETag and Cache-Control: private, no-cache; send If-None-Match to get 304 while the"
            + " catalog and its risk levels are unchanged. Errors use the native Fineract body;"
            + " 404 error.msg.classification.catalog.unavailable until a version is active.")
public class IndustryCatalogApiResource {
  private static final Family FAMILY = Family.INDUSTRY;

  private final PlatformSecurityContext context;
  private final IndustryCatalogReadService read;

  @GET
  @Path("metadata")
  @Operation(
      summary = "Catalog versions and active class counts",
      description =
          "activeVersion is the authoritative version served by the other endpoints;"
              + " activeEntries counts its active six-digit classes.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ClassificationViews.Metadata.class)))
  public Response metadata() {
    authorize();
    return ClassificationResponses.uncached(ClassificationResponses.storage(read::metadata));
  }

  @GET
  @Path("sectors")
  @Operation(
      summary = "List sectors",
      description = "Ordered by code. Group them in the UI by economicGroup.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = ClassificationViews.Sector.class))))
  public Response sectors(@Context Request request) {
    authorize();
    var catalog = ClassificationResponses.storage(read::activeCatalog);
    return ClassificationResponses.conditional(
        request, FAMILY, catalog, () -> read.sectors(catalog));
  }

  @GET
  @Path("nodes/{code}/children")
  @Operation(
      summary = "List the active children of a node",
      description =
          "A sector (21, 31 or 31-33) lists subsectors, a subsector lists ramas and a subrama lists"
              + " classes in nodes. A rama lists its classes grouped by subrama in subramas.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ClassificationViews.Children.class)))
  @ApiResponse(
      responseCode = "400",
      description =
          "error.msg.classification.industry.node.code.invalid or"
              + " error.msg.classification.industry.node.has.no.children")
  @ApiResponse(
      responseCode = "404",
      description = "error.msg.classification.industry.node.not.found")
  public Response children(
      @Context Request request, @PathParam("code") @Parameter(example = "2111") String code) {
    authorize();
    var catalog = ClassificationResponses.storage(read::activeCatalog);
    return ClassificationResponses.conditional(
        request, FAMILY, catalog, () -> read.children(catalog, code));
  }

  @GET
  @Path("classes/search")
  @Operation(
      summary = "Search classes by name or code",
      description =
          "An all-digit q (1 to 6 digits) matches codes by prefix in code order, so an exact code"
              + " comes first. Other text matches class names containing every word, ignoring"
              + " accents and case: exact names first, then names starting with q, then names with"
              + " a word starting with q, then other matches, each by name and code. Results"
              + " include the full hierarchy.")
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
      @QueryParam("q") @Parameter(example = "gas natural") String query,
      @QueryParam("limit") @DefaultValue("25") @Parameter(description = "1 to 50", example = "25")
          String limit) {
    authorize();
    int count = limit.matches("[0-9]{1,3}") ? Integer.parseInt(limit) : -1;
    var catalog = ClassificationResponses.storage(read::activeCatalog);
    // Validate before the conditional check so malformed queries never answer 304.
    ClassificationSearch.of(query, count, FAMILY.entryCodeLength);
    return ClassificationResponses.conditional(
        request, FAMILY, catalog, () -> read.search(catalog, query, count));
  }

  @GET
  @Path("classes/{code}")
  @Operation(
      summary = "Get a class of the active version by code",
      description = "Inactive classes are returned with active=false so stored choices display.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = ClassificationViews.IndustryClass.class)))
  @ApiResponse(
      responseCode = "400",
      description = "error.msg.classification.industry.class.code.invalid")
  @ApiResponse(
      responseCode = "404",
      description = "error.msg.classification.industry.class.not.found")
  public Response classByCode(
      @Context Request request, @PathParam("code") @Parameter(example = "211112") String code) {
    authorize();
    var catalog = ClassificationResponses.storage(read::activeCatalog);
    return ClassificationResponses.conditional(
        request, FAMILY, catalog, () -> read.classByCode(catalog, code));
  }

  @GET
  @Path("classes/id/{id}")
  @Operation(
      summary = "Get a class by its internal id",
      description =
          "Resolves ids stored by other records, such as legal figure shareholdings, in any"
              + " imported version. catalog and active tell whether it is still selectable.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = ClassificationViews.IndustryClass.class)))
  @ApiResponse(
      responseCode = "404",
      description = "error.msg.classification.industry.class.not.found")
  public Response classById(@PathParam("id") long id) {
    authorize();
    return ClassificationResponses.uncached(
        ClassificationResponses.storage(() -> read.classById(id)));
  }

  private void authorize() {
    context.authenticatedUser().validateHasReadPermission("CLASSIFICATION_CATALOG");
  }
}
