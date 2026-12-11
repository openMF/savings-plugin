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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/credit-quotations/cost-preview")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credit Quotation")
@RequiredArgsConstructor
public class CreditCostPreviewApiResource {
  private final CreditCostPreviewService service;

  @POST
  @Operation(summary = "Quote financing, annual fees, VAT and native accounting configuration")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditCostPreviewData.Preview.class)))
  public Response preview(
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditAmortizationPreviewData.Request.class)))
          String json) {
    return CreditAmortizationPreviewApiResource.quotationResponse(() -> service.preview(json));
  }
}
