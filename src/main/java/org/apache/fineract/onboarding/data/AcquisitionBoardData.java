/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.data;

import java.util.List;

/** The v1.2 board, plus the v1.3 journey in dashboard. */
public record AcquisitionBoardData(
    Long clientId,
    Long accountId,
    Long prospectId,
    String currentStage,
    List<AcquisitionStageData> stages,
    AcquisitionDashboardData dashboard) {

  public AcquisitionBoardData withDashboard(final AcquisitionDashboardData newDashboard) {
    return new AcquisitionBoardData(
        clientId, accountId, prospectId, currentStage, stages, newDashboard);
  }
}
