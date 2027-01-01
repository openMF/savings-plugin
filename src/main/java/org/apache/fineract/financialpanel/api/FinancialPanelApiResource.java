/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.financialpanel.data.FinancialPanelHistoryData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.service.FinancialPanelReadPlatformService;
import org.apache.fineract.financialpanel.service.FinancialPanelRegulatoryReadPlatformService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * Read-only Financial Panel (WEB-1671, extended by WEB-1841): prospects, credits and collections of
 * the complete customer lifecycle, and the regulatory state of every credit file. It never moves a
 * stage, assigns a task, escalates, submits a report or deletes a file.
 */
@Path("/v2/financial-panel")
@Component
@Tag(
    name = "Financial Panel",
    description =
        "Read-only lifecycle dashboard over Twenty CRM projections and authoritative Mifos X data")
@RequiredArgsConstructor
public class FinancialPanelApiResource {

  private static final String RESOURCE_NAME_FOR_PERMISSIONS = "FINANCIAL_PANEL";

  private final PlatformSecurityContext context;
  private final FinancialPanelReadPlatformService readPlatformService;
  private final FinancialPanelRegulatoryReadPlatformService regulatoryReadPlatformService;

  @GET
  @Path("/summary")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the financial panel summary",
      description =
          "Authoritative counts over the complete authorized population (optionally one branch):"
              + " pending prospects, credit applications and collection tasks, NONE (neutral),"
              + " YELLOW, ORANGE, RED and UNKNOWN aging per section, and prospects more than ten"
              + " days without a recorded action (target zero). Requires READ_FINANCIAL_PANEL;"
              + " a section the user may not read (PROSPECTS: READ_PROSPECT; CREDITS: READ_LOAN;"
              + " COLLECTIONS: READ_LOAN and READ_AUDIT) is returned with authorized=false and"
              + " null counts. A branch outside the user's office hierarchy is refused with 403.")
  public FinancialPanelSummaryData retrieveSummary(
      @QueryParam("officeId")
          @Parameter(description = "Branch inside the authenticated user's office hierarchy")
          final Long officeId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return readPlatformService.summary(officeId);
  }

  @GET
  @Path("/tasks")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Search financial panel tasks",
      description =
          "One page of pending lifecycle tasks, filtered on the server by section, search (Application"
              + " ID, customer name, responsible person, loan account), stage, aging, branch and"
              + " responsible person, ordered by days since the last recorded action (DESC by"
              + " default; unknown and not-applicable aging last). totalFilteredRecords and the"
              + " facets cover the complete authorized population. A section, branch or staff"
              + " filter the user may not read is refused with 403.")
  public FinancialPanelTasksData retrieveTasks(
      @BeanParam final FinancialPanelTasksRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return readPlatformService.tasks(request);
  }

  @GET
  @Path("/tasks/{taskKey}/history")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve a task's audit timeline",
      description =
          "Every recorded transition of LOAN-{loanId}, CRM-{applicationId} or"
              + " REGISTRATION-{prospectId}, oldest first, across the customer lifecycle, with its"
              + " responsible user or system, timestamp, source and source reference. complete is"
              + " false and completeness names each partial, unavailable or unauthorized source;"
              + " missing transitions are never reconstructed. A CRM Opportunity written back"
              + " with a Fineract loan returns that loan's timeline. 404 for an absent or"
              + " invisible task; 503 when an Opportunity cannot be verified because the CRM"
              + " projection is unavailable or stale.")
  public FinancialPanelHistoryData retrieveHistory(@PathParam("taskKey") final String taskKey) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return readPlatformService.history(taskKey);
  }

  @GET
  @Path("/time-and-motion-report")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the time-and-motion report",
      description =
          "Every recorded workflow transition whose UTC event date falls in fromDate..toDate"
              + " (default the business month to date, at most 92 days), optionally one section"
              + " and branch, oldest first, with responsible user, date and timestamp. Human"
              + " decisions (manual review, Credit Bureau authorization, AML opinion, customer"
              + " creation approval) come from the verified CRM timeline. The report is complete"
              + " for its scope or refused: more than maxTransitions transitions returns 400 and"
              + " the scope must be narrowed.")
  public FinancialPanelReportData retrieveTimeAndMotionReport(
      @BeanParam final FinancialPanelReportRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return readPlatformService.timeAndMotionReport(request);
  }

  @GET
  @Path("/regulatory/summary")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the regulatory summary of the credit files",
      description =
          "Totals over every credit file the user may see, settled and historical ones included:"
              + " completeness of the index, retention and legal holds, NOM-151 certificates,"
              + " requests of the CNBV, the deadlines R1 to R6, and the C-0441 credits and"
              + " submission (R7) of one quarter. They are not part of the operational totals. A"
              + " count is omitted, never zero, when no source reported its evidence, and sources"
              + " names the ones that are unavailable. Requires READ_FINANCIAL_PANEL and READ_LOAN;"
              + " the requests of the CNBV also READ_AUDIT (authorized=false without it). It opens"
              + " no file, so nothing is logged.")
  public FinancialPanelRegulatorySummaryData retrieveRegulatorySummary(
      @QueryParam("officeId")
          @Parameter(description = "Branch inside the authenticated user's office hierarchy")
          final Long officeId,
      @QueryParam("quarter")
          @Parameter(
              description =
                  "Quarter of the C-0441 report, such as 2028-Q1; by default the one whose"
                      + " submission is due next")
          final String quarter) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return regulatoryReadPlatformService.summary(officeId, quarter);
  }

  @GET
  @Path("/regulatory/files")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Search credit files",
      description =
          "One page of the credit files the user may see: applications in origination, won"
              + " Opportunities, granted and settled credits, and any file under a legal hold."
              + " Filters, order and page apply on the server; totalFilteredRecords and the facets"
              + " cover every file, never the page. Each file has the state of its index, NOM-151"
              + " certificates, retention and C-0441 credit event, but not the index itself, which"
              + " is only read, and logged, at /v2/credit-applications/{id}/origination-board/"
              + "file-index. Requires READ_FINANCIAL_PANEL and READ_LOAN.")
  public FinancialPanelRegulatoryFilesData retrieveRegulatoryFiles(
      @BeanParam final FinancialPanelRegulatoryFilesRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return regulatoryReadPlatformService.files(request);
  }

  @GET
  @Path("/regulatory/files/{fileKey}")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the regulatory state of one credit file",
      description =
          "The same values as in the list for LOAN-{loanId} or CRM-{applicationId}. An Opportunity"
              + " that already has a loan returns the file of the loan. 404 for a file that does"
              + " not exist or is outside the user's office hierarchy; 503 when an Opportunity"
              + " cannot be verified because the CRM projection is unavailable or stale. Nothing"
              + " is logged, because the index is not opened.")
  public CreditRegulatoryFileData retrieveRegulatoryFile(
      @PathParam("fileKey") final String fileKey) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    return regulatoryReadPlatformService.file(fileKey);
  }
}
