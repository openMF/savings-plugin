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
@Path("/v1/investment-applications/{id}/reconciliation")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Investment Reconciliation")
@RequiredArgsConstructor
public class InvestmentFinancialReconciliationApiResource {
  private final InvestmentFinancialReconciliationService reconciliation;

  @GET
  public Response discrepancies(@PathParam("id") String id) {
    return respond(() -> reconciliation.report(id));
  }

  @POST
  public Response recordDiscrepancies(
      @PathParam("id") String id, @HeaderParam("Idempotency-Key") String key) {
    return respond(() -> reconciliation.record(id, key));
  }

  @GET
  @Path("/history")
  public Response discrepancyHistory(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> reconciliation.history(id, after, limit));
  }
}
