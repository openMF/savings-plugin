/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditFileConsultationRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;

public interface CreditOriginationBoardReadPlatformService {

  CreditOriginationBoardData retrieve(Long creditApplicationId);

  /**
   * The board of a Twenty CRM credit prospect by its Application ID. A prospect already written
   * back with a Fineract loan returns that loan's board; one without a loan is built from the CRM
   * projection alone and must be visible in the user's office hierarchy.
   */
  CreditOriginationBoardData retrieveProspect(String applicationId);

  /**
   * The file index of the Opportunity of one credit application, never of its client. Every
   * successful query is logged, and fails when it cannot be. Needs READ_CREDIT_APPLICATION_FILE.
   * consultation is what the user declared when opening the file, or null.
   */
  CreditOriginationFileIndexData retrieveFileIndex(
      Long creditApplicationId, CreditFileConsultationRequest consultation);

  /** As {@link #retrieveFileIndex}, for a prospect; the log does not need a Fineract client. */
  CreditOriginationFileIndexData retrieveProspectFileIndex(
      String applicationId, CreditFileConsultationRequest consultation);
}
