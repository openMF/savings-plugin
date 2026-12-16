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
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.InputStream;
import java.util.Locale;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.glassfish.jersey.media.multipart.FormDataParam;
import org.springframework.stereotype.Component;

@Path("/v1/catalogs")
@Produces(MediaType.APPLICATION_JSON)
@Component
@RequiredArgsConstructor
@Slf4j
@Tag(
    name = "Classification Catalog Administration",
    description =
        "Imports of SCIAN and SINCO catalog versions and Compliance risk levels, and maintenance"
            + " of risk levels and occupation major group to sector rules. Imports need"
            + " IMPORT_CLASSIFICATION_CATALOG. Maintenance runs as native commands"
            + " (UPDATE_INDUSTRY_CLASS_RISK, UPDATE_OCCUPATION_RISK,"
            + " UPDATE_OCCUPATION_INDUSTRY_RULE; maker-checker capable; audited in the command"
            + " source). Reads need READ_CLASSIFICATION_CATALOG. Every effective risk change is"
            + " appended to the risk change log that client rescoring (BE-02) consumes.")
public class ClassificationCatalogAdminApiResource {
  static final String IMPORT_PERMISSION = "IMPORT_CLASSIFICATION_CATALOG";
  private static final String IMPORT_DESCRIPTION =
      "Multipart form: version (four digits, such as 2023), structure (CSV, optional), riskLevels"
          + " (CSV code,risk_level with LOW, MEDIUM or HIGH, optional; at least one file) and"
          + " activate (true or false, optional). Files are UTF-8, at most 4 MiB and 20,000 rows."
          + " Rows are matched by version and code: re-imports update names and risk levels in"
          + " place and keep ids; entries missing from a re-imported structure are deactivated."
          + " A risk file sets the listed entries only. activate=true makes this version the one"
          + " served; when omitted, a version is activated only if none is active. The request is"
          + " one transaction: a rejected upload changes nothing and returns 400 with"
          + " validationFailures (file, row, reason), never echoing file content.";

  private final PlatformSecurityContext context;
  private final ClassificationImportService importer;
  private final ClassificationRiskService risks;
  private final ClassificationCatalogStore store;
  private final PortfolioCommandSourceWritePlatformService commands;

  @POST
  @Path("industry/import")
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  @Operation(
      summary = "Import a SCIAN version or its risk levels",
      description =
          IMPORT_DESCRIPTION
              + " SCIAN structure CSV: code,name,economic_group with one row per sector,"
              + " subsector, rama, subrama and clase. Grouped sectors use a range (31-33) and"
              + " every sector needs economic_group PRIMARIA, SECUNDARIA or TERCIARIA; other rows"
              + " leave it empty. Every node needs its parent and every non-class node a child.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = ClassificationImportService.Result.class)))
  @ApiResponse(
      responseCode = "400",
      description = "Rejected; nothing changed",
      content =
          @Content(schema = @Schema(implementation = ClassificationImportService.Result.class)))
  @ApiResponse(responseCode = "403", description = "IMPORT_CLASSIFICATION_CATALOG required")
  public Response importIndustry(
      @FormDataParam("version") String version,
      @FormDataParam("structure") InputStream structure,
      @FormDataParam("riskLevels") InputStream riskLevels,
      @FormDataParam("activate") String activate) {
    return runImport(
        Family.INDUSTRY, version, structure, riskLevels, activate, importer::importIndustry);
  }

  @POST
  @Path("occupation/import")
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  @Operation(
      summary = "Import a SINCO version or its risk levels",
      description =
          IMPORT_DESCRIPTION
              + " SINCO structure CSV: code,name with one row per división, grupo principal,"
              + " subgrupo and grupo unitario. Each row needs its parent; grupos unitarios are the"
              + " selectable occupations.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = ClassificationImportService.Result.class)))
  @ApiResponse(
      responseCode = "400",
      description = "Rejected; nothing changed",
      content =
          @Content(schema = @Schema(implementation = ClassificationImportService.Result.class)))
  @ApiResponse(responseCode = "403", description = "IMPORT_CLASSIFICATION_CATALOG required")
  public Response importOccupation(
      @FormDataParam("version") String version,
      @FormDataParam("structure") InputStream structure,
      @FormDataParam("riskLevels") InputStream riskLevels,
      @FormDataParam("activate") String activate) {
    return runImport(
        Family.OCCUPATION, version, structure, riskLevels, activate, importer::importOccupation);
  }

  @GET
  @Path("{type: industry|occupation}/imports")
  @Operation(summary = "Committed imports, newest first")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = ClassificationViews.ImportRecord.class))))
  public Response imports(
      @PathParam("type") String type,
      @QueryParam("limit") @DefaultValue("20") @Parameter(description = "1 to 100") int limit) {
    authorizeRead();
    if (limit < 1 || limit > 100) {
      throw ClassificationErrors.invalid(
          "limit", "list.limit.invalid", "limit must be between 1 and 100.");
    }
    Family family = Family.valueOf(type.toUpperCase(Locale.ROOT));
    return ClassificationResponses.uncached(
        ClassificationResponses.storage(() -> store.imports(family, limit)));
  }

  @GET
  @Path("risk-changes")
  @Operation(
      summary = "Effective risk-level changes, oldest first",
      description =
          "Page with afterId (the last id read). pending=true lists only changes whose clients"
              + " have not been rescored yet.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = ClassificationViews.RiskChange.class))))
  public Response riskChanges(
      @QueryParam("afterId") @DefaultValue("0") long afterId,
      @QueryParam("pending") @DefaultValue("false") boolean pending,
      @QueryParam("limit") @DefaultValue("100") @Parameter(description = "1 to 500") int limit) {
    authorizeRead();
    if (limit < 1 || limit > 500 || afterId < 0) {
      throw ClassificationErrors.invalid(
          "limit", "list.limit.invalid", "limit must be between 1 and 500 and afterId >= 0.");
    }
    return ClassificationResponses.uncached(
        ClassificationResponses.storage(() -> store.riskChanges(afterId, pending, limit)));
  }

  @PUT
  @Path("industry/classes/{code}/risk-level")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Set the risk level of a class of the active SCIAN version",
      description =
          "Command UPDATE INDUSTRY_CLASS_RISK; resourceId is the class id. A changed effective"
              + " level is logged for rescoring.",
      requestBody =
          @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(
                              example = "{\"riskLevel\":\"HIGH\"}",
                              description = "riskLevel: LOW, MEDIUM or HIGH"))))
  @ApiResponse(responseCode = "200", description = "Committed, or recorded for approval")
  @ApiResponse(responseCode = "400", description = "error.msg.classification.risk.level.invalid")
  @ApiResponse(responseCode = "403", description = "UPDATE_INDUSTRY_CLASS_RISK required")
  @ApiResponse(
      responseCode = "404",
      description = "error.msg.classification.industry.class.not.found")
  public CommandProcessingResult updateClassRisk(@PathParam("code") String code, String body) {
    return submitRisk(Family.INDUSTRY, ClassificationRiskService.INDUSTRY_CLASS_RISK, code, body);
  }

  @PUT
  @Path("occupation/codes/{code}/risk-level")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Set the risk level of an occupation of the active SINCO version",
      description =
          "Command UPDATE OCCUPATION_RISK; resourceId is the occupation id. A changed effective"
              + " level is logged for rescoring.",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(example = "{\"riskLevel\":\"MEDIUM\"}"))))
  @ApiResponse(responseCode = "200", description = "Committed, or recorded for approval")
  @ApiResponse(responseCode = "403", description = "UPDATE_OCCUPATION_RISK required")
  @ApiResponse(responseCode = "404", description = "error.msg.classification.occupation.not.found")
  public CommandProcessingResult updateOccupationRisk(@PathParam("code") String code, String body) {
    return submitRisk(Family.OCCUPATION, ClassificationRiskService.OCCUPATION_RISK, code, body);
  }

  @GET
  @Path("occupation/industry-rules")
  @Operation(
      summary = "Occupation major group to sector rules",
      description = "Rules of the active SINCO version against the active SCIAN version.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = ClassificationViews.IndustryRules.class)))
  public Response industryRules() {
    authorizeRead();
    return ClassificationResponses.uncached(ClassificationResponses.storage(risks::rules));
  }

  @PUT
  @Path("occupation/major-groups/{majorGroup}/industry-rules")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Replace the sector rules of a SINCO major group",
      description =
          "Command UPDATE OCCUPATION_INDUSTRY_RULE. Replaces the group's rules for the active"
              + " SCIAN version's sectors. Sectors without a rule are left to the consistency"
              + " check's policy (BE-02).",
      requestBody =
          @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(
                              example =
                                  "{\"rules\":[{\"sectorCode\":\"54\",\"allowed\":true},"
                                      + "{\"sectorCode\":\"21\",\"allowed\":false}]}"))))
  @ApiResponse(responseCode = "200", description = "Committed, or recorded for approval")
  @ApiResponse(
      responseCode = "400",
      description =
          "error.msg.classification.occupation.rules.invalid, rules.duplicate.sector,"
              + " rules.sector.not.found, occupation.major.group.invalid or"
              + " occupation.major.group.not.found")
  @ApiResponse(responseCode = "403", description = "UPDATE_OCCUPATION_INDUSTRY_RULE required")
  public CommandProcessingResult replaceIndustryRules(
      @PathParam("majorGroup") String majorGroup, String body) {
    var user = context.authenticatedUser();
    user.validateHasPermissionTo("UPDATE_" + ClassificationRiskService.OCCUPATION_INDUSTRY_RULE);
    String json = ClassificationRiskService.rulesJson(majorGroup, body);
    long catalogId =
        ClassificationResponses.storage(
            () ->
                store
                    .active(Family.OCCUPATION)
                    .orElseThrow(() -> ClassificationErrors.unavailable(Family.OCCUPATION))
                    .id());
    return commands.logCommandSource(
        wrapper(
            ClassificationRiskService.OCCUPATION_INDUSTRY_RULE,
            catalogId,
            Long.parseLong(majorGroup),
            "/catalogs/occupation/major-groups/" + majorGroup + "/industry-rules",
            json));
  }

  private CommandProcessingResult submitRisk(
      Family family, String entity, String code, String body) {
    context.authenticatedUser().validateHasPermissionTo("UPDATE_" + entity);
    String json = ClassificationRiskService.riskJson(body);
    long id = ClassificationResponses.storage(() -> risks.activeEntryId(family, code));
    String href =
        family == Family.INDUSTRY
            ? "/catalogs/industry/classes/" + code + "/risk-level"
            : "/catalogs/occupation/codes/" + code + "/risk-level";
    return commands.logCommandSource(wrapper(entity, id, null, href, json));
  }

  private static CommandWrapper wrapper(
      String entity, Long entityId, Long subentityId, String href, String json) {
    return new CommandWrapper(
        null,
        null,
        null,
        null,
        null,
        "UPDATE",
        entity,
        entityId,
        subentityId,
        href,
        json,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private Response runImport(
      Family family,
      String version,
      InputStream structure,
      InputStream riskLevels,
      String activate,
      BiFunction<ClassificationImportService.Request, Long, ClassificationImportService.Result>
          operation) {
    var user = context.authenticatedUser();
    user.validateHasPermissionTo(IMPORT_PERMISSION);
    try {
      Boolean activation = activation(activate);
      var request =
          new ClassificationImportService.Request(version, structure, riskLevels, activation);
      var result = ClassificationResponses.storage(() -> operation.apply(request, user.getId()));
      log.info(
          "Imported {} {}: {} inserted, {} updated, {} deactivated, {} risk changes",
          family.catalogCode,
          result.version(),
          result.inserted(),
          result.updated(),
          result.deactivated(),
          result.riskChanges());
      return Response.ok(result).build();
    } catch (ClassificationCsv.Invalid invalid) {
      log.info(
          "Rejected {} import: {} row {} {}",
          family.catalogCode,
          invalid.file(),
          invalid.row(),
          invalid.reason());
      String safeVersion =
          version != null && version.strip().matches("[0-9]{4}") ? version.strip() : null;
      return Response.status(Response.Status.BAD_REQUEST)
          .entity(ClassificationImportService.Result.rejected(family, safeVersion, invalid))
          .build();
    }
  }

  private static Boolean activation(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return switch (value.strip()) {
      case "true" -> true;
      case "false" -> false;
      default ->
          throw new ClassificationCsv.Invalid(
              ClassificationImportService.REQUEST, 0, "invalid-activate");
    };
  }

  private void authorizeRead() {
    context.authenticatedUser().validateHasReadPermission("CLASSIFICATION_CATALOG");
  }
}
