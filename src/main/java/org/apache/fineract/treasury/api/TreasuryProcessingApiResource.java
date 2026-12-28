/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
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
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingMonitor;
import org.apache.fineract.treasury.service.TreasuryProcessingService;
import org.apache.fineract.treasury.service.TreasuryRecovery;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/processing")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury processing",
    description =
        "Runs of the treasury agent, the daily batch and the end of day, for head office users."
            + " Reading needs READ_TREASURY. Failures are codes. The numbers come from this system's"
            + " own records, the bank's files and the answers of STP; there is no connection to the"
            + " bank's portal")
@RequiredArgsConstructor
public class TreasuryProcessingApiResource {
  private final TreasuryProcessingMonitor monitor;
  private final TreasuryProcessingService processing;
  private final TreasuryRecovery recovery;

  @GET
  @Path("/status")
  @Operation(
      summary = "Whether the jobs can work, their last and next runs, and what is pending",
      description =
          "A number that is not known is null, never zero. operations tells what the connections"
              + " proved: OPERATIONAL needs an answer of the bank or STP since the business date"
              + " began, and a connection that is only configured says CONFIGURED.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Status.class)))
  public Response status() {
    return TreasuryApi.respond(monitor::status);
  }

  @GET
  @Path("/runs")
  @Operation(
      summary = "Run history",
      description =
          "Filters about a batch select the runs that worked on one. orderBy: startedAt,"
              + " businessDate, job or status.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Run.class)))
  public Response runs(
      @BeanParam TreasuryProcessingQuery query,
      @QueryParam("job") String job,
      @QueryParam("status") String status) {
    return TreasuryApi.respond(
        () ->
            monitor.runs(
                query.toFilter(),
                TreasuryApi.option("job", Job.class, job),
                TreasuryApi.option("status", RunStatus.class, status)));
  }

  @POST
  @Path("/runs")
  @Operation(
      summary = "Run a job now",
      description =
          "Needs EXECUTE_TREASURY_PROCESSING and PROCESS_TREASURY_BATCH, and CREATE_TREASURY_BATCH"
              + " to build the daily batch. The rules are those of a scheduled run: it signs"
              + " nothing and sends only what is authorized. STP_STATUS only asks STP about orders"
              + " without a final answer. It answers when the run has ended."
              + " Repeating the request with its idempotencyKey returns the same run.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Run.class)))
  @ApiResponse(responseCode = "409", description = "Another run is in progress")
  public Response run(
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.NewRun.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.NewRun.class);
          return processing.runManually(
              request.job(), request.businessDate(), request.idempotencyKey());
        });
  }

  @GET
  @Path("/runs/{id}")
  @Operation(summary = "One run")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Run.class)))
  public Response run(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> monitor.run(id));
  }

  @GET
  @Path("/runs/{id}/outcomes")
  @Operation(summary = "What a run did with each batch and file, in order")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content =
          @Content(schema = @Schema(implementation = TreasuryProcessingData.StageOutcome.class)))
  public Response outcomes(
      @PathParam("id") long id,
      @QueryParam("offset") @DefaultValue("0") int offset,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(() -> monitor.outcomes(id, offset, limit));
  }

  @GET
  @Path("/batches")
  @Operation(
      summary = "Batches with their file and their open issue",
      description =
          "daily=true lists the batches of the daily preparation. orderBy: createdAt, businessDate,"
              + " reference, serviceCode, currencyCode, classification, amount, processingStatus or"
              + " authorizationStatus.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content =
          @Content(schema = @Schema(implementation = TreasuryProcessingData.BatchProgress.class)))
  public Response batches(
      @BeanParam TreasuryProcessingQuery query,
      @QueryParam("processingStatus") String processingStatus,
      @QueryParam("authorizationStatus") String authorizationStatus,
      @QueryParam("daily") Boolean daily) {
    return TreasuryApi.respond(
        () ->
            monitor.batches(
                query.toFilter(),
                TreasuryApi.option(
                    "processingStatus", TreasuryProcessingStatus.class, processingStatus),
                TreasuryApi.option(
                    "authorizationStatus", TreasuryAuthorizationStatus.class, authorizationStatus),
                daily));
  }

  @GET
  @Path("/batches/{id}")
  @Operation(summary = "One batch: its lines by state, and what every run did with it")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = TreasuryProcessingData.BatchDetail.class)))
  public Response batch(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> monitor.batch(id));
  }

  @GET
  @Path("/days")
  @Operation(
      summary = "Latest end-of-day summary of each business date",
      description =
          "Only businessDate and status filter this list. orderBy: businessDate, status or"
              + " createdAt.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content =
          @Content(schema = @Schema(implementation = TreasuryProcessingData.DaySummary.class)))
  public Response days(
      @BeanParam TreasuryProcessingQuery query, @QueryParam("status") String status) {
    return TreasuryApi.respond(
        () ->
            monitor.days(query.toFilter(), TreasuryApi.option("status", DayStatus.class, status)));
  }

  @GET
  @Path("/days/{businessDate}")
  @Operation(summary = "Every summary of one business date, the latest first")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = TreasuryProcessingData.DaySummary.class)))
  public Response day(@PathParam("businessDate") String businessDate) {
    return TreasuryApi.respond(() -> monitor.day(TreasuryApi.date("businessDate", businessDate)));
  }

  @GET
  @Path("/issues")
  @Operation(
      summary = "What the jobs could not finish",
      description =
          "WAITING is tried again by itself; OPEN needs a person. orderBy: updatedAt, createdAt,"
              + " status, errorCode or nextAttemptAt.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Issue.class)))
  public Response issues(
      @BeanParam TreasuryProcessingQuery query,
      @QueryParam("status") String status,
      @QueryParam("kind") String kind) {
    return TreasuryApi.respond(
        () ->
            monitor.issues(
                query.toFilter(),
                TreasuryApi.option("status", IssueStatus.class, status),
                TreasuryApi.option("kind", IssueKind.class, kind)));
  }

  @POST
  @Path("/issues/{id}/retry")
  @Operation(
      summary = "Let the next run try again, after the cause was corrected",
      description =
          "Needs RECOVER_TREASURY_PROCESSING. The next run checks signatures, limits, layout and"
              + " keys again. A payment file that was given up or lost cannot be repeated: it needs"
              + " a new batch.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Issue.class)))
  public Response retry(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.IssueRetry.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.IssueRetry.class);
          // The answer needs READ_TREASURY, so its absence must be noticed first.
          monitor.issue(id);
          recovery.retry(id, TreasuryApi.required("version", request.version()), request.reason());
          return monitor.issue(id);
        });
  }

  @POST
  @Path("/issues/{id}/close")
  @Operation(
      summary = "Close an issue with a decision and its reason",
      description =
          "Needs RECOVER_TREASURY_PROCESSING. REVIEWED changes nothing else. ANSWER_APPLIED applies"
              + " an answer of the bank or of STP, or a deposit, that was held back. BANK_HAS_FILE"
              + " and BANK_NEVER_HAD_FILE settle an"
              + " unknown hand-off with what the bank confirmed, and STP_HAS_ORDER and"
              + " STP_NEVER_HAD_ORDER an unknown order with what STP confirmed. These four need a"
              + " user who took no part in the batch and, like ANSWER_APPLIED,"
              + " PROCESS_TREASURY_BATCH. Applying a deposit needs CREATE_TREASURY_TRANSACTION.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryProcessingData.Issue.class)))
  public Response close(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = TreasuryApi.IssueClosing.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var request = TreasuryApi.parse(json, TreasuryApi.IssueClosing.class);
          monitor.issue(id);
          recovery.close(
              id,
              TreasuryApi.required("version", request.version()),
              request.resolution(),
              request.reason());
          return monitor.issue(id);
        });
  }
}
