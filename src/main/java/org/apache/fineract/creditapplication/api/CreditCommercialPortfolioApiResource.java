/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationHistoryReadPlatformService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/** Read-only commercial portfolio of credit applications in origination. */
@Path("/v2/credit-applications/commercial-portfolio")
@Component
@Tag(
    name = "Credit Applications",
    description = "Server-side search over authoritative Fineract loan applications")
@RequiredArgsConstructor
public class CreditCommercialPortfolioApiResource {

  private static final String RESOURCE_NAME_FOR_PERMISSIONS = "LOAN";

  private final PlatformSecurityContext context;
  private final CreditCommercialPortfolioReadPlatformService portfolioReadPlatformService;
  private final CreditOriginationHistoryReadPlatformService historyReadPlatformService;

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the commercial portfolio",
      description =
          "Read-only, office-scoped eight-stage portfolio of credit applications in origination"
              + " (Fineract applications and fresh Twenty CRM applications without a loan) plus"
              + " those disbursed in the reporting period (periodFrom/periodTo, default the"
              + " business month to date). Filters q, officeId, executiveId, productId,"
              + " customerProfile, stage and aging apply on the server to the metrics, the stage"
              + " funnel, the regulatory summary and the page alike. A branch or executive outside"
              + " the user's office hierarchy is refused with 403. Ordered by days since the last"
              + " recorded action (sortOrder DESC by default). businessHourSlaCompliance stays null"
              + " until the SLA is defined. Each application carries the same type, previous"
              + " credit, regulatory rules and file index summary as its individual origination"
              + " board; a value that no source publishes is reported as unknown. The idHash is"
              + " only returned masked, and neither this call nor its polling opens a file or"
              + " records a file query.")
  public CreditCommercialPortfolioData retrievePortfolio(
      @BeanParam final CreditCommercialPortfolioRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return portfolioReadPlatformService.retrieve(request);
  }

  @GET
  @Path("/applications/{creditApplicationId}/history")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a credit application's origination history",
      description =
          "Recorded stage and score-component events, Fineract lifecycle dates, the prospect"
              + " registration, the verified Twenty CRM timeline and human decisions of a Fineract"
              + " credit application in the user's office hierarchy, newest first.")
  public CreditOriginationHistoryData retrieveHistory(
      @PathParam("creditApplicationId") final Long creditApplicationId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return historyReadPlatformService.retrieve(creditApplicationId);
  }

  @GET
  @Path("/prospects/{applicationId}/history")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a CRM credit application's origination history",
      description =
          "History of a Twenty CRM credit Opportunity by its Application ID (never a Fineract loan"
              + " ID). A prospect written back with a Fineract loan returns that loan's history."
              + " Returns 503 when the CRM projection is unavailable or stale.")
  public CreditOriginationHistoryData retrieveProspectHistory(
      @PathParam("applicationId") final String applicationId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return historyReadPlatformService.retrieveProspect(applicationId);
  }
}
