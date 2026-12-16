/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.springframework.stereotype.Component;

final class EconomicActivityCommands {
  private EconomicActivityCommands() {}

  @Component
  @CommandType(entity = EconomicActivityService.ENTITY, action = "UPDATE")
  @RequiredArgsConstructor
  static class Update implements NewCommandSourceHandler {
    private final EconomicActivityService service;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.update(command);
    }
  }

  @Component
  @CommandType(entity = EconomicActivityService.CONGRUENCE, action = "ACKNOWLEDGE")
  @RequiredArgsConstructor
  static class Acknowledge implements NewCommandSourceHandler {
    private final EconomicActivityService service;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.confirm(command);
    }
  }
}
