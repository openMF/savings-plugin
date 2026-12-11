/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditAmortizationPreviewApiResource.conflict;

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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/credit-quotations/origination-readiness")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credit Quotation")
@RequiredArgsConstructor
public class CreditOriginationReadinessApiResource {
  private final CreditOriginationReadinessService service;

  @POST
  @Operation(summary = "Assess origination readiness for a reviewed credit quotation")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              schema = @Schema(implementation = CreditOriginationReadinessData.Assessment.class)))
  @ApiResponse(
      responseCode = "409",
      description = "The reviewed policy, cost or assessment changed")
  public Response assess(
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditOriginationReadinessData.Request.class)))
          String json) {
    try {
      return CreditAmortizationPreviewApiResource.quotationResponse(() -> service.assess(json));
    } catch (CreditFinancialAnalysisService.CostChanged e) {
      var body =
          conflict(
              "Recalculate and review the current cost preview before assessing origination.",
              e.getMessage(),
              "error.msg.credit.origination.cost.changed");
      body.put("currentCostPreviewHash", e.currentHash);
      return conflict(body);
    } catch (CreditOriginationReadinessService.AssessmentChanged e) {
      var body =
          conflict(
              "Review the current assessment before proceeding.",
              e.getMessage(),
              "error.msg.credit.origination.assessment.changed");
      body.put("currentAssessmentHash", e.currentHash);
      return conflict(body);
    }
  }
}
