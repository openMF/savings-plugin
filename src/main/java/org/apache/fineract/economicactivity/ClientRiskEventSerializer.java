/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import org.apache.avro.generic.GenericContainer;
import org.apache.fineract.avro.generator.ByteBufferSerializable;
import org.apache.fineract.avro.generic.v1.CommandProcessingResultV1;
import org.apache.fineract.infrastructure.event.business.domain.BusinessEvent;
import org.apache.fineract.infrastructure.event.external.service.serialization.serializer.BusinessEventSerializer;
import org.springframework.stereotype.Component;

@Component
class ClientRiskEventSerializer implements BusinessEventSerializer {
  @Override
  public <T> boolean canSerialize(BusinessEvent<T> event) {
    return event instanceof ClientRiskLevelChangedBusinessEvent;
  }

  @Override
  public Class<? extends GenericContainer> getSupportedSchema() {
    return CommandProcessingResultV1.class;
  }

  @Override
  public <T> ByteBufferSerializable toAvroDTO(BusinessEvent<T> event) {
    var change = ((ClientRiskLevelChangedBusinessEvent) event).get();
    return CommandProcessingResultV1.newBuilder()
        .setOfficeId(change.officeId())
        .setClientId(change.clientId())
        .setResourceId(change.clientId())
        .setSubResourceId(change.historyId())
        .setResourceIdentifier(transition(change))
        .build();
  }

  private static String transition(ClientRiskLevelChangedBusinessEvent.Change change) {
    return (change.previousRisk() == null ? "UNKNOWN" : change.previousRisk().name())
        + ":"
        + (change.overallRisk() == null ? "UNKNOWN" : change.overallRisk().name());
  }
}
