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
@Path("/v1/investment-applications/{id}/tax")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Investment Tax")
@RequiredArgsConstructor
public class InvestmentTaxApiResource {
  private final InvestmentTaxIntegrationService tax;

  @GET
  public Response assessTax(
      @PathParam("id") String id,
      @QueryParam("from") String from,
      @QueryParam("through") String through) {
    return respond(() -> tax.assess(id, from, through));
  }

  @POST
  @Path("/assessments")
  public Response captureTax(
      @PathParam("id") String id,
      @QueryParam("from") String from,
      @QueryParam("through") String through,
      @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> tax.capture(id, from, through, key));
  }

  @GET
  @Path("/history")
  public Response taxHistory(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> tax.history(id, after, limit));
  }
}
