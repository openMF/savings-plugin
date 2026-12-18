/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.serialization.DefaultToApiJsonSerializer;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.service.OfficeMobileStopService;
import org.apache.fineract.office.service.OfficeOperationalService;
import org.springframework.stereotype.Component;

@Path("/v2/offices")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Office Operations")
@RequiredArgsConstructor
public class OfficeOperationalApiResource {

  private final PlatformSecurityContext context;
  private final OfficeOperationalService service;
  private final OfficeMobileStopService stops;
  private final DefaultToApiJsonSerializer<Object> serializer;

  @POST
  @Path("{officeId}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Enable or disable an office",
      description = "Pass command=disable or command=enable.",
      requestBody =
          @RequestBody(content = @Content(schema = @Schema(implementation = StatusRequest.class))))
  public String changeStatus(
      @PathParam("officeId") long id, @QueryParam("command") String command, String body) {
    return serializer.serializeResult(service.changeStatus(id, command, body));
  }

  @GET
  @Path("{officeId}/operational-profile")
  @Operation(summary = "Read an office's operational profile")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = OfficeOperationalService.Profile.class)))
  public String profile(@PathParam("officeId") long id) {
    context.authenticatedUser().validateHasReadPermission("OFFICE");
    return serializer.serialize(service.profile(id));
  }

  @PUT
  @Path("{officeId}/operational-profile")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Set the office type",
      requestBody =
          @RequestBody(
              content = @Content(schema = @Schema(implementation = OfficeTypeRequest.class))))
  public String changeOfficeType(@PathParam("officeId") long id, String body) {
    return serializer.serializeResult(service.changeOfficeType(id, body));
  }

  @GET
  @Path("{officeId}/mobile-stops")
  @Operation(summary = "List the office's stops, including inactive stops")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = OfficeMobileStopService.Stop.class))))
  public String listStops(@PathParam("officeId") long id) {
    return serializer.serialize(stops.list(id));
  }

  @POST
  @Path("{officeId}/mobile-stops")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Schedule a stop for a mobile office",
      requestBody =
          @RequestBody(
              content = @Content(schema = @Schema(implementation = MobileStopRequest.class))))
  public String createStop(@PathParam("officeId") long id, String body) {
    return serializer.serializeResult(stops.create(id, body));
  }

  @PUT
  @Path("{officeId}/mobile-stops/{stopId}")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Update a mobile stop's supplied fields",
      requestBody =
          @RequestBody(
              content = @Content(schema = @Schema(implementation = MobileStopRequest.class))))
  public String updateStop(
      @PathParam("officeId") long id, @PathParam("stopId") long stopId, String body) {
    return serializer.serializeResult(stops.update(id, stopId, body));
  }

  @DELETE
  @Path("{officeId}/mobile-stops/{stopId}")
  @Operation(summary = "Remove a stop from the office's schedule")
  public String deleteStop(@PathParam("officeId") long id, @PathParam("stopId") long stopId) {
    return serializer.serializeResult(stops.delete(id, stopId));
  }

  public record OfficeTypeRequest(
      @Schema(
              example = "MOBILE",
              allowableValues = {"FIXED", "MOBILE"})
          String officeType) {}

  public record MobileStopRequest(
      @Schema(example = "Village market") String stopName,
      @Schema(example = "12 Market Road") String address,
      @Schema(example = "19.3673440111718") BigDecimal latitude,
      @Schema(example = "-99.0589796500000") BigDecimal longitude,
      @Schema(example = "TUESDAY") String weekday,
      @Schema(example = "09:00") String arrivalTime,
      @Schema(example = "12:00") String departureTime,
      @Schema(example = "true") Boolean active) {}

  @GET
  @Path("{officeId}/status-history")
  @Operation(summary = "Read an office's status history")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = OfficeOperationalService.History.class)))
  public String history(
      @PathParam("officeId") long id,
      @QueryParam("offset") @DefaultValue("0") int offset,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    context.authenticatedUser().validateHasReadPermission("OFFICE");
    return serializer.serialize(service.history(id, offset, limit));
  }

  public record StatusRequest(
      @Schema(example = "Seasonal closure") String reason,
      @Schema(example = "Branch closed until the next season") String note,
      @Schema(example = "2026-12-12") String effectiveFrom,
      @Schema(example = "2027-01-12") String plannedReenableOn,
      @Schema(example = "en") String locale,
      @Schema(example = "yyyy-MM-dd") String dateFormat) {}
}
