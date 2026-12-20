/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.util.List;

/**
 * Read model for the nine-phase credit-origination board. The responsible staff member is the
 * Fineract loan officer assigned to the application, when one is assigned. Since v1.3 a board can
 * also describe a Twenty CRM prospect that has no Fineract loan yet: creditApplicationId and loanId
 * are then null and applicationId (the CRM Opportunity Application ID, never a loan ID) identifies
 * it. responsibleParty is the CRM responsible officer when Fineract has no loan officer.
 */
public record CreditOriginationBoardData(
    Long creditApplicationId,
    Long clientId,
    Long loanId,
    Long prospectId,
    String currentStage,
    List<CreditOriginationStageData> stages,
    Long officeId,
    Long productId,
    Long responsibleStaffId,
    String responsibleStaffName,
    CreditOriginationAgingData currentStageAging,
    String applicationId,
    String customerName,
    String customerProfile,
    String responsibleParty,
    CreditParametricScoreData parametricScore,
    List<CreditOriginationDecisionData> humanDecisions,
    CreditOriginationSyncData crmSync) {}
