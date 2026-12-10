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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Read-only PF or PD quotation schedule. It never creates a loan or a native schedule and never
 * posts a disbursement, repayment, charge or journal entry; a schedule does not authorize
 * origination.
 */
@Component
@Path("/v1/credit-quotations/amortization-preview")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credit Quotation", description = "Read-only financing preview; no financial execution")
@RequiredArgsConstructor
public class CreditAmortizationPreviewApiResource {
  private final CreditAmortizationPreviewService service;

  @POST
  @Operation(
      summary = "Calculate the amortization schedule of a quotation",
      description =
          "Returns exactly one schedule, for the selected PF or PD type, on the financed principal"
              + " of the financing preview and the effective published policy version. Native"
              + " Fineract is asked to calculate the equivalent schedule for comparison only.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = CreditAmortizationPreviewData.Preview.class)))
  public Response preview(
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditAmortizationPreviewData.Request.class)))
          String json) {
    return quotationResponse(() -> service.preview(json));
  }

  static Response quotationResponse(Supplier<?> quotation) {
    try {
      // Explicit codec preserves monetary notation regardless of the deployment JSON provider.
      return Response.ok(CreditProductJson.JSON.toJson(quotation.get()), MediaType.APPLICATION_JSON)
          .build();
    } catch (CreditFinancingPreviewService.PolicyVersionChanged e) {
      var body =
          conflict(
              e.getMessage() + " Recalculate with the effective version.",
              "The credit product policy version changed.",
              "error.msg.credit.financing.policy.version.changed");
      body.put("effectivePolicyVersion", e.effectiveVersion);
      return conflict(body);
    } catch (CreditAmortizationPreviewService.FinancingChanged e) {
      var body =
          conflict(
              e.getMessage() + " Review the current financing breakdown before the schedule.",
              "The financing breakdown changed.",
              "error.msg.credit.amortization.financing.changed");
      body.put("currentFinancingPreviewHash", e.currentHash);
      return conflict(body);
    }
  }

  static LinkedHashMap<String, Object> conflict(
      String developerMessage, String userMessage, String code) {
    var body = new LinkedHashMap<String, Object>();
    body.put("developerMessage", developerMessage);
    body.put("httpStatusCode", "409");
    body.put("defaultUserMessage", userMessage);
    body.put("userMessageGlobalisationCode", code);
    body.put("errors", List.of());
    return body;
  }

  static Response conflict(LinkedHashMap<String, Object> body) {
    return Response.status(Response.Status.CONFLICT)
        .type(MediaType.APPLICATION_JSON)
        .entity(CreditProductJson.JSON.toJson(body))
        .build();
  }
}
