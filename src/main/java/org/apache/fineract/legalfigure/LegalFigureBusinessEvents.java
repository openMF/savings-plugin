/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.event.business.domain.AbstractBusinessEvent;

/**
 * Business events of committed legal figure changes. The payload holds identifiers only: office,
 * company (clientId), figure (resourceId), the history entry describing the change (subResourceId)
 * and the figure version after the change (resourceIdentifier). Consumers read the change itself
 * from the history API, which applies authorization and redaction. External publication uses
 * Fineract's transactional outbox, so an event exists only if the change commits.
 */
public final class LegalFigureBusinessEvents {
  static final String CATEGORY = "LegalFigure";

  private LegalFigureBusinessEvents() {}

  static CommandProcessingResult payload(
      long officeId, long companyId, long figureId, long historyId, long version) {
    return new CommandProcessingResultBuilder()
        .withOfficeId(officeId)
        .withClientId(companyId)
        .withEntityId(figureId)
        .withSubEntityId(historyId)
        .withResourceIdAsString(Long.toString(version))
        .build();
  }

  /** Common shape of the three legal figure events. */
  public abstract static class LegalFigureBusinessEvent
      extends AbstractBusinessEvent<CommandProcessingResult> {
    LegalFigureBusinessEvent(CommandProcessingResult value) {
      super(value);
    }

    @Override
    public String getCategory() {
      return CATEGORY;
    }

    @Override
    public Long getAggregateRootId() {
      return get().getResourceId();
    }
  }

  public static class LegalFigureCreatedBusinessEvent extends LegalFigureBusinessEvent {
    public LegalFigureCreatedBusinessEvent(CommandProcessingResult value) {
      super(value);
    }

    @Override
    public String getType() {
      return "LegalFigureCreatedBusinessEvent";
    }
  }

  public static class LegalFigureUpdatedBusinessEvent extends LegalFigureBusinessEvent {
    public LegalFigureUpdatedBusinessEvent(CommandProcessingResult value) {
      super(value);
    }

    @Override
    public String getType() {
      return "LegalFigureUpdatedBusinessEvent";
    }
  }

  public static class LegalFigureRemovedBusinessEvent extends LegalFigureBusinessEvent {
    public LegalFigureRemovedBusinessEvent(CommandProcessingResult value) {
      super(value);
    }

    @Override
    public String getType() {
      return "LegalFigureRemovedBusinessEvent";
    }
  }
}
