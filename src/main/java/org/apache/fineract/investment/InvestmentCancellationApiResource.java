/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationApiResource.respond;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/investment-applications/{id}/cancellation")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Cancellation",
    description = "Premature settlement preview and non-renewal decisions")
@RequiredArgsConstructor
public class InvestmentCancellationApiResource {
  private final InvestmentCancellationService cancellation;

  @GET
  @Path("/preview")
  public Response preview(@PathParam("id") String id) {
    return respond(() -> cancellation.preview(id));
  }

  @GET
  @Path("/non-renewal")
  public Response nonRenewal(@PathParam("id") String id) {
    return respond(() -> cancellation.optOut(id));
  }

  @POST
  @Path("/requests")
  public Response request(
      @PathParam("id") String id,
      @QueryParam("nonRenewal") boolean optOut,
      @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> cancellation.request(id, optOut, key));
  }

  @POST
  @Path("/requests/{requestId}/approve")
  public Response approve(
      @PathParam("id") String id,
      @PathParam("requestId") long requestId,
      @QueryParam("nonRenewal") boolean optOut,
      @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> cancellation.decide(id, optOut, requestId, true, key));
  }

  @POST
  @Path("/requests/{requestId}/reject")
  public Response reject(
      @PathParam("id") String id,
      @PathParam("requestId") long requestId,
      @QueryParam("nonRenewal") boolean optOut,
      @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> cancellation.decide(id, optOut, requestId, false, key));
  }

  @GET
  @Path("/history")
  public Response history(
      @PathParam("id") String id,
      @QueryParam("nonRenewal") boolean optOut,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> cancellation.history(id, optOut, after, limit));
  }

  @GET
  @Path("/closure-evidence")
  public Response closure(@PathParam("id") String id) {
    return respond(() -> cancellation.closure(id));
  }

  @POST
  @Path("/closure-evidence")
  public Response reconcile(
      @PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> cancellation.reconcile(id, key));
  }

  @GET
  @Path("/closure-evidence/history")
  public Response closureHistory(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> cancellation.closureHistory(id, after, limit));
  }
}
