/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.InputStream;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.exception.PlatformInternalServerException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.glassfish.jersey.media.multipart.FormDataParam;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

@Path("/v1/geo")
@Produces(MediaType.APPLICATION_JSON)
@Component
@RequiredArgsConstructor
@Slf4j
@Tag(
    name = "Geographic catalog",
    description = "Tenant-scoped SEPOMEX geographic lookup. Requires READ_GEOCATALOG.")
public class GeoCatalogApiResource {
  private final PlatformSecurityContext context;
  private final GeoCatalogReadService read;
  private final GeoCatalogImportService importer;

  @GET
  @Path("countries")
  @Operation(summary = "List catalog countries and committed import availability")
  public List<GeoCatalogReadService.Country> countries() {
    authorizeRead();
    return catalogOperation(read::countries);
  }

  @GET
  @Path("countries/{iso}/states")
  @Operation(summary = "List states in a catalog country")
  public GeoCatalogReadService.Page<GeoCatalogReadService.State> states(
      @PathParam("iso") String iso) {
    authorizeRead();
    return catalogOperation(() -> read.states(iso));
  }

  @GET
  @Path("states/{id}/municipalities")
  @Operation(summary = "Search municipalities within a state by name or word prefix")
  @ApiResponse(responseCode = "200", description = "Scoped results and counts")
  @ApiResponse(responseCode = "400", description = "Invalid state identifier, query or limit")
  public Response municipalities(
      @PathParam("id") String id,
      @QueryParam("q") String query,
      @QueryParam("limit") @DefaultValue("20") String limit) {
    authorizeRead();
    int count = limit.matches("[0-9]{1,3}") ? Integer.parseInt(limit) : -1;
    return cacheable(catalogOperation(() -> read.municipalities(id, query, count)));
  }

  @GET
  @Path("municipalities/{id}/cities")
  @Operation(summary = "List cities and postal codes in a municipality")
  public List<GeoCatalogReadService.City> cities(@PathParam("id") String id) {
    authorizeRead();
    return catalogOperation(() -> read.cities(id));
  }

  @GET
  @Path("cities/{id}/settlements")
  @Operation(summary = "List settlements for a city and postal code")
  public List<GeoCatalogReadService.Settlement> settlements(
      @PathParam("id") String id, @QueryParam("postalCode") String postalCode) {
    authorizeRead();
    return catalogOperation(() -> read.settlements(id, postalCode));
  }

  @GET
  @Path("postal-codes/{cp}")
  @Operation(summary = "Resolve a postal code and its cities and settlements")
  @ApiResponse(
      responseCode = "200",
      description = "Geographic matches",
      content =
          @Content(schema = @Schema(implementation = GeoCatalogReadService.PostalLookup.class)))
  @ApiResponse(responseCode = "400", description = "Invalid postal code format")
  @ApiResponse(responseCode = "404", description = "error.msg.address.postal.code.not.found")
  public Response postalCode(
      @PathParam("cp") String cp, @QueryParam("country") @DefaultValue("MX") String country) {
    authorizeRead();
    return cacheable(catalogOperation(() -> read.postalCode(country, cp)));
  }

  @POST
  @Path("catalog/import")
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  @Operation(
      summary = "Import a Mexico geographic catalog CSV",
      description =
          "Upload a UTF-8 CSV as the multipart file field. Requires IMPORT_GEOCATALOG. A rejected upload leaves the active catalog unchanged.")
  @ApiResponse(
      responseCode = "200",
      description = "Catalog imported",
      content = @Content(schema = @Schema(implementation = GeoCatalogImportService.Result.class)))
  @ApiResponse(
      responseCode = "400",
      description = "Catalog rejected",
      content = @Content(schema = @Schema(implementation = GeoCatalogImportService.Result.class)))
  @ApiResponse(responseCode = "403", description = "Import permission required")
  public Response importCatalog(@FormDataParam("file") InputStream file) {
    context.authenticatedUser().validateHasPermissionTo("IMPORT_GEOCATALOG");
    try {
      if (file == null) {
        throw new GeoCatalogCsv.Invalid(0, "missing-file");
      }
      return Response.ok(catalogOperation(() -> importer.importMexico(file))).build();
    } catch (GeoCatalogCsv.Invalid e) {
      var result =
          new GeoCatalogImportService.Result(
              e.row(),
              0,
              0,
              0,
              e.row() > 0 ? 1 : 0,
              catalogOperation(importer::counts),
              List.of(new GeoCatalogImportService.Failure(e.row(), e.reason())));
      return Response.status(Response.Status.BAD_REQUEST).entity(result).build();
    }
  }

  private static <T> T catalogOperation(Supplier<T> operation) {
    try {
      return operation.get();
    } catch (DataAccessException | TransactionException failure) {
      log.error("Geographic catalog storage operation failed", failure);
      throw new PlatformInternalServerException(
          "error.msg.address.geo.catalog.unavailable", "The geographic catalog is unavailable.");
    }
  }

  private void authorizeRead() {
    context.authenticatedUser().validateHasReadPermission("GEOCATALOG");
  }

  private static Response cacheable(Object payload) {
    return Response.ok(payload)
        .header("Cache-Control", "private, max-age=86400")
        .header("Vary", "Authorization, Fineract-Platform-TenantId")
        .build();
  }
}
