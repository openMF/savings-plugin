/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationApiResource.respond;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/investment-applications/{id}/contracts")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Contracts",
    description = "Contract preparation metadata and version history")
@RequiredArgsConstructor
public class InvestmentContractApiResource {
  private final InvestmentContractService service;

  @GET
  @Path("/template")
  public Response template(@PathParam("id") String id) {
    return respond(() -> service.template(id));
  }

  @GET
  public Response readiness(@PathParam("id") String id) {
    return respond(() -> service.readiness(id));
  }

  @POST
  public Response prepare(@PathParam("id") String id, String json) {
    return respond(() -> service.prepare(id, json));
  }

  @POST
  @Path("/generate")
  public Response generate(@PathParam("id") String id) {
    return Response.status(409)
        .type(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .entity(InvestmentProductJson.JSON.toJson(service.generationBlockers(id)))
        .build();
  }

  @POST
  @Path("/{version}/document")
  public Response linkDocument(
      @PathParam("id") String id, @PathParam("version") long version, String json) {
    return respond(() -> service.linkDocument(id, version, json));
  }

  @GET
  @Path("/{version}")
  public Response get(@PathParam("id") String id, @PathParam("version") long version) {
    return respond(() -> service.get(id, version));
  }

  @GET
  @Path("/history")
  public Response history(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.history(id, after, limit));
  }
}
