/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import org.apache.avro.generic.GenericContainer;
import org.apache.fineract.avro.generator.ByteBufferSerializable;
import org.apache.fineract.avro.generic.v1.CommandProcessingResultV1;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.event.business.domain.BusinessEvent;
import org.apache.fineract.infrastructure.event.external.service.serialization.serializer.BusinessEventSerializer;
import org.springframework.stereotype.Component;

/**
 * Serializes legal figure events with Fineract's generic command result schema. Only identifier
 * fields are set; changes are never copied, so no identity value can reach the event stream.
 */
@Component
class LegalFigureBusinessEventSerializer implements BusinessEventSerializer {

  @Override
  public <T> boolean canSerialize(BusinessEvent<T> event) {
    return event instanceof LegalFigureBusinessEvents.LegalFigureBusinessEvent;
  }

  @Override
  public Class<? extends GenericContainer> getSupportedSchema() {
    return CommandProcessingResultV1.class;
  }

  @Override
  public <T> ByteBufferSerializable toAvroDTO(BusinessEvent<T> rawEvent) {
    CommandProcessingResult result =
        ((LegalFigureBusinessEvents.LegalFigureBusinessEvent) rawEvent).get();
    return CommandProcessingResultV1.newBuilder()
        .setOfficeId(result.getOfficeId())
        .setClientId(result.getClientId())
        .setResourceId(result.getResourceId())
        .setSubResourceId(result.getSubResourceId())
        .setResourceIdentifier(result.getResourceIdentifier())
        .build();
  }
}
