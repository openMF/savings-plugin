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
@Path("/v1/investment-applications/{id}/renewals")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Renewals",
    description = "Renewal limits, effective rate readiness and preparation")
@RequiredArgsConstructor
public class InvestmentRenewalApiResource {
  private final InvestmentRenewalService service;

  @GET
  @Path("/current")
  public Response current(@PathParam("id") String id) {
    return respond(() -> service.current(id));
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
  @Path("/cycles")
  public Response cycles(
      @PathParam("id") String id,
      @QueryParam("after") @DefaultValue("-1") int after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.cycles(id, after, limit));
  }

  @POST
  @Path("/prepare")
  public Response prepare(@PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> service.prepare(id, key));
  }
}
