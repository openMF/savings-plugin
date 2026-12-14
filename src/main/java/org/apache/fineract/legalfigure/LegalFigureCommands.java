/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.legalfigure.LegalFigureWriteService.Operation;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

final class LegalFigureCommands {
  static final String FIGURE = "LEGALFIGURE";
  static final String CAPITAL = "LEGALFIGURECAPITAL";
  static final String ENABLED = "fineract.module.legal-figures.enabled";

  private LegalFigureCommands() {}

  @Component
  @CommandType(entity = FIGURE, action = "CREATE")
  @ConditionalOnProperty(name = ENABLED, havingValue = "true")
  @RequiredArgsConstructor
  static class Create implements NewCommandSourceHandler {
    private final LegalFigureWriteService service;
    private final LegalFigureCommandPayload payload;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.execute(
          Operation.CREATE, command.getClientId(), null, payload.open(command, "CREATE", FIGURE));
    }
  }

  @Component
  @CommandType(entity = FIGURE, action = "UPDATE")
  @ConditionalOnProperty(name = ENABLED, havingValue = "true")
  @RequiredArgsConstructor
  static class Update implements NewCommandSourceHandler {
    private final LegalFigureWriteService service;
    private final LegalFigureCommandPayload payload;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.execute(
          Operation.UPDATE,
          command.getClientId(),
          command.entityId(),
          payload.open(command, "UPDATE", FIGURE));
    }
  }

  @Component
  @CommandType(entity = FIGURE, action = "DELETE")
  @ConditionalOnProperty(name = ENABLED, havingValue = "true")
  @RequiredArgsConstructor
  static class Remove implements NewCommandSourceHandler {
    private final LegalFigureWriteService service;
    private final LegalFigureCommandPayload payload;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.execute(
          Operation.REMOVE,
          command.getClientId(),
          command.entityId(),
          payload.open(command, "DELETE", FIGURE));
    }
  }

  @Component
  @CommandType(entity = CAPITAL, action = "UPDATE")
  @ConditionalOnProperty(name = ENABLED, havingValue = "true")
  @RequiredArgsConstructor
  static class SetCapital implements NewCommandSourceHandler {
    private final LegalFigureWriteService service;
    private final LegalFigureCommandPayload payload;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.execute(
          Operation.CAPITAL, command.getClientId(), null, payload.open(command, "UPDATE", CAPITAL));
    }
  }
}
