/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;

public interface CreditOriginationBoardReadPlatformService {

  CreditOriginationBoardData retrieve(Long creditApplicationId);

  /**
   * The board of a Twenty CRM credit prospect by its Application ID. A prospect already written
   * back with a Fineract loan returns that loan's board; one without a loan is built from the CRM
   * projection alone and must be visible in the user's office hierarchy.
   */
  CreditOriginationBoardData retrieveProspect(String applicationId);
}
