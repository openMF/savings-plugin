/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureCommands.ENABLED;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/legal-figure-migrations")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Corporate Legal Figure Migration",
    description =
        "Tenant-scoped migration of legacy client datatables into legal figures. Head office operators need"
            + " EXECUTE_LEGALFIGUREMIGRATION to run it and READ_LEGALFIGUREMIGRATION to view reports.")
@ConditionalOnProperty(name = ENABLED, havingValue = "true")
@RequiredArgsConstructor
public class LegalFigureMigrationApiResource {
  private final LegalFigureMigrationService service;

  @Schema(
      name = "LegalFigureMigrationSource",
      description =
          "A registered client datatable. columns maps legal figure fields (firstName,"
              + " lastName, secondLastName, fullName, legalName, rfc, curp, nationality,"
              + " constitutionDate, email, phone, gender, street, exteriorNumber, interiorNumber,"
              + " settlementId, shares, ownershipPercentage, industryClassId, occupationId,"
              + " controlCriteria, deedNumber, volume, registrationDate, mercantileFolio,"
              + " notaryName, notaryNumber, notaryCityId, powerStatus, revokedOn, boardPosition,"
              + " executivePosition, executivePositionOther, identificationType,"
              + " identificationFolio, identificationExpiry) to the table's columns. rfc is"
              + " required.")
  public record SourceRequest(
      String table,
      @Schema(allowableValues = {"NATURAL", "LEGAL"}) String personType,
      List<String> roles,
      @Schema(description = "Criteria every row of the table asserts, for beneficial owners.")
          List<String> controlCriteria,
      Map<String, String> columns) {}

  @Schema(name = "LegalFigureMigrationRequest")
  public record RunRequest(
      @Schema(description = "Default true: validate and report without keeping anything.")
          Boolean dryRun,
      @Schema(description = "Companies per call, 1 to 100; default 20.") Integer batchSize,
      List<SourceRequest> sources) {}

  @POST
  @Operation(
      summary = "Start a migration run and process its first batch",
      description =
          "Groups each company's rows by normalized RFC, merges compatible rows into one"
              + " figure and writes each figure through the regular create validation. Groups"
              + " that cannot be written are quarantined with reason codes. Only one live run"
              + " may be in progress.",
      requestBody =
          @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = RunRequest.class))))
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureMigrationViews.Run.class)))
  @ApiResponse(
      responseCode = "409",
      description = "migration.run.in.progress, migration.run.busy or migration.batch.interrupted")
  public LegalFigureMigrationViews.Run start(String json) {
    return service.start(json);
  }

  @POST
  @Path("/{runId:[0-9]+}/continue")
  @Operation(
      summary = "Process the next batch of a run",
      description = "Resumes after the last company processed, also after an interruption.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureMigrationViews.Run.class)))
  @ApiResponse(
      responseCode = "409",
      description = "migration.run.completed, migration.run.busy or migration.batch.interrupted")
  public LegalFigureMigrationViews.Run resume(@PathParam("runId") long runId) {
    return service.resume(runId);
  }

  @GET
  @Path("/{runId:[0-9]+}")
  @Operation(summary = "Report of a migration run")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LegalFigureMigrationViews.Run.class)))
  public LegalFigureMigrationViews.Run report(@PathParam("runId") long runId) {
    return service.report(runId);
  }

  @GET
  @Path("/{runId:[0-9]+}/items")
  @Operation(summary = "Reconciliation items of a run, without source values")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = LegalFigureMigrationViews.ItemPage.class)))
  public LegalFigureMigrationViews.ItemPage items(
      @PathParam("runId") long runId,
      @Parameter(description = "A report category.") @QueryParam("category") String category,
      @QueryParam("offset") Integer offset,
      @Parameter(description = "1 to 100; default 50.") @QueryParam("limit") Integer limit) {
    return service.items(runId, category, offset, limit);
  }

  @GET
  @Path("/readiness")
  @Operation(
      summary = "Checks required before switching from the legacy datatables",
      description =
          "Checks MIGRATION_COMPLETED (a completed live run), NO_UNRESOLVED_ITEMS (no"
              + " quarantined group in it), LEGACY_WRITES_REVOKED (no enabled role holds an explicit"
              + " create or update permission on a legacy figure datatable; ALL_FUNCTIONS roles"
              + " are not counted), EVENTS_ENABLED (the three legal figure event types are enabled"
              + " for this tenant) and MONITORING_SCHEDULED (the document monitoring job is"
              + " active).")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = LegalFigureMigrationViews.Readiness.class)))
  public LegalFigureMigrationViews.Readiness readiness() {
    return service.readiness();
  }
}
