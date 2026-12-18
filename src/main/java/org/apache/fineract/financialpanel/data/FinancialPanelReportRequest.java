/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.QueryParam;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Query parameters of the time-and-motion report. */
@Getter
@Setter
@NoArgsConstructor
public class FinancialPanelReportRequest {

  @QueryParam("fromDate")
  @Parameter(description = "yyyy-MM-dd, first UTC event date; default the business month start")
  private String fromDate;

  @QueryParam("toDate")
  @Parameter(description = "yyyy-MM-dd, last UTC event date; default the business date")
  private String toDate;

  @QueryParam("section")
  @Parameter(description = "PROSPECTS, CREDITS or COLLECTIONS; default every authorized section")
  private String section;

  @QueryParam("officeId")
  @Parameter(description = "Branch; must be inside the authenticated user's office hierarchy")
  private Long officeId;
}
