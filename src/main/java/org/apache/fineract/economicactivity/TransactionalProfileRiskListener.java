/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.dataqueries.data.EntityTables;
import org.apache.fineract.infrastructure.event.business.domain.datatable.DatatableEntryBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class TransactionalProfileRiskListener {
  private final BusinessEventNotifierService events;
  private final TransactionalProfileSource source;
  private final EconomicActivityRepository repository;
  private final ClientRiskService risk;
  private final PlatformSecurityContext security;

  @PostConstruct
  void register() {
    events.addPostBusinessEventListener(DatatableEntryBusinessEvent.class, this::changed);
  }

  private void changed(DatatableEntryBusinessEvent event) {
    var change = event.get();
    if (change.getEntityType() != EntityTables.CLIENT) {
      return;
    }
    var legalForms = source.riskLegalForms(change.getDatatableName());
    if (!legalForms.isEmpty()) {
      var client = repository.client(change.getAppTableId(), null, true);
      if (legalForms.contains(client.legalForm())) {
        risk.recalculate(
            client, security.authenticatedUser().getId(), ClientRiskService.Source.TRANSACTIONAL);
      }
    }
  }
}
