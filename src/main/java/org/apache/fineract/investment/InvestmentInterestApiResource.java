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
@Path("/v1/investment-applications/{id}/interest")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Interest",
    description = "Gross projections, native interest evidence and readiness")
@RequiredArgsConstructor
public class InvestmentInterestApiResource {
  private final InvestmentInterestService service;

  @GET
  @Path("/readiness")
  public Response readiness(@PathParam("id") String id) {
    return respond(() -> service.readiness(id));
  }

  @GET
  @Path("/schedule")
  public Response schedule(@PathParam("id") String id) {
    return respond(() -> service.schedule(id));
  }

  @GET
  @Path("/periods/{period}")
  public Response period(@PathParam("id") String id, @PathParam("period") int period) {
    return respond(() -> service.period(id, period));
  }

  @GET
  @Path("/history")
  public Response history(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.history(id, after, limit));
  }

  @GET
  @Path("/postings")
  public Response postings(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.postings(id, after, limit));
  }

  @GET
  @Path("/payouts")
  public Response payouts(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.payouts(id, after, limit));
  }

  @POST
  @Path("/validate")
  public Response validate(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> service.validate(id, key));
  }
}
