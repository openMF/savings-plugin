/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import org.apache.fineract.financialpanel.data.FinancialPanelHistoryData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;

/** Read-only WEB-1671 financial panel: it never moves a stage, assigns or escalates. */
public interface FinancialPanelReadPlatformService {

  FinancialPanelSummaryData summary(Long officeId);

  FinancialPanelTasksData tasks(FinancialPanelTasksRequest request);

  FinancialPanelHistoryData history(String taskKey);

  FinancialPanelReportData timeAndMotionReport(FinancialPanelReportRequest request);
}
