/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.fineract.avro.generic.v1.CommandProcessingResultV1;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.event.business.domain.AbstractBusinessEvent;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureCreatedBusinessEvent;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureRemovedBusinessEvent;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureUpdatedBusinessEvent;
import org.junit.jupiter.api.Test;

class LegalFigureBusinessEventSerializerTest {
  private final LegalFigureBusinessEventSerializer serializer =
      new LegalFigureBusinessEventSerializer();

  @Test
  void eventsCarryIdentifiersOnly() {
    var payload = LegalFigureBusinessEvents.payload(1L, 42L, 7L, 99L, 3L);
    var created = new LegalFigureCreatedBusinessEvent(payload);
    assertThat(created.getType()).isEqualTo("LegalFigureCreatedBusinessEvent");
    assertThat(new LegalFigureUpdatedBusinessEvent(payload).getType())
        .isEqualTo("LegalFigureUpdatedBusinessEvent");
    assertThat(new LegalFigureRemovedBusinessEvent(payload).getType())
        .isEqualTo("LegalFigureRemovedBusinessEvent");
    assertThat(created.getCategory()).isEqualTo("LegalFigure");
    assertThat(created.getAggregateRootId()).isEqualTo(7L);
    assertThat(payload.getChanges()).isNullOrEmpty();

    assertThat(serializer.canSerialize(created)).isTrue();
    assertThat(serializer.getSupportedSchema()).isEqualTo(CommandProcessingResultV1.class);
    var avro = (CommandProcessingResultV1) serializer.toAvroDTO(created);
    assertThat(avro.getOfficeId()).isEqualTo(1L);
    assertThat(avro.getClientId()).isEqualTo(42L);
    assertThat(avro.getResourceId()).isEqualTo(7L);
    assertThat(avro.getSubResourceId()).isEqualTo(99L);
    assertThat(avro.getResourceIdentifier()).isEqualTo("3");
    assertThat(avro.getCommandId()).isNull();
    assertThat(avro.getLoanId()).isNull();
    assertThat(avro.getSavingsId()).isNull();
  }

  @Test
  void leavesOtherEventsToTheirOwnSerializers() {
    var other =
        new AbstractBusinessEvent<CommandProcessingResult>(
            LegalFigureBusinessEvents.payload(1L, 2L, 3L, 4L, 5L)) {
          @Override
          public String getType() {
            return "OtherBusinessEvent";
          }

          @Override
          public String getCategory() {
            return "Other";
          }

          @Override
          public Long getAggregateRootId() {
            return 3L;
          }
        };
    assertThat(serializer.canSerialize(other)).isFalse();
  }
}
