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
@Path("/v1/investment-applications/{id}/maturity")
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Maturity",
    description = "Native maturity status, settlement preview and evidence")
@RequiredArgsConstructor
public class InvestmentMaturityApiResource {
  private final InvestmentMaturityService service;

  @GET
  @Path("/status")
  public Response status(@PathParam("id") String id) {
    return respond(() -> service.status(id));
  }

  @GET
  @Path("/settlement-preview")
  public Response preview(@PathParam("id") String id) {
    return respond(() -> service.preview(id));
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
  @Path("/transfer-evidence")
  public Response transfers(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.transfers(id, after, limit));
  }

  @POST
  @Path("/reconcile")
  public Response reconcile(
      @PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> service.reconcile(id, key));
  }
}
