/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.QueryParam;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** What the user declares when opening a credit file (WEB-1841). Everything is optional. */
@Getter
@Setter
@NoArgsConstructor
public class CreditFileConsultationRequest {

  @QueryParam("consultationCategory")
  @Parameter(description = "CNBV, INTERNAL_AUDIT or AUTHORIZED_PERSONNEL")
  private String consultationCategory;

  @QueryParam("consultationReason")
  @Parameter(description = "Why the file is opened (at most 250 characters, no personal data)")
  private String consultationReason;

  @QueryParam("requestReference")
  @Parameter(description = "The request this consultation answers (at most 100); required for CNBV")
  private String requestReference;
}
