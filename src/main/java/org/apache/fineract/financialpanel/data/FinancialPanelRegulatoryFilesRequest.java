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

/** Query parameters of the credit file list (WEB-1841). */
@Getter
@Setter
@NoArgsConstructor
public class FinancialPanelRegulatoryFilesRequest {

  @QueryParam("q")
  @Parameter(
      description =
          "Application ID or customer name fragment, or an exact loan account number or loan ID")
  private String q;

  @QueryParam("officeId")
  @Parameter(description = "Branch; must be inside the authenticated user's office hierarchy")
  private Long officeId;

  @QueryParam("quarter")
  @Parameter(
      description =
          "Regulatory reporting period such as 2028-Q1: files whose credit was issued, renewed or"
              + " restructured in it")
  private String quarter;

  @QueryParam("creditStatus")
  @Parameter(
      description =
          "IN_ORIGINATION, WON, ACTIVE, SETTLED, OVERPAID, WRITTEN_OFF, RESCHEDULED or NOT_GRANTED")
  private String creditStatus;

  @QueryParam("completeness")
  @Parameter(description = "COMPLETE, MISSING_ITEMS or UNKNOWN")
  private String completeness;

  @QueryParam("certification")
  @Parameter(description = "CERTIFIED, MISSING, NOT_APPLICABLE or UNKNOWN")
  private String certification;

  @QueryParam("retentionStatus")
  @Parameter(description = "NOT_STARTED, ACTIVE, PERIOD_ENDED or UNKNOWN")
  private String retentionStatus;

  @QueryParam("legalHold")
  @Parameter(description = "YES, NO or UNKNOWN")
  private String legalHold;

  @QueryParam("c0441")
  @Parameter(description = "APPLICABLE, COMPLETE, INCOMPLETE, NOT_APPLICABLE or UNKNOWN")
  private String c0441;

  @DefaultValue("retainUntil")
  @QueryParam("orderBy")
  @Parameter(description = "retainUntil, terminatedOn, customerName or applicationId")
  private String orderBy = "retainUntil";

  @DefaultValue("ASC")
  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC; a file without the value always sorts last")
  private String sortOrder = "ASC";

  @DefaultValue("0")
  @QueryParam("offset")
  private Integer offset = 0;

  @DefaultValue("25")
  @QueryParam("limit")
  @Parameter(description = "Page size (1-200)")
  private Integer limit = 25;
}
