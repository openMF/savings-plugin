/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;

/** Page and order of a list. */
public class TreasuryPageQuery {
  @QueryParam("offset")
  @DefaultValue("0")
  int offset;

  @QueryParam("limit")
  @DefaultValue("50")
  @Parameter(description = "1 to 200")
  int limit;

  @QueryParam("orderBy")
  @Parameter(description = "A field of the list; the newest first when omitted")
  String orderBy;

  @QueryParam("sortOrder")
  @Parameter(description = "ASC or DESC (default)")
  String sortOrder;

  Window toWindow() {
    return new Window(offset, limit, TreasuryApi.text(orderBy), TreasuryApi.text(sortOrder));
  }
}
