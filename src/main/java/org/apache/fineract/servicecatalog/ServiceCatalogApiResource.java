/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.servicecatalog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.serialization.DefaultToApiJsonSerializer;
import org.apache.fineract.servicecatalog.ServiceCatalogService.CatalogEntry;
import org.apache.fineract.servicecatalog.ServiceCatalogService.Requirement;
import org.springframework.stereotype.Component;

/** Exposes catalog services and their requirements as tenant-scoped HTTP resources. */
@Path("/v2/service-catalog")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Service Catalog")
@RequiredArgsConstructor
public class ServiceCatalogApiResource {

  private final ServiceCatalogService service;
  private final DefaultToApiJsonSerializer<Object> serializer;

  /** Lists catalog services matching the availability, category and text filters. */
  @GET
  @Operation(
      summary = "List catalog services by availability, category code value, and search text")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(array = @ArraySchema(schema = @Schema(implementation = CatalogEntry.class))))
  public String list(
      @QueryParam("active") String active,
      @QueryParam("category") String category,
      @QueryParam("q") String query) {
    return serializer.serialize(service.list(active, category, query));
  }

  /** Returns the requested catalog service. */
  @GET
  @Path("{serviceId}")
  @Operation(summary = "Read a catalog service")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CatalogEntry.class)))
  public String get(@PathParam("serviceId") long id) {
    return serializer.serialize(service.get(id));
  }

  /** Creates a service from the supplied JSON. */
  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "createCatalogService",
      summary = "Create a catalog service",
      requestBody =
          @RequestBody(content = @Content(schema = @Schema(implementation = CatalogRequest.class))))
  public String create(String body) {
    return serializer.serializeResult(service.create(body));
  }

  /** Updates the supplied fields of a catalog service. */
  @PUT
  @Path("{serviceId}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "updateCatalogService",
      summary = "Update the supplied fields of a catalog service",
      requestBody =
          @RequestBody(content = @Content(schema = @Schema(implementation = CatalogRequest.class))))
  public String update(@PathParam("serviceId") long id, String body) {
    return serializer.serializeResult(service.update(id, body));
  }

  /** Activates or deactivates the requested catalog service. */
  @POST
  @Path("{serviceId}")
  @Operation(
      summary = "Activate or deactivate a catalog service",
      description = "Pass command=activate or command=deactivate.")
  public String availability(
      @PathParam("serviceId") long id, @QueryParam("command") String command) {
    return serializer.serializeResult(service.changeAvailability(id, command));
  }

  /** Removes an unused catalog service. */
  @DELETE
  @Path("{serviceId}")
  @Operation(operationId = "deleteCatalogService", summary = "Remove an unused catalog service")
  @ApiResponse(responseCode = "403", description = "The catalog service is assigned to an office.")
  public String delete(@PathParam("serviceId") long id) {
    return serializer.serializeResult(service.delete(id));
  }

  /** Lists the requirements of a catalog service in display order. */
  @GET
  @Path("{serviceId}/requirements")
  @Operation(summary = "List a catalog service's requirements in display order")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(array = @ArraySchema(schema = @Schema(implementation = Requirement.class))))
  public String listRequirements(@PathParam("serviceId") long id) {
    return serializer.serialize(service.listRequirements(id));
  }

  /** Returns a requirement belonging to the specified catalog service. */
  @GET
  @Path("{serviceId}/requirements/{requirementId}")
  @Operation(summary = "Read a service requirement")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = Requirement.class)))
  public String getRequirement(
      @PathParam("serviceId") long id, @PathParam("requirementId") long requirementId) {
    return serializer.serialize(service.getRequirement(id, requirementId));
  }

  /** Adds a requirement to a catalog service. */
  @POST
  @Path("{serviceId}/requirements")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Add a service requirement",
      requestBody =
          @RequestBody(
              content = @Content(schema = @Schema(implementation = RequirementRequest.class))))
  public String createRequirement(@PathParam("serviceId") long id, String body) {
    return serializer.serializeResult(service.createRequirement(id, body));
  }

  /** Updates a requirement belonging to the specified catalog service. */
  @PUT
  @Path("{serviceId}/requirements/{requirementId}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Update the supplied fields of a service requirement",
      requestBody =
          @RequestBody(
              content = @Content(schema = @Schema(implementation = RequirementRequest.class))))
  public String updateRequirement(
      @PathParam("serviceId") long id,
      @PathParam("requirementId") long requirementId,
      String body) {
    return serializer.serializeResult(service.updateRequirement(id, requirementId, body));
  }

  /** Removes a requirement from a catalog service. */
  @DELETE
  @Path("{serviceId}/requirements/{requirementId}")
  @Operation(summary = "Remove a service requirement")
  public String deleteRequirement(
      @PathParam("serviceId") long id, @PathParam("requirementId") long requirementId) {
    return serializer.serializeResult(service.deleteRequirement(id, requirementId));
  }

  /** Fields accepted when creating or updating a catalog service. */
  public record CatalogRequest(
      @Schema(example = "LOAN_APPLICATION") String code,
      @Schema(example = "Apply for a loan") String name,
      @Schema(example = "Start a loan application at a participating branch") String description,
      @Schema(example = "12") Long categoryCvId,
      @Schema(example = "Bring proof of identity") String customerInstructions,
      @Schema(example = "true") Boolean active) {}

  /** Fields accepted when creating or updating a service requirement. */
  public record RequirementRequest(
      @Schema(example = "DOCUMENT") String requirementType,
      @Schema(example = "Proof of identity") String name,
      @Schema(example = "Bring one valid government-issued document") String description,
      @Schema(example = "true") Boolean mandatory,
      @Schema(example = "1") Integer displayOrder,
      @Schema(example = "[21,22]") List<Long> documentTypeIds) {}
}
