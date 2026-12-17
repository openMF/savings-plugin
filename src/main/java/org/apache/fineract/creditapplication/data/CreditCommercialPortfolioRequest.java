/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Query parameters accepted by the commercial portfolio. */
@Getter
@Setter
@NoArgsConstructor
public class CreditCommercialPortfolioRequest {

  @QueryParam("q")
  @Parameter(description = "CRM Application ID or customer name fragment, or a loan account number")
  private String q;

  @QueryParam("officeId")
  @Parameter(description = "Branch; must be inside the authenticated user's office hierarchy")
  private Long officeId;

  @QueryParam("executiveId")
  @Parameter(
      description =
          "Fineract staff ID of the commercial executive (loan officer, else the client's staff);"
              + " the staff office must be inside the user's office hierarchy")
  private Long executiveId;

  @QueryParam("productId")
  private Long productId;

  @QueryParam("customerProfile")
  @Parameter(description = "NATURAL_PERSON, SOLE_PROPRIETORSHIP or LEGAL_ENTITY")
  private String customerProfile;

  @QueryParam("stage")
  @Parameter(
      description =
          "ONBOARDING, COMPLIANCE, PARAMETRIC_SCORE, FILE_INTEGRATION, CREDIT_ANALYSIS, APPROVAL,"
              + " LEGAL_INSTRUMENTATION or DISBURSEMENT")
  private String stage;

  @QueryParam("aging")
  @Parameter(description = "NONE, YELLOW, ORANGE, RED, UNKNOWN or NOT_APPLICABLE")
  private String aging;

  @QueryParam("periodFrom")
  @Parameter(description = "yyyy-MM-dd; first disbursement date of the completed cohort")
  private String periodFrom;

  @QueryParam("periodTo")
  @Parameter(description = "yyyy-MM-dd; last disbursement date of the completed cohort")
  private String periodTo;

  @DefaultValue("daysSinceLastAction")
  @QueryParam("orderBy")
  private String orderBy = "daysSinceLastAction";

  @DefaultValue("DESC")
  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC")
  private String sortOrder = "DESC";

  @DefaultValue("0")
  @QueryParam("offset")
  private Integer offset = 0;

  @DefaultValue("50")
  @QueryParam("limit")
  @Parameter(description = "Page size (1-200)")
  private Integer limit = 50;
}
