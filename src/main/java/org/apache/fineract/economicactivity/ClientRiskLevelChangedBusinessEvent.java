/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import org.apache.fineract.classification.RiskLevel;
import org.apache.fineract.infrastructure.event.business.domain.AbstractBusinessEvent;

public class ClientRiskLevelChangedBusinessEvent
    extends AbstractBusinessEvent<ClientRiskLevelChangedBusinessEvent.Change> {
  public record Change(
      long clientId,
      long officeId,
      long historyId,
      RiskLevel previousRisk,
      RiskLevel overallRisk) {}

  public ClientRiskLevelChangedBusinessEvent(Change change) {
    super(change);
  }

  @Override
  public String getCategory() {
    return "Client";
  }

  @Override
  public Long getAggregateRootId() {
    return get().clientId();
  }

  @Override
  public String getType() {
    return "ClientRiskLevelChangedBusinessEvent";
  }
}
