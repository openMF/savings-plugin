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
import org.apache.fineract.creditapplication.data.CreditApplicationData;
import org.apache.fineract.creditapplication.data.CreditApplicationSearchRequest;
import org.apache.fineract.creditapplication.data.CreditFileConsultationRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.service.CreditApplicationReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationDashboardReadPlatformService;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/** Back-office search resource for Fineract credit/loan applications. */
@Path("/v2/credit-applications")
@Component
@Tag(
    name = "Credit Applications",
    description = "Server-side search over authoritative Fineract loan applications")
@RequiredArgsConstructor
public class CreditApplicationApiResource {

  private static final String RESOURCE_NAME_FOR_PERMISSIONS = "LOAN";

  private final PlatformSecurityContext context;
  private final CreditApplicationReadPlatformService readPlatformService;
  private final CreditOriginationBoardReadPlatformService originationBoardReadPlatformService;
  private final CreditOriginationDashboardReadPlatformService
      originationDashboardReadPlatformService;

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Search credit applications",
      description =
          "Returns an office-scoped, filtered and deterministically sorted page of loan"
              + " applications. Dates use yyyy-MM-dd and amounts use proposed/requested principal.")
  public Page<CreditApplicationData> search(
      @BeanParam final CreditApplicationSearchRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return readPlatformService.search(request);
  }

  @GET
  @Path("/{creditApplicationId}/origination-board")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a credit application's origination board",
      description =
          "Returns all nine source-qualified origination phases, the parametric score with"
              + " component-level evidence and its projected range, aging since the last recorded"
              + " action, human decisions, the regulatory rules, a summary of the file index and"
              + " the Twenty CRM synchronization status. The Fineract loan is the"
              + " authoritative credit application and must be visible in the authenticated"
              + " user's office hierarchy. Read-only: it never moves a stage.")
  public CreditOriginationBoardData retrieveOriginationBoard(
      @PathParam("creditApplicationId") final Long creditApplicationId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return originationBoardReadPlatformService.retrieve(creditApplicationId);
  }

  @GET
  @Path("/prospects/{applicationId}/origination-board")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a CRM credit prospect's origination board",
      description =
          "Returns the origination board of a Twenty CRM credit Opportunity by its Application ID"
              + " (never a Fineract loan ID). A prospect already written back with a Fineract loan"
              + " returns that loan's board. A prospect without a loan is built from the verified"
              + " CRM projection, no older than one minute, and must belong to a client or branch"
              + " inside the user's office hierarchy. Returns 503 when the CRM projection is"
              + " unavailable or stale.")
  public CreditOriginationBoardData retrieveProspectOriginationBoard(
      @PathParam("applicationId") final String applicationId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return originationBoardReadPlatformService.retrieveProspect(applicationId);
  }

  @GET
  @Path("/{creditApplicationId}/origination-board/file-index")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a credit application's file index",
      description =
          "Where each document of this application's file resides (system, external ID and"
              + " custodian), never a document or a link to one, and the latest queries of the file"
              + " made through Mifos. Every successful query is logged with the user, their roles"
              + " and the time, and the request fails if it cannot be logged, so clients must call"
              + " it only when a user asks for the file. Needs READ_LOAN and"
              + " READ_CREDIT_APPLICATION_FILE. The status is UNKNOWN, and nothing is logged, when"
              + " no current Twenty CRM projection publishes the file. consultationCategory,"
              + " consultationReason and requestReference are optional and stored with the query."
              + " Each document has the status of its NOM-151 certificate, UNKNOWN unless its"
              + " source reports it.")
  public CreditOriginationFileIndexData retrieveFileIndex(
      @PathParam("creditApplicationId") final Long creditApplicationId,
      @BeanParam final CreditFileConsultationRequest consultation) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return originationBoardReadPlatformService.retrieveFileIndex(creditApplicationId, consultation);
  }

  @GET
  @Path("/prospects/{applicationId}/origination-board/file-index")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a CRM credit prospect's file index",
      description =
          "The file index of a Twenty CRM credit Opportunity by its Application ID, logged and"
              + " authorized like that of a credit application. A prospect needs no Fineract client"
              + " to be logged. Returns 503 when the CRM projection is unavailable or stale.")
  public CreditOriginationFileIndexData retrieveProspectFileIndex(
      @PathParam("applicationId") final String applicationId,
      @BeanParam final CreditFileConsultationRequest consultation) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return originationBoardReadPlatformService.retrieveProspectFileIndex(
        applicationId, consultation);
  }

  @GET
  @Path("/origination-dashboard")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the credit origination dashboard",
      description =
          "Read-only, office-scoped KPIs over Fineract credit applications and fresh Twenty CRM"
              + " credit prospects without a loan: active and stalled (orange 6-10, red more than"
              + " 10 days since the last recorded action) prospects and applications, the"
              + " parametric-score population and outcome distribution, the nine-phase"
              + " distribution and a paginated list of applications inactive for more than ten"
              + " days. Filters by branch (officeId), product and customerProfile apply on the"
              + " server, and every metric covers the whole authorized, filtered population."
              + " progressRate and slaCompliance stay null until their formulas are confirmed.")
  public CreditOriginationDashboardData retrieveOriginationDashboard(
      @BeanParam final CreditOriginationDashboardRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return originationDashboardReadPlatformService.retrieve(request);
  }
}
