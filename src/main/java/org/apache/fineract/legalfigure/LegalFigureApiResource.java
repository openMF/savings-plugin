/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureCommands.*;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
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
@Tag(
    name = "Corporate Legal Figures",
    description =
        "Shareholders, beneficial owners, attorneys, legal representatives, board members and"
            + " executives of an ENTITY client. Every operation requires the company to be visible"
            + " in the caller's office hierarchy. Reads need READ_LEGALFIGURE, ALL_FUNCTIONS_READ"
            + " or ALL_FUNCTIONS. Errors use the native Fineract error body: 400 validation"
            + " (errors[].parameterName and userMessageGlobalisationCode), 403 missing permission,"
            + " 404 company or figure not found or not visible, 409 conflict with a stable"
            + " userMessageGlobalisationCode.")
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
@RequiredArgsConstructor
public class LegalFigureApiResource {
  private final PlatformSecurityContext security;
  private final PortfolioCommandSourceWritePlatformService commands;
  private final LegalFigureAccess access;
  private final LegalFigureRepository repository;
  private final LegalFigureCommandPayload payload;
  private final FineractRequestContextHolder requestContext;
  private final LegalFigureReadService reads;

  static final String COMMAND_RESULT =
      "Committed: resourceId is the figure id and changes carries version and the write's"
          + " ownership effect. With maker-checker enabled the command is only recorded:"
          + " commandId is set, nothing changes until a checker approves it, and no event or"
          + " notification is emitted. Command results never contain identity values; reload"
          + " the figure or the summary after a committed write.";

  @GET
  @Operation(
      summary = "List the company's active legal figures",
      description =
          "Sorted by accent-insensitive display name, then id. totalFilteredRecords counts every"
              + " match of the filter. Removed figures are excluded. Rows carry no CURP,"
              + " address or identification number.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.FigurePage.class)))
  public LegalFigureViews.FigurePage list(
      @PathParam("companyId") long companyId,
      @Parameter(
              description =
                  "Comma-separated roles: SHAREHOLDER, BENEFICIAL_OWNER, ATTORNEY,"
                      + " LEGAL_REPRESENTATIVE, BOARD_MEMBER, EXECUTIVE, LEGAL_POWER (attorney"
                      + " or legal representative) or GOVERNANCE (board member or executive)."
                      + " A figure matches when it holds any of them.")
          @QueryParam("role")
          String role,
      @Parameter(description = "Name or RFC fragment, accent- and case-insensitive; max 100.")
          @QueryParam("q")
          String q,
      @Parameter(description = "0 to 100000; default 0.") @QueryParam("offset") Integer offset,
      @Parameter(description = "1 to 100; default 20.") @QueryParam("limit") Integer limit) {
    return reads.list(companyId, role, q, offset, limit);
  }

  @GET
  @Path("/summary")
  @Operation(
      summary = "Summarize the company's active legal figures",
      description =
          "Counts per role, figures with legal power or a governance role, position holders,"
              + " capital allocation and shareholding distribution. Capital comes from the"
              + " company's recorded total shares; when none is recorded capital.status is"
              + " UNKNOWN and no percentage is computed.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.Summary.class)))
  public LegalFigureViews.Summary summary(@PathParam("companyId") long companyId) {
    return reads.summary(companyId);
  }

  @GET
  @Path("/template")
  @Operation(
      summary = "Options and rules for the add and edit form",
      description =
          "Small catalogs only. Geography is loaded on demand from the linked /v1/geo"
              + " endpoints; SCIAN and SINCO from the economic activity catalogs.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.Template.class)))
  public LegalFigureViews.Template template(@PathParam("companyId") long companyId) {
    return reads.template(companyId);
  }

  @GET
  @Path("/client-search")
  @Operation(
      summary = "Find an existing client to link as a legal figure",
      description =
          "An RFC- or CURP-shaped query is matched exactly against active client identifiers;"
              + " anything else matches the account number exactly or the display name as a"
              + " fragment. Only clients in the caller's office hierarchy are returned, never the"
              + " company itself, and with no identity values. Needs READ_CLIENT and"
              + " CREATE_LEGALFIGURE or UPDATE_LEGALFIGURE.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = LegalFigureViews.ClientSearchResult.class)))
  public LegalFigureViews.ClientSearchResult searchClients(
      @PathParam("companyId") long companyId,
      @Parameter(description = "At least 3 and at most 100 characters.") @QueryParam("q") String q,
      @Parameter(description = "NATURAL or LEGAL.") @QueryParam("personType") String personType,
      @Parameter(description = "1 to 20; default 10.") @QueryParam("limit") Integer limit) {
    return reads.searchClients(companyId, q, personType, limit);
  }

  @GET
  @Path("/client-search/{clientId:[0-9]+}")
  @Operation(
      summary = "Identity of a client selected for linking",
      description =
          "Prefills and locks the figure's identity. Also needs READ_CLIENTIDENTIFIER. The"
              + " write revalidates the link against current client records.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.ClientIdentity.class)))
  public LegalFigureViews.ClientIdentity clientIdentity(
      @PathParam("companyId") long companyId, @PathParam("clientId") long clientId) {
    return reads.clientIdentity(companyId, clientId);
  }

  @GET
  @Path("/{figureId:[0-9]+}")
  @Operation(
      summary = "Retrieve one legal figure, active or removed",
      description =
          "Includes only the blocks for the roles the figure holds, the derived document"
              + " status of active figures and a history summary.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.FigureDetail.class)))
  public LegalFigureViews.FigureDetail detail(
      @PathParam("companyId") long companyId, @PathParam("figureId") long figureId) {
    return reads.detail(companyId, figureId);
  }

  @GET
  @Path("/{figureId:[0-9]+}/history")
  @Operation(
      summary = "Page through a figure's immutable history, newest first",
      description = "Available for removed figures. Sensitive identity values are withheld.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureViews.HistoryPage.class)))
  public LegalFigureViews.HistoryPage history(
      @PathParam("companyId") long companyId,
      @PathParam("figureId") long figureId,
      @Parameter(description = "0 to 100000; default 0.") @QueryParam("offset") Integer offset,
      @Parameter(description = "1 to 100; default 20.") @QueryParam("limit") Integer limit) {
    return reads.history(companyId, figureId, offset, limit);
  }

  @GET
  @Path("/{figureId:[0-9]+}/removal-impact")
  @Operation(
      summary = "Preview the effect of removing an active figure",
      description =
          "Read-only and computed by the same calculation as the removal. The removal"
              + " revalidates it, so send the returned version.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = LegalFigureViews.RemovalImpactView.class)))
  public LegalFigureViews.RemovalImpactView removalImpact(
      @PathParam("companyId") long companyId, @PathParam("figureId") long figureId) {
    return reads.removalImpact(companyId, figureId);
  }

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
  @ApiResponse(responseCode = "200", description = COMMAND_RESULT)
  @ApiResponse(
      responseCode = "409",
      description = "duplicate.rfc, board.president.exists, shares.exceed.capital or another rule")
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
  @ApiResponse(responseCode = "200", description = COMMAND_RESULT)
  @ApiResponse(responseCode = "409", description = "version.stale or another rule")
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
  @ApiResponse(responseCode = "200", description = COMMAND_RESULT)
  @ApiResponse(
      responseCode = "409",
      description = "version.stale or last.representative.confirmation.required")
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
  @ApiResponse(responseCode = "200", description = COMMAND_RESULT)
  @ApiResponse(
      responseCode = "409",
      description = "capital.stale, capital.below.assigned or capital.invalidates.beneficial.owner")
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
