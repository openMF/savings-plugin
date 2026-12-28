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
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Movement;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.MovementDetail;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordDetail;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementSource;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Summary;
import org.apache.fineract.treasury.service.TreasuryReconciliationMonitor;
import org.apache.fineract.treasury.service.TreasuryReconciliationService;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/reconciliation")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury reconciliation",
    description =
        "Entries of bank statements and the movements they belong to. A confirmed match neither"
            + " settles nor books anything: that takes final evidence and the accounting rule that"
            + " the institution approved, and until then each movement lists its blockers")
@RequiredArgsConstructor
public class TreasuryReconciliationApiResource {
  private static final String DECIDES =
      "For head office users with RECONCILE_TREASURY_TRANSACTION who took no part in the movement.";

  private final TreasuryReconciliationMonitor monitor;
  private final TreasuryReconciliationService reconciliation;

  @GET
  @Path("/summary")
  @Operation(
      summary = "How a day stands: movements by group of money, and entries by account",
      description = "Needs READ_TREASURY. The current business date when none is stated.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = Summary.class)))
  public Response summary(@QueryParam("businessDate") String businessDate) {
    return TreasuryApi.respond(
        () -> monitor.summary(TreasuryApi.date("businessDate", businessDate)));
  }

  @GET
  @Path("/records")
  @Operation(
      summary = "Entries of bank statements",
      description =
          "Needs READ_TREASURY. A branch sees those of its own movements. status=UNMATCHED,"
              + " SUGGESTED and DISCREPANCY are the work lists. orderBy: receivedAt,"
              + " operationDate, amount, status, source or accountReference.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = StatementRecord.class)))
  public Response records(
      @BeanParam TreasuryReconciliationQuery query,
      @QueryParam("source") String source,
      @QueryParam("status") String status,
      @QueryParam("reasonCode") String reasonCode,
      @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(
        () ->
            monitor.records(
                query.toFilter(),
                TreasuryApi.option("source", StatementSource.class, source),
                TreasuryApi.option("status", RecordStatus.class, status),
                TreasuryApi.option("reasonCode", Finding.class, reasonCode),
                page.toWindow()));
  }

  @GET
  @Path("/records/{id}")
  @Operation(
      summary = "One entry, its movement, and the movements it could belong to",
      description =
          "Candidates are listed for the head office while the entry is open, each with what"
              + " speaks against it and whether it can be confirmed.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RecordDetail.class)))
  public Response record(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> monitor.record(id));
  }

  @GET
  @Path("/records/{id}/history")
  @Operation(summary = "Every decision about one entry, by the runs and by people, oldest first")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryAuthorizationData.Event.class)))
  public Response history(
      @PathParam("id") long id,
      @QueryParam("afterId") @DefaultValue("0") long afterId,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return TreasuryApi.respond(() -> monitor.history(id, afterId, limit));
  }

  @POST
  @Path("/records/{id}/confirm")
  @Operation(
      summary = "Confirm that an open entry belongs to a movement",
      description =
          DECIDES
              + " A match that the evidence contradicts is refused. Settlement follows in the next"
              + " run, if nothing blocks it.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RecordDetail.class)))
  @ApiResponse(responseCode = "403", description = "Contradicted, closed, or self-approval")
  @ApiResponse(responseCode = "409", description = "The entry changed since it was read")
  public Response confirm(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.MatchDecision.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var decision = TreasuryApi.parse(json, TreasuryApi.MatchDecision.class);
          reconciliation.confirm(
              id,
              TreasuryApi.required("version", decision.version()),
              TreasuryApi.required("transactionId", decision.transactionId()),
              decision.reason());
          return monitor.record(id);
        });
  }

  @POST
  @Path("/records/{id}/reject")
  @Operation(
      summary = "State that an entry does not belong to a movement",
      description =
          DECIDES
              + " It also undoes a match, until the movement is settled. The next run evaluates the"
              + " entry again without this pair.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RecordDetail.class)))
  @ApiResponse(responseCode = "409", description = "The entry changed since it was read")
  public Response reject(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.MatchDecision.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var decision = TreasuryApi.parse(json, TreasuryApi.MatchDecision.class);
          reconciliation.reject(
              id,
              TreasuryApi.required("version", decision.version()),
              TreasuryApi.required("transactionId", decision.transactionId()),
              decision.reason());
          return monitor.record(id);
        });
  }

  @POST
  @Path("/records/{id}/discrepancy")
  @Operation(summary = "Mark an open entry as a discrepancy, with its cause", description = DECIDES)
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RecordDetail.class)))
  @ApiResponse(responseCode = "409", description = "The entry changed since it was read")
  public Response dispute(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.RecordDispute.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var dispute = TreasuryApi.parse(json, TreasuryApi.RecordDispute.class);
          reconciliation.dispute(
              id,
              TreasuryApi.required("version", dispute.version()),
              dispute.code(),
              dispute.reason());
          return monitor.record(id);
        });
  }

  @POST
  @Path("/records/{id}/resolve")
  @Operation(
      summary = "Explain an open entry without a movement, or have it evaluated again",
      description =
          DECIDES
              + " EXPLAINED closes it, for example as a fee of the bank. REEVALUATE returns it to"
              + " the next run, also after it was explained.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RecordDetail.class)))
  @ApiResponse(responseCode = "409", description = "The entry changed since it was read")
  public Response resolve(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.RecordClosing.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var closing = TreasuryApi.parse(json, TreasuryApi.RecordClosing.class);
          reconciliation.resolve(
              id,
              TreasuryApi.required("version", closing.version()),
              closing.resolution(),
              closing.reason());
          return monitor.record(id);
        });
  }

  @GET
  @Path("/transactions")
  @Operation(
      summary = "Movements to reconcile, with what keeps each from being settled",
      description =
          "Needs READ_TREASURY. reconciliationStatus=PENDING lists what no statement confirmed"
              + " yet. orderBy: createdAt, businessDate, reference, amount, currencyCode,"
              + " classification, processingStatus or reconciliationStatus.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = Movement.class)))
  public Response transactions(
      @BeanParam TreasuryReconciliationQuery query,
      @QueryParam("processingStatus") String processingStatus,
      @QueryParam("reconciliationStatus") String reconciliationStatus,
      @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(
        () ->
            monitor.transactions(
                query.toFilter(),
                TreasuryApi.option(
                    "processingStatus", TreasuryProcessingStatus.class, processingStatus),
                TreasuryApi.option(
                    "reconciliationStatus",
                    TreasuryReconciliationStatus.class,
                    reconciliationStatus),
                page.toWindow()));
  }

  @GET
  @Path("/transactions/{id}")
  @Operation(
      summary = "One movement with its entries, its blockers and what was booked for it",
      description = "Its history is that of /v2/treasury/transactions/{id}/history.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = MovementDetail.class)))
  public Response transaction(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> monitor.transaction(id));
  }

  @POST
  @Path("/transactions/{id}/discrepancy")
  @Operation(
      summary = "Mark a movement as a discrepancy, such as one the bank never booked",
      description = DECIDES + " It is not settled until somebody ends the discrepancy.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = MovementDetail.class)))
  @ApiResponse(responseCode = "409", description = "The movement changed since it was read")
  public Response disputeMovement(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.MovementDecision.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var decision = TreasuryApi.parse(json, TreasuryApi.MovementDecision.class);
          reconciliation.disputeMovement(
              id, TreasuryApi.required("version", decision.version()), decision.reason());
          return monitor.transaction(id);
        });
  }

  @POST
  @Path("/transactions/{id}/resolve")
  @Operation(
      summary = "End the discrepancy of a movement once its cause is explained",
      description =
          DECIDES + " Entries that contradict it have to be decided first. It settles nothing.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = MovementDetail.class)))
  @ApiResponse(responseCode = "409", description = "The movement changed since it was read")
  public Response resolveMovement(
      @PathParam("id") long id,
      @RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = TreasuryApi.MovementDecision.class)))
          String json) {
    return TreasuryApi.respond(
        () -> {
          var decision = TreasuryApi.parse(json, TreasuryApi.MovementDecision.class);
          reconciliation.resolveMovement(
              id, TreasuryApi.required("version", decision.version()), decision.reason());
          return monitor.transaction(id);
        });
  }
}
