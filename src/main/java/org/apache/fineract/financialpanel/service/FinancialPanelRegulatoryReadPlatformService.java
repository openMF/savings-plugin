/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData;

/**
 * Read-only regulatory view of the credit files (WEB-1841). It opens no file index, so none of its
 * reads is a consultation of a file and none is logged as one.
 */
public interface FinancialPanelRegulatoryReadPlatformService {

  FinancialPanelRegulatorySummaryData summary(Long officeId, String quarter);

  FinancialPanelRegulatoryFilesData files(FinancialPanelRegulatoryFilesRequest request);

  /** One file by LOAN-{loanId} or CRM-{applicationId}. */
  CreditRegulatoryFileData file(String fileKey);
}
