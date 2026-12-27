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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.StpData;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpMonitor;
import org.apache.fineract.treasury.service.StpNotificationHandler;
import org.apache.fineract.treasury.service.StpOutboundTransactionService;
import org.apache.fineract.treasury.service.StpOutboundTransactionService.NewPayment;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/treasury/stp")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Treasury STP",
    description =
        "Customer payments and deposits through STP. Accounts appear by their last four digits."
            + " ACCEPTED means that STP reported a payment as applied; it is not settlement, and no"
            + " customer account is debited or credited here")
@RequiredArgsConstructor
public class StpApiResource {
  /** Credentials of the platform, which are no business of an integration contract. */
  private static final Set<String> WITHHELD =
      Set.of("authorization", "cookie", "fineract-platform-tfa-token");

  private final StpOutboundTransactionService payments;
  private final StpNotificationHandler notifications;
  private final StpMonitor monitor;
  private final TreasuryAuthorizationInbox inbox;

  @POST
  @Path("/payments")
  @Operation(
      summary = "Record a payment that is to leave through STP",
      description =
          "Needs CREATE_TREASURY_TRANSACTION. It sends nothing: the movement needs a batch of an"
              + " STP service and all its signatures. The classification comes from the approved"
              + " rules. Repeating a request under its idempotencyKey returns the first record.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TreasuryTransaction.class)))
  @ApiResponse(responseCode = "409", description = "The idempotencyKey stands for another request")
  public Response pay(
      @RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = NewPayment.class)))
          String json) {
    return TreasuryApi.respond(
        () -> inbox.masked(payments.create(TreasuryApi.parse(json, NewPayment.class))));
  }

  @GET
  @Path("/transactions")
  @Operation(
      summary = "STP movements in both directions",
      description =
          "Needs READ_TREASURY. unmatched=true lists what a person has to classify. orderBy:"
              + " createdAt, businessDate, reference, amount, currencyCode, classification or"
              + " processingStatus.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = StpData.Movement.class)))
  public Response movements(@BeanParam StpQuery query, @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(() -> monitor.movements(query.toFilter(), page.toWindow()));
  }

  @GET
  @Path("/transactions/{id}")
  @Operation(
      summary = "One movement with its payee, its orders and everything STP said about it",
      description = "Customer data is withheld without READ_CLIENT.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = StpData.Detail.class)))
  public Response movement(@PathParam("id") long id) {
    return TreasuryApi.respond(() -> monitor.movement(id));
  }

  @POST
  @Path("/notifications")
  @Consumes(MediaType.WILDCARD)
  @Operation(
      summary = "Deliver a notice of STP, exactly as STP sent it",
      description =
          "Needs a head office user with RECEIVE_TREASURY_STP, and the proof of origin that the"
              + " integration contract defines. The notice is kept once and applied by the next"
              + " run of the agent. Repeating it changes nothing.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = StpData.Receipt.class)))
  @ApiResponse(responseCode = "403", description = "Not authentic, not readable, or STP is off")
  @ApiResponse(responseCode = "409", description = "An identifier was used for another event")
  public Response receive(@Context HttpHeaders headers, InputStream body) {
    return TreasuryApi.respond(() -> notifications.receive(headers(headers), body));
  }

  @GET
  @Path("/notifications")
  @Operation(
      summary = "Everything STP said, including what belongs to no movement",
      description =
          "For head office users with READ_TREASURY. orderBy: receivedAt, businessDate, status or"
              + " amount.")
  @ApiResponse(
      responseCode = "200",
      description = "totalFilteredRecords and pageItems",
      content = @Content(schema = @Schema(implementation = StpData.Event.class)))
  public Response events(
      @QueryParam("businessDate") String businessDate,
      @QueryParam("kind") String kind,
      @QueryParam("status") String status,
      @QueryParam("trackingReference") String trackingReference,
      @BeanParam TreasuryPageQuery page) {
    return TreasuryApi.respond(
        () ->
            monitor.events(
                TreasuryApi.date("businessDate", businessDate),
                TreasuryApi.option("kind", Kind.class, kind),
                TreasuryApi.option("status", EventStatus.class, status),
                TreasuryApi.text(trackingReference),
                page.toWindow()));
  }

  private static Map<String, String> headers(HttpHeaders headers) {
    Map<String, String> result = new HashMap<>();
    headers
        .getRequestHeaders()
        .forEach(
            (name, values) -> {
              String key = name.toLowerCase(Locale.ROOT);
              if (!WITHHELD.contains(key)) result.put(key, String.join(",", values));
            });
    return result;
  }
}
