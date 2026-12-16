/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.apache.fineract.economicactivity.EconomicActivityRepository.iso;
import static org.apache.fineract.economicactivity.EconomicActivityRepository.now;
import static org.apache.fineract.economicactivity.EconomicActivityViews.CongruenceStatus.INCOMPATIBLE;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.IndustryCatalogReadService;
import org.apache.fineract.classification.OccupationCatalogReadService;
import org.apache.fineract.commands.service.CommandSourceService;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class EconomicActivityService {
  static final String ENTITY = "CLIENTECONOMICACTIVITY";
  static final String CONGRUENCE = "ECONOMICACTIVITY_CONGRUENCE";
  static final String UPDATE = "UPDATE_" + ENTITY;
  static final String ACKNOWLEDGE = "ACKNOWLEDGE_" + CONGRUENCE;

  private final EconomicActivityRepository repository;
  private final PlatformSecurityContext security;
  private final CommandSourceService commandSources;
  private final ConfigurationDomainService configuration;
  private final EconomicActivityCatalog catalogs;
  private final IndustryCatalogReadService industries;
  private final OccupationCatalogReadService occupations;
  private final TransactionalProfileSource transactionProfile;
  private final ClientRiskService risk;

  @Transactional(readOnly = true)
  public EconomicActivityViews.EconomicActivity read(long id, AppUser user) {
    var client = repository.client(id, user, false);
    var activity = repository.activity(id);
    var summary = transactionProfile.summary(client, user);
    var pair = catalogs.existing(activity);
    var congruence =
        catalogs.congruence(pair, activity == null ? null : activity.acknowledgement());
    if (activity == null) {
      return new EconomicActivityViews.EconomicActivity(
          id,
          0,
          null,
          null,
          null,
          null,
          null,
          null,
          congruence,
          summary.monthlyIncome(),
          summary.sourceOfFunds(),
          null,
          null,
          null,
          null);
    }
    return new EconomicActivityViews.EconomicActivity(
        id,
        activity.version(),
        pair.occupation(),
        pair.industry(),
        activity.employer(),
        activity.seniority(),
        activity.phone(),
        activity.dependents(),
        congruence,
        summary.monthlyIncome(),
        summary.sourceOfFunds(),
        activity.modifiedBy(),
        activity.modifiedByUsername(),
        iso(activity.modifiedOn()),
        risk.current(id));
  }

  @Transactional(readOnly = true)
  public EconomicActivityViews.Template template(long id, AppUser user) {
    var client = repository.client(id, user, false);
    var industry = industries.metadata();
    var occupation = occupations.metadata();
    return new EconomicActivityViews.Template(
        repository.seniority(),
        industry,
        occupation,
        repository.blocking(),
        repository.policy(),
        new EconomicActivityViews.Permissions(
            true,
            !user.hasNotPermissionForAnyOf(UPDATE),
            !user.hasNotPermissionForAnyOf(ACKNOWLEDGE)),
        new EconomicActivityViews.Capabilities(
            client.eligible(),
            industry.activeEntries() > 0 && occupation.activeEntries() > 0,
            transactionProfile.configured(client.legalForm()),
            true,
            true,
            !user.isCheckerSuperUser() && configuration.isMakerCheckerEnabledForTask(UPDATE),
            !user.isCheckerSuperUser() && configuration.isMakerCheckerEnabledForTask(ACKNOWLEDGE)));
  }

  @Transactional(readOnly = true)
  public EconomicActivityViews.RiskResult risk(
      long id, boolean preview, Long occupation, String code, AppUser user) {
    var client = repository.client(id, user, false);
    var activity = repository.activity(id);
    long version = version(activity);
    if (!preview) {
      if (occupation != null || code != null) {
        throw EconomicActivityErrors.invalid(
            "preview", "preview.required", "Use preview=true for a proposed selection.");
      }
      return new EconomicActivityViews.RiskResult(
          id,
          false,
          version,
          risk.current(id),
          catalogs.congruence(
              catalogs.existing(activity), activity == null ? null : activity.acknowledgement()));
    }
    if (occupation == null || occupation <= 0) {
      throw EconomicActivityErrors.invalid(
          "occupationId", "occupation.invalid", "Select an active occupation.");
    }
    var pair = catalogs.proposed(occupation, code);
    return new EconomicActivityViews.RiskResult(
        id,
        true,
        version,
        risk.preview(client, pair),
        catalogs.congruence(pair, acknowledgement(id, activity, occupation, pair.industry().id())));
  }

  @Transactional
  public CommandProcessingResult update(JsonCommand command) {
    var update = EconomicActivityInput.update(command.json());
    var user = security.authenticatedUser();
    var client = writable(command.getClientId(), user);
    var previous = repository.activity(client.id());
    checkVersion(previous, update.expectedVersion());
    catalogs.lockForWrite();
    var pair = catalogs.proposed(update.occupationId(), update.industryClassCode());
    long classId = pair.industry().id();
    if (update.seniorityId() != null
        && repository.seniority().stream()
            .noneMatch(option -> option.id() == update.seniorityId())) {
      throw EconomicActivityErrors.invalid(
          "seniorityId", "seniority.invalid", "Select an active EMPLOYMENT_SENIORITY value.");
    }
    var ack = acknowledgement(client.id(), previous, update.occupationId(), classId);
    var congruence = catalogs.congruence(pair, ack);
    if (congruence.status() == INCOMPATIBLE
        && !congruence.acknowledged()
        && repository.blocking()) {
      throw EconomicActivityErrors.blocked();
    }
    if (unchanged(previous, update, classId)) {
      return result(
          command, client, version(previous), null, risk.current(client.id()), congruence);
    }

    repository.save(client.id(), classId, update, ack, user.getId(), now());
    repository.recordSave(client.officeId(), classId);
    var profile =
        risk.recalculate(client, pair, user.getId(), ClientRiskService.Source.ECONOMIC_ACTIVITY);
    return result(command, client, update.expectedVersion() + 1, null, profile, congruence);
  }

  @Transactional
  public CommandProcessingResult confirm(JsonCommand command) {
    var request = EconomicActivityInput.confirm(command.json());
    var user = security.authenticatedUser();
    var client = writable(command.getClientId(), user);
    var activity = repository.activity(client.id());
    checkVersion(activity, request.expectedVersion());
    catalogs.lockForWrite();
    var pair = catalogs.proposed(request.occupationId(), request.industryClassCode());
    long classId = pair.industry().id();
    boolean proposed = !samePair(activity, request.occupationId(), classId);
    var existing = acknowledgement(client.id(), activity, request.occupationId(), classId);
    var congruence = catalogs.congruence(pair, existing);
    if (existing != null || congruence.status() != INCOMPATIBLE) {
      return result(command, client, request.expectedVersion(), proposed, null, congruence);
    }

    long acknowledger =
        command.commandId() == null
            ? user.getId()
            : commandSources.getCommandSource(command.commandId()).getMaker().getId();
    Timestamp now = now();
    var ack =
        new EconomicActivityRepository.Acknowledged(
            acknowledger, now, request.occupationId(), classId);
    long version = request.expectedVersion();
    if (proposed) {
      repository.saveProposal(client.id(), version, ack);
    } else {
      version++;
      repository.confirmCurrent(client.id(), version, ack, user.getId());
    }
    return result(command, client, version, proposed, null, catalogs.congruence(pair, ack));
  }

  private EconomicActivityRepository.Client writable(long id, AppUser user) {
    var client = repository.client(id, user, true);
    if (!client.eligible()) {
      throw EconomicActivityErrors.invalid(
          "clientId",
          "client.ineligible",
          "The client must be active or pending with a supported legal form.");
    }
    return client;
  }

  private EconomicActivityRepository.Acknowledged acknowledgement(
      long client, EconomicActivityRepository.Activity activity, long occupation, long industry) {
    if (samePair(activity, occupation, industry)) {
      return activity.acknowledgement();
    }
    return repository.proposed(client, version(activity), occupation, industry);
  }

  private static boolean samePair(
      EconomicActivityRepository.Activity activity, long occupation, long industry) {
    return activity != null
        && activity.occupation() == occupation
        && activity.industryClass() == industry;
  }

  private static boolean unchanged(
      EconomicActivityRepository.Activity previous,
      EconomicActivityViews.Update update,
      long classId) {
    return samePair(previous, update.occupationId(), classId)
        && Objects.equals(previous.employer(), update.employerName())
        && Objects.equals(previous.seniority(), update.seniorityId())
        && Objects.equals(previous.phone(), update.workPhone())
        && Objects.equals(previous.dependents(), update.economicDependents());
  }

  static long version(EconomicActivityRepository.Activity activity) {
    return activity == null ? 0 : activity.version();
  }

  private static void checkVersion(EconomicActivityRepository.Activity activity, long expected) {
    if (version(activity) != expected) {
      throw EconomicActivityErrors.stale();
    }
  }

  private static CommandProcessingResult result(
      JsonCommand command,
      EconomicActivityRepository.Client client,
      long version,
      Boolean proposed,
      EconomicActivityViews.RiskProfile risk,
      EconomicActivityViews.Congruence congruence) {
    var changes = new LinkedHashMap<String, Object>();
    changes.put("version", version);
    if (proposed != null) {
      changes.put("proposed", proposed);
    }
    if (risk != null) {
      changes.put("riskProfile", risk);
    }
    changes.put("congruence", congruence);
    return new CommandProcessingResultBuilder()
        .withCommandId(command.commandId())
        .withOfficeId(client.officeId())
        .withClientId(client.id())
        .withEntityId(client.id())
        .with(changes)
        .build();
  }
}
