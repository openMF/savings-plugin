/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Query parameters of the financial panel task list (the summary accepts officeId only). */
@Getter
@Setter
@NoArgsConstructor
public class FinancialPanelTasksRequest {

  @QueryParam("section")
  @Parameter(description = "PROSPECTS, CREDITS or COLLECTIONS")
  private String section;

  @QueryParam("q")
  @Parameter(
      description =
          "Application ID, prospect reference, customer name or responsible person fragment, or an"
              + " exact loan account number or loan ID")
  private String q;

  @QueryParam("stage")
  @Parameter(
      description =
          "Prospect category (NEW, DOCUMENTATION_IN_PROGRESS, KYC_VERIFICATION, ACTION_REQUIRED,"
              + " HUMAN_REVIEW, VERIFIED, UNMAPPED), credit stage (PARAMETRIC_SCORE,"
              + " FILE_INTEGRATION, CREDIT_ANALYSIS, APPROVAL, LEGAL_INSTRUMENTATION, DISBURSEMENT)"
              + " or collection status (IN_ARREARS, CURRENT)")
  private String stage;

  @QueryParam("aging")
  @Parameter(description = "NONE, YELLOW, ORANGE, RED, UNKNOWN or NOT_APPLICABLE")
  private String aging;

  @QueryParam("officeId")
  @Parameter(description = "Branch; must be inside the authenticated user's office hierarchy")
  private Long officeId;

  @QueryParam("responsibleStaffId")
  @Parameter(
      description =
          "Fineract staff ID of the responsible person; the staff office must be inside the"
              + " user's office hierarchy")
  private Long responsibleStaffId;

  @QueryParam("responsible")
  @Parameter(description = "Responsible person or department name, matched case-insensitively")
  private String responsible;

  @DefaultValue("daysSinceLastAction")
  @QueryParam("orderBy")
  private String orderBy = "daysSinceLastAction";

  @DefaultValue("DESC")
  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC; unknown and not-applicable aging always sort last")
  private String sortOrder = "DESC";

  @DefaultValue("0")
  @QueryParam("offset")
  private Integer offset = 0;

  @DefaultValue("50")
  @QueryParam("limit")
  @Parameter(description = "Page size (1-200)")
  private Integer limit = 50;
}
