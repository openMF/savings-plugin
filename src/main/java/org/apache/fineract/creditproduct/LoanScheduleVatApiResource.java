/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Read-only; complements GET /loans/{loanId}?associations=repaymentSchedule. */
@Component
@Path("/v1/loans/{loanId}/repayment-schedule/vat-breakdown")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Loan Repayment Schedule VAT")
@RequiredArgsConstructor
public class LoanScheduleVatApiResource {
  private final LoanScheduleVatService service;

  @GET
  @Operation(
      summary = "VAT breakdown of a loan's native repayment schedule",
      description =
          "Per native installment: ordinary interest with VAT projected from the loan's credit"
              + " policy version (native Fineract has no VAT on interest), fees and penalties with"
              + " the VAT native Fineract recorded for them. Requires READ_LOAN and the loan's"
              + " office within the user's hierarchy. Never changes a balance.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = LoanScheduleVatData.Breakdown.class)))
  public Response breakdown(@PathParam("loanId") long loanId) {
    // Explicit codec: decimals keep their notation and null fields stay present.
    return Response.ok(
            CreditProductJson.JSON.toJson(service.breakdown(loanId)), MediaType.APPLICATION_JSON)
        .build();
  }
}
