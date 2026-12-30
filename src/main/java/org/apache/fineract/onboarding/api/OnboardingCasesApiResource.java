/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.AcquisitionBoardData;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData;
import org.apache.fineract.onboarding.data.EnrollmentCaseData;
import org.apache.fineract.onboarding.data.EnrollmentCasesRequest;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData;
import org.apache.fineract.onboarding.service.AcquisitionBoardReadPlatformService;
import org.apache.fineract.onboarding.service.EnrollmentStatusReadPlatformService;
import org.springframework.stereotype.Component;

/** Back-office read model for source-qualified enrollment dashboard data. */
@Path("/v2/onboarding/cases")
@Component
@Tag(name = "Onboarding Cases", description = "Read enrollment status projections")
@RequiredArgsConstructor
public class OnboardingCasesApiResource {

  private static final String RESOURCE_NAME_FOR_PERMISSIONS = "CLIENT";
  private static final String ENROLLMENT_STATUS_RESOURCE_NAME = "ENROLLMENT_STATUS";

  private final PlatformSecurityContext context;
  private final EnrollmentStatusReadPlatformService readPlatformService;
  private final AcquisitionBoardReadPlatformService acquisitionBoardReadPlatformService;

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "List enrollment status cases",
      description =
          "Returns office-scoped enrollment cases with Fineract lifecycle and savings-plugin KYC"
              + " evidence. A clientId request also returns the four-stage enrollment dashboard"
              + " with CRM source availability, Mifos activation status, timeline, and the status"
              + " of the file index, its retention and the C-0441 data. The status of the file"
              + " index is a summary only, so this request is not logged as an access to the file.")
  public Page<EnrollmentCaseData> retrieveEnrollmentCases(
      @BeanParam final EnrollmentCasesRequest request) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    context.authenticatedUser().validateHasReadPermission(ENROLLMENT_STATUS_RESOURCE_NAME);
    return readPlatformService.retrieveEnrollmentCases(request);
  }

  @GET
  @Path("/{clientId}/file-index")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the file index of an enrollment case",
      description =
          "Returns, for each document of the client's current Opportunity, the system where it"
              + " resides, its external ID and its custodian, but never the document. The counts"
              + " cover the documents needed at the current stage. Every successful request is"
              + " logged with its user, role and UTC time, and the latest entries of that log are"
              + " returned. Without a current CRM projection the status is UNKNOWN, entries and"
              + " accessLog are null, and nothing is logged. A client outside the office hierarchy"
              + " of the user is reported as not found.")
  public EnrollmentFileIndexData retrieveFileIndex(@PathParam("clientId") final Long clientId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    context.authenticatedUser().validateHasReadPermission(ENROLLMENT_STATUS_RESOURCE_NAME);
    return readPlatformService.retrieveFileIndex(clientId);
  }

  @GET
  @Path("/{clientId}/accounts/{savingsAccountId}/acquisition-board")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the acquisition status board for a savings account",
      description =
          "Returns the six acquisition stages from explicit prospect events, Fineract savings"
              + " lifecycle state, and posted savings deposits and withdrawals, excluding reversed"
              + " transactions and reversal entries. The supplied"
              + " account must belong to the supplied client and the authenticated user's office"
              + " hierarchy. Completion values use UTC timestamps for prospect events and calendar"
              + " dates for account lifecycle and transactions. A completed stage may have no"
              + " recorded completion date. Transaction details include the numeric amount,"
              + " its exact decimal representation (amountExact), and the account currency."
              + " If the client has more than one prospect registration, the stages that depend on"
              + " it have the status AMBIGUOUS. The dashboard object holds the v1.3 journey of this"
              + " account. There, stages 1 to 3 come only from the Twenty CRM Opportunity linked to"
              + " the account, so the approval of the savings account does not complete the internal"
              + " control approval, and activation also needs the Opportunity to be Won. Its"
              + " sourceStatus tells whether that Opportunity is current. The status of the file"
              + " index is a summary only, so this request is not logged as an access to the file.")
  public AcquisitionBoardData retrieveAcquisitionBoard(
      @PathParam("clientId") final Long clientId,
      @PathParam("savingsAccountId") final Long savingsAccountId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    context.authenticatedUser().validateHasReadPermission("savingsaccount");
    context.authenticatedUser().validateHasReadPermission(ENROLLMENT_STATUS_RESOURCE_NAME);
    return acquisitionBoardReadPlatformService.retrieve(clientId, savingsAccountId);
  }

  @GET
  @Path("/{clientId}/accounts/{savingsAccountId}/acquisition-board/file-index")
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      summary = "Retrieve the file index of a deposit account",
      description =
          "Returns, for each document of the Opportunity linked to this account, the system where it"
              + " resides, its external ID and its custodian, but never the document. Every document"
              + " of the deposit file is listed, also when the source left it out. The counts cover"
              + " the documents needed at the current stage for the legal form of the client. Every"
              + " successful request is logged with its user, role, account and UTC time, and the"
              + " latest entries of that log for this account are returned. Without a current CRM"
              + " projection the status is UNKNOWN, entries and accessLog are null, and nothing is"
              + " logged. The account must belong to the client and to the office hierarchy of the"
              + " user.")
  public AcquisitionFileIndexData retrieveAcquisitionFileIndex(
      @PathParam("clientId") final Long clientId,
      @PathParam("savingsAccountId") final Long savingsAccountId) {
    context.authenticatedUser().validateHasReadPermission(RESOURCE_NAME_FOR_PERMISSIONS);
    context.authenticatedUser().validateHasReadPermission("savingsaccount");
    context.authenticatedUser().validateHasReadPermission(ENROLLMENT_STATUS_RESOURCE_NAME);
    return acquisitionBoardReadPlatformService.retrieveFileIndex(clientId, savingsAccountId);
  }
}
