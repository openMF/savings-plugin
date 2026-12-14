/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureCommands.*;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.commands.service.SynchronousCommandProcessingService;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.domain.FineractRequestContextHolder;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/clients/{companyId}/legal-figures")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Corporate Legal Figures")
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
@RequiredArgsConstructor
public class LegalFigureApiResource {
  private final PlatformSecurityContext security;
  private final PortfolioCommandSourceWritePlatformService commands;
  private final LegalFigureAccess access;
  private final LegalFigureRepository repository;
  private final LegalFigureCommandPayload payload;
  private final FineractRequestContextHolder requestContext;

  @Schema(
      name = "LegalFigureWriteRequest",
      description = "Include only the fields for the selected person type and roles.")
  public record WriteRequest(
      @Schema(description = "Required on update. Omit on create.") Long version,
      LegalFigure.PersonType personType,
      Long linkedClientId,
      String firstName,
      String lastName,
      String secondLastName,
      String legalName,
      String rfc,
      String curp,
      Long nationalityId,
      LocalDate constitutionDate,
      String email,
      String phone,
      Long genderId,
      LegalFigure.Address address,
      List<LegalFigure.Role> roles,
      LegalFigure.Shareholding shareholding,
      List<LegalFigure.Criterion> controlCriteria,
      LegalFigure.Power powerOfAttorney,
      LegalFigure.Position position,
      LegalFigure.Identification identification) {}

  @POST
  @Operation(
      summary = "Create an active legal figure or submit it for approval",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = WriteRequest.class))))
  public CommandProcessingResult create(@PathParam("companyId") long companyId, String json) {
    return submit("CREATE", FIGURE, companyId, null, "", json);
  }

  @PUT
  @Path("/{figureId:[0-9]+}")
  @Operation(
      summary = "Replace a legal figure's active role data using its current version",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = WriteRequest.class))))
  public CommandProcessingResult update(
      @PathParam("companyId") long companyId, @PathParam("figureId") long figureId, String json) {
    return submit("UPDATE", FIGURE, companyId, figureId, "/" + figureId, json);
  }

  @DELETE
  @Path("/{figureId:[0-9]+}")
  @Operation(
      summary = "Soft-remove a legal figure and return the committed ownership impact",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = LegalFigure.Removal.class))))
  public CommandProcessingResult remove(
      @PathParam("companyId") long companyId, @PathParam("figureId") long figureId, String json) {
    return submit("DELETE", FIGURE, companyId, figureId, "/" + figureId, json);
  }

  @PUT
  @Path("/capital")
  @Operation(
      summary = "Record total shares from the company's Acta constitutiva",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = LegalFigure.Capital.class))))
  public CommandProcessingResult capital(@PathParam("companyId") long companyId, String json) {
    return submit("UPDATE", CAPITAL, companyId, null, "/capital", json);
  }

  private CommandProcessingResult submit(
      String action, String entity, long companyId, Long figureId, String suffix, String json) {
    var user = security.authenticatedUser();
    user.validateHasPermissionTo(action + "_" + entity);
    var company = access.company(companyId, user);
    if (figureId != null && !repository.belongsTo(companyId, figureId)) {
      throw new LegalFigureErrors.FigureNotFound();
    }
    LegalFigureInput.parse(json);
    String protectedJson = payload.protect(json, action, entity, companyId, figureId);
    String href = "/clients/" + companyId + "/legal-figures" + suffix;
    var wrapper =
        new CommandWrapper(
            company.officeId(),
            null,
            companyId,
            null,
            null,
            action,
            entity,
            figureId,
            null,
            href,
            protectedJson,
            null,
            null,
            null,
            null,
            null,
            null,
            idempotencyKey(user.getId(), companyId, figureId),
            null,
            null);
    return commands.logCommandSource(wrapper);
  }

  private String idempotencyKey(long userId, long companyId, Long figureId) {
    var key =
        requestContext.getAttribute(SynchronousCommandProcessingService.IDEMPOTENCY_KEY_ATTRIBUTE);
    if (key == null) {
      return null;
    }
    try {
      // Native replay is keyed by action and entity. Include requester and target in that scope.
      String input = userId + "/" + companyId + "/" + figureId + "/" + key;
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is unavailable.", ex);
    }
  }
}
