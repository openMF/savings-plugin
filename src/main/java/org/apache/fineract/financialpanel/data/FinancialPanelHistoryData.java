/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.util.List;

/**
 * Every recorded transition of one task across the customer lifecycle, oldest first: prospect
 * registration events, origination stage and score-component events, Fineract lifecycle dates,
 * collection actions from the Mifos X audit log, delinquency classification changes and the
 * verified Twenty CRM timeline. complete is false when any source is partial, unavailable or not
 * authorized; completeness names each gap.
 */
public record FinancialPanelHistoryData(
    String taskKey,
    String applicationId,
    FinancialPanelTaskData.References references,
    String customerName,
    List<FinancialPanelTransitionData> transitions,
    boolean complete,
    List<FinancialPanelCompletenessData> completeness,
    List<FinancialPanelSourceData> sources) {}
