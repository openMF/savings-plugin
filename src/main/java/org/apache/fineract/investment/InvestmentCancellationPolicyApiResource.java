/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationApiResource.respond;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/investment-products/{productId}/cancellation-policies/{code}/{revision}")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class InvestmentCancellationPolicyApiResource {
  private final InvestmentPenaltyPolicyService policies;

  @GET
  public Response get(
      @PathParam("productId") long product,
      @PathParam("code") String code,
      @PathParam("revision") long revision) {
    return respond(() -> policies.get(product, code, revision));
  }

  @PUT
  @Consumes(MediaType.APPLICATION_JSON)
  public Response propose(
      @PathParam("productId") long product,
      @PathParam("code") String code,
      @PathParam("revision") long revision,
      String json) {
    return respond(() -> policies.propose(product, code, revision, json));
  }

  @POST
  @Path("/approve")
  public Response approve(
      @PathParam("productId") long product,
      @PathParam("code") String code,
      @PathParam("revision") long revision) {
    return respond(() -> policies.approve(product, code, revision));
  }
}
