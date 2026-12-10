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
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Read-only financing preview for CSAF / C.Simple / Auto quotations. It never posts a loan,
 * disbursement, repayment, charge, hold or journal entry, and it produces no amortization schedule.
 */
@Component
@Path("/v1/credit-quotations")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credit Quotation", description = "Read-only financing preview; no financial execution")
@RequiredArgsConstructor
public class CreditFinancingPreviewApiResource {
  private final CreditFinancingPreviewService service;

  @POST
  @Path("/financing-preview")
  @Operation(
      summary = "Calculate the financing breakdown for a quotation",
      description =
          "Uses the effective published credit product policy version and native evidence only."
              + " Repeat the request to recalculate.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = CreditFinancingPreviewData.Preview.class)))
  public Response preview(
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema = @Schema(implementation = CreditFinancingPreviewData.Request.class)))
          String json) {
    try {
      // Explicit codec preserves monetary notation regardless of the deployment JSON provider.
      return Response.ok(
              CreditProductJson.JSON.toJson(service.preview(json)), MediaType.APPLICATION_JSON)
          .build();
    } catch (CreditFinancingPreviewService.PolicyVersionChanged e) {
      return Response.status(Response.Status.CONFLICT)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              CreditProductJson.JSON.toJson(
                  Map.of(
                      "developerMessage",
                      e.getMessage() + " Recalculate with the effective version.",
                      "httpStatusCode",
                      "409",
                      "defaultUserMessage",
                      "The credit product policy version changed.",
                      "userMessageGlobalisationCode",
                      "error.msg.credit.financing.policy.version.changed",
                      "effectivePolicyVersion",
                      e.effectiveVersion,
                      "errors",
                      List.of())))
          .build();
    }
  }
}
