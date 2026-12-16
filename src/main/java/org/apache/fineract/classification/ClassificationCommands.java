/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.springframework.stereotype.Component;

/** Native command handlers; they run when submitted or, under maker-checker, when approved. */
final class ClassificationCommands {
  private ClassificationCommands() {}

  @Component
  @CommandType(entity = ClassificationRiskService.INDUSTRY_CLASS_RISK, action = "UPDATE")
  @RequiredArgsConstructor
  static class UpdateIndustryClassRisk implements NewCommandSourceHandler {
    private final ClassificationRiskService service;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.updateRisk(Family.INDUSTRY, command.entityId(), command.json());
    }
  }

  @Component
  @CommandType(entity = ClassificationRiskService.OCCUPATION_RISK, action = "UPDATE")
  @RequiredArgsConstructor
  static class UpdateOccupationRisk implements NewCommandSourceHandler {
    private final ClassificationRiskService service;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.updateRisk(Family.OCCUPATION, command.entityId(), command.json());
    }
  }

  @Component
  @CommandType(entity = ClassificationRiskService.OCCUPATION_INDUSTRY_RULE, action = "UPDATE")
  @RequiredArgsConstructor
  static class ReplaceOccupationIndustryRules implements NewCommandSourceHandler {
    private final ClassificationRiskService service;

    @Override
    public CommandProcessingResult processCommand(JsonCommand command) {
      return service.replaceRules(command.json());
    }
  }
}
