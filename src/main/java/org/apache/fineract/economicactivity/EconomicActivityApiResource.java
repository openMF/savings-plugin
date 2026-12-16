/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.commands.service.SynchronousCommandProcessingService;
import org.apache.fineract.infrastructure.core.domain.FineractRequestContextHolder;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/clients/{clientId}/economic-activity")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Client Economic Activity",
    description = "Office-scoped activity, congruence, AML risk and KYC field completeness.")
@RequiredArgsConstructor
public class EconomicActivityApiResource {
  private final PlatformSecurityContext security;
  private final EconomicActivityRepository repository;
  private final EconomicActivityService service;
  private final LegacyEconomicActivity legacy;
  private final PortfolioCommandSourceWritePlatformService commands;
  private final FineractRequestContextHolder requestContext;

  @GET
  @Operation(
      summary = "Read committed economic activity",
      description = "A new record has version 0. Requires READ_CLIENTECONOMICACTIVITY.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = EconomicActivityViews.EconomicActivity.class)))
  @ApiResponse(responseCode = "404", description = "Client outside the office hierarchy or absent.")
  public Response read(@PathParam("clientId") long client) {
    return privateResponse(service.read(client, reader()));
  }

  @GET
  @Path("legacy")
  @Operation(summary = "Read legacy selections and migration status")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = LegacyEconomicActivity.Reconciliation.class)))
  public Response legacy(@PathParam("clientId") long client) {
    return privateResponse(legacy.read(client, reader()));
  }

  @GET
  @Path("template")
  @Operation(summary = "Read tenant settings, seniority options and capabilities")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = EconomicActivityViews.Template.class)))
  public Response template(@PathParam("clientId") long client) {
    return privateResponse(service.template(client, reader()));
  }

  @PUT
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Replace economic activity",
      description =
          "Use expectedVersion from GET. Requires UPDATE_CLIENTECONOMICACTIVITY. "
              + "A pending maker-checker response contains commandId. Supports Idempotency-Key; reread after approval.")
  @Parameter(
      name = "Idempotency-Key",
      in = ParameterIn.HEADER,
      description = "Reuse for retries of the same request within this client and command.")
  @io.swagger.v3.oas.annotations.parameters.RequestBody(
      required = true,
      content = @Content(schema = @Schema(implementation = EconomicActivityViews.Update.class)))
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = EconomicActivityViews.CommandResult.class)))
  @ApiResponse(
      responseCode = "400",
      description =
          "Validation error including error.msg.economic.activity.class.invalid, occupation.invalid or work.phone.invalid.")
  @ApiResponse(
      responseCode = "403",
      description =
          "Permission missing or error.msg.economic.activity.congruence.not.acknowledged.")
  @ApiResponse(responseCode = "409", description = "error.msg.economic.activity.version.stale.")
  public Response update(@PathParam("clientId") long client, String json) {
    return submit(client, "UPDATE", EconomicActivityService.ENTITY, "", json);
  }

  @POST
  @Path("congruence-acknowledgement")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Confirm the saved or proposed pair",
      description =
          "Requires ACKNOWLEDGE_ECONOMICACTIVITY_CONGRUENCE. "
              + "If proposed=true in changes, reuse the same version and pair in PUT once acknowledged. "
              + "Confirming the committed pair increments its version; confirmation may require checker approval.")
  @Parameter(
      name = "Idempotency-Key",
      in = ParameterIn.HEADER,
      description = "Reuse for retries of the same request within this client and command.")
  @io.swagger.v3.oas.annotations.parameters.RequestBody(
      required = true,
      content = @Content(schema = @Schema(implementation = EconomicActivityViews.Confirm.class)))
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = EconomicActivityViews.CommandResult.class)))
  @ApiResponse(responseCode = "409", description = "error.msg.economic.activity.version.stale.")
  public Response confirm(@PathParam("clientId") long client, String json) {
    return submit(
        client,
        "ACKNOWLEDGE",
        EconomicActivityService.CONGRUENCE,
        "/congruence-acknowledgement",
        json);
  }

  private AppUser reader() {
    return reader(security);
  }

  static AppUser reader(PlatformSecurityContext security) {
    var user = security.authenticatedUser();
    user.validateHasReadPermission(EconomicActivityService.ENTITY);
    return user;
  }

  private Response submit(long id, String action, String entity, String suffix, String json) {
    var user = security.authenticatedUser();
    user.validateHasPermissionTo(action + "_" + entity);
    var client = repository.client(id, user, false);
    if (EconomicActivityService.ENTITY.equals(entity)) {
      EconomicActivityInput.update(json);
    } else {
      EconomicActivityInput.confirm(json);
    }
    String url = "/clients/" + id + "/economic-activity" + suffix;
    var wrapper =
        new CommandWrapper(
            client.officeId(),
            null,
            id,
            null,
            null,
            action,
            entity,
            id,
            null,
            url,
            json,
            null,
            null,
            null,
            null,
            null,
            null,
            idempotencyKey(user.getId(), id),
            null,
            null);
    return privateResponse(commands.logCommandSource(wrapper));
  }

  private String idempotencyKey(long user, long client) {
    var key =
        requestContext.getAttribute(SynchronousCommandProcessingService.IDEMPOTENCY_KEY_ATTRIBUTE);
    if (key == null) {
      return null;
    }
    try {
      var input = (user + "/" + client + "/" + key).getBytes(StandardCharsets.UTF_8);
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(input));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is unavailable.", ex);
    }
  }

  static Response privateResponse(Object body) {
    return Response.ok(body)
        .header("Cache-Control", "no-store")
        .header("Vary", "Authorization, Fineract-Platform-TenantId")
        .build();
  }
}
