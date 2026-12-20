/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData;

public interface CreditOriginationHistoryReadPlatformService {

  /** History of a Fineract credit application visible in the user's office hierarchy. */
  CreditOriginationHistoryData retrieve(Long creditApplicationId);

  /**
   * History of a Twenty CRM application by its Application ID. A prospect written back with a
   * Fineract loan returns that loan's history; one without a loan must be visible by office.
   */
  CreditOriginationHistoryData retrieveProspect(String applicationId);
}
