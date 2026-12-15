/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.*;
import static org.apache.fineract.legalfigure.LegalFigureErrors.conflict;
import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureCreatedBusinessEvent;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureRemovedBusinessEvent;
import org.apache.fineract.legalfigure.LegalFigureBusinessEvents.LegalFigureUpdatedBusinessEvent;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
class LegalFigureWriteService {
  private final LegalFigureRepository repository;
  private final LegalFigureCatalogs catalogs;
  private final LegalFigureAccess access;
  private final PlatformSecurityContext security;
  private final BusinessEventNotifierService events;

  enum Operation {
    CREATE,
    UPDATE,
    REMOVE,
    CAPITAL
  }

  public CommandProcessingResult execute(
      Operation operation, long companyId, Long figureId, LegalFigureInput input) {
    AppUser user = security.authenticatedUser();
    try {
      var company = access.lockCompany(companyId, user);
      return switch (operation) {
        case CREATE, UPDATE -> save(company, figureId, input, user, null);
        case REMOVE -> remove(company, figureId, input, user);
        case CAPITAL -> setCapital(company, input, user);
      };
    } catch (TransientDataAccessException | RecoverableDataAccessException ex) {
      throw ex;
    } catch (DataAccessException ex) {
      // Constraint details and failed row values may contain KYC data.
      throw new IllegalStateException("Could not persist the legal figure command.");
    }
  }

  /**
   * Creates a figure from legacy records with the same validation, locking, history and event as
   * the create command. {@code provenance} is stored in the creation history entry.
   */
  CommandProcessingResult migrate(
      long companyId, LegalFigureInput input, Map<String, Object> provenance) {
    AppUser user = security.authenticatedUser();
    try {
      return save(access.lockCompany(companyId, user), null, input, user, provenance);
    } catch (TransientDataAccessException | RecoverableDataAccessException ex) {
      throw ex;
    } catch (DataAccessException ex) {
      throw new IllegalStateException("Could not persist the legal figure command.");
    }
  }

  private CommandProcessingResult save(
      LegalFigureAccess.Company company,
      Long figureId,
      LegalFigureInput input,
      AppUser user,
      Map<String, Object> provenance) {
    long companyId = company.id();
    Long total = company.totalShares();
    var existing = figureId == null ? null : repository.figure(companyId, figureId);
    LocalDate today = DateUtils.getBusinessLocalDate();
    Write write =
        input.write(
            existing != null,
            today,
            existing == null ? null : existing.details().powerOfAttorney());
    if (existing != null) {
      requireVersion(write.version(), existing.version());
    }
    Details submitted = write.details();
    var references = catalogs.validate(submitted, today);
    access.verifyLinkedIdentity(submitted.identity(), companyId, user);

    long excluding = figureId == null ? 0 : figureId;
    Long duplicate = repository.duplicateRfc(companyId, submitted.identity().rfc(), excluding);
    if (duplicate != null) {
      throw conflict(
          "duplicate.rfc",
          "An active legal figure already uses this RFC.",
          visibleHolder(user, duplicate));
    }
    if (references.boardPresident()) {
      Long president = repository.boardPresident(companyId, excluding);
      if (president != null) {
        throw conflict(
            "board.president.exists",
            "The company already has an active board president.",
            visibleHolder(user, president));
      }
    }
    Details details = ownership(companyId, excluding, total, submitted);
    long version = existing == null ? 0 : existing.version();
    if (existing == null || !existing.details().equals(details)) {
      Timestamp now = auditTime();
      long id =
          repository.save(
              companyId,
              existing,
              details,
              references.location(),
              user.getId(),
              user.getUsername(),
              now,
              today);
      var changes =
          existing == null ? snapshot("after", details) : changes(existing.details(), details);
      if (provenance != null) {
        changes.add(LegalFigureHistory.MIGRATION, LegalFigureInput.JSON.toJsonTree(provenance));
      }
      long historyId =
          repository.history(
              id, existing == null ? Action.CREATED : Action.UPDATED, changes, user.getId(), now);
      figureId = id;
      if (existing != null) {
        version++;
      }
      var event =
          LegalFigureBusinessEvents.payload(company.officeId(), companyId, id, historyId, version);
      // Fineract stores external events when the command transaction commits; a rollback or a
      // pending maker-checker command never reaches this service, so it publishes nothing.
      events.notifyPostBusinessEvent(
          existing == null
              ? new LegalFigureCreatedBusinessEvent(event)
              : new LegalFigureUpdatedBusinessEvent(event));
    }
    Map<String, Object> result = new HashMap<>();
    result.put("version", version);
    if (details.shareholding() != null) {
      long shares = details.shareholding().shares();
      result.put("ownershipPercentage", displayPercentage(shares, total));
      result.put("availableShares", total - repository.assignedShares(companyId, 0));
    }
    if (references.identificationExpiry() == Expiry.EXPIRING) {
      result.put(
          "warnings",
          List.of(
              Map.of(
                  "code",
                  "warning.msg.legal.figure.identification.expiring",
                  "days",
                  ChronoUnit.DAYS.between(today, details.identification().expiryDate()))));
    }
    return result(company, figureId, result);
  }

  private CommandProcessingResult remove(
      LegalFigureAccess.Company company, long figureId, LegalFigureInput input, AppUser user) {
    long companyId = company.id();
    Long total = company.totalShares();
    var existing = repository.figure(companyId, figureId);
    Removal removal = input.removal();
    requireVersion(removal.version(), existing.version());
    catalogs.validateRemoval(removal);
    Details details = existing.details();
    var roles = details.roles();
    int representatives =
        roles.contains(Role.LEGAL_REPRESENTATIVE)
            ? repository.roleCount(companyId, Role.LEGAL_REPRESENTATIVE, true)
            : 0;
    var calculated =
        removalImpact(
            roles,
            details.shareholding(),
            total,
            repository.roleCount(companyId, Role.BENEFICIAL_OWNER, true),
            representatives);
    if (calculated.lastRepresentative() && !removal.confirmLastRepresentative()) {
      throw conflict(
          "last.representative.confirmation.required",
          "Confirm removal of the company's last active legal representative.",
          Map.of("lastRepresentative", true));
    }
    Map<String, Object> impact = calculated.changes(existing.version() + 1);
    Timestamp now = auditTime();
    repository.remove(figureId, removal, user.getId(), now);
    JsonObject history = snapshot("before", details);
    history.addProperty("status", "REMOVED");
    history.addProperty("reasonId", removal.reasonId());
    history.addProperty("note", removal.note());
    history.add("impact", LegalFigureInput.JSON.toJsonTree(impact));
    long historyId = repository.history(figureId, Action.REMOVED, history, user.getId(), now);
    events.notifyPostBusinessEvent(
        new LegalFigureRemovedBusinessEvent(
            LegalFigureBusinessEvents.payload(
                company.officeId(), companyId, figureId, historyId, existing.version() + 1)));
    return result(company, figureId, impact);
  }

  private CommandProcessingResult setCapital(
      LegalFigureAccess.Company company, LegalFigureInput input, AppUser user) {
    long companyId = company.id();
    Long previous = company.totalShares();
    Capital capital = input.capital();
    if (!Objects.equals(previous, capital.expectedTotalShares())) {
      throw conflict("capital.stale", "Reload the company capital before making changes.");
    }
    long newTotal = capital.totalShares();
    if (!Objects.equals(previous, newTotal)) {
      long assigned = repository.assignedShares(companyId, 0);
      if (newTotal < assigned) {
        throw conflict(
            "capital.below.assigned",
            "Company capital cannot be less than already allocated shares.",
            Map.of("assignedShares", assigned));
      }
      reconcileCapitalCriteria(company, previous, newTotal, user);
      repository.setCapital(companyId, newTotal);
    }
    return result(
        company,
        companyId,
        Map.of(
            "totalShares",
            newTotal,
            "availableShares",
            newTotal - repository.assignedShares(companyId, 0)));
  }

  private Details ownership(long companyId, long excluding, Long total, Details details) {
    Shareholding share = details.shareholding();
    boolean atThreshold = false;
    if (share != null) {
      if (total == null) {
        throw conflict(
            "shares.capital.unavailable",
            "Record the company's total shares before adding a shareholder.");
      }
      long available = total - repository.assignedShares(companyId, excluding);
      if (share.shares() > available) {
        throw conflict(
            "shares.exceed.capital",
            "The requested shares exceed available company capital.",
            Map.of("available", available));
      }
      catalogs.validateShareholding(share);
      atThreshold = meetsCapitalThreshold(share.shares(), total);
    }
    Set<Criterion> effective = EnumSet.noneOf(Criterion.class);
    if (details.roles().contains(Role.BENEFICIAL_OWNER)) {
      effective.addAll(details.controlCriteria());
      effective.remove(Criterion.CAPITAL_25);
      if (atThreshold) {
        effective.add(Criterion.CAPITAL_25);
      }
      if (effective.isEmpty()) {
        throw invalid(
            "controlCriteria",
            "control.criteria.required",
            "Select at least one valid control criterion.");
      }
    }
    return new Details(
        details.identity(),
        details.roles(),
        share,
        effective,
        details.powerOfAttorney(),
        details.position(),
        details.identification(),
        details.address());
  }

  private void reconcileCapitalCriteria(
      LegalFigureAccess.Company company, Long oldTotal, long newTotal, AppUser user) {
    long companyId = company.id();
    List<LegalFigureRepository.Ownership> changes = new ArrayList<>();
    for (var holder : repository.beneficialShareholders(companyId)) {
      boolean derived = meetsCapitalThreshold(holder.shares(), newTotal);
      if (holder.criteria().contains(Criterion.CAPITAL_25) == derived) {
        continue;
      }
      if (!derived && holder.criteria().size() == 1) {
        throw conflict(
            "capital.invalidates.beneficial.owner",
            "Update the affected beneficial owner's control criteria before changing company capital.",
            visibleHolder(user, holder.figureId()));
      }
      changes.add(holder);
    }
    if (!changes.isEmpty()) {
      Timestamp now = auditTime();
      for (var holder : changes) {
        boolean derived = meetsCapitalThreshold(holder.shares(), newTotal);
        Set<Criterion> after = EnumSet.noneOf(Criterion.class);
        after.addAll(holder.criteria());
        if (derived) {
          after.add(Criterion.CAPITAL_25);
        } else {
          after.remove(Criterion.CAPITAL_25);
        }
        JsonObject history = new JsonObject();
        history.add(
            "controlCriteria",
            delta(
                LegalFigureInput.JSON.toJsonTree(holder.criteria()),
                LegalFigureInput.JSON.toJsonTree(after)));
        history.add(
            "companyTotalShares",
            delta(
                LegalFigureInput.JSON.toJsonTree(oldTotal),
                LegalFigureInput.JSON.toJsonTree(newTotal)));
        repository.setCapitalCriterion(holder.figureId(), derived, user.getId(), now);
        long historyId =
            repository.history(holder.figureId(), Action.UPDATED, history, user.getId(), now);
        events.notifyPostBusinessEvent(
            new LegalFigureUpdatedBusinessEvent(
                LegalFigureBusinessEvents.payload(
                    company.officeId(),
                    companyId,
                    holder.figureId(),
                    historyId,
                    repository.version(holder.figureId()))));
      }
    }
  }

  private static Map<String, Object> visibleHolder(AppUser user, long figureId) {
    return LegalFigureAccess.mayReadFigures(user) ? Map.of("existingFigureId", figureId) : Map.of();
  }

  private static void requireVersion(long submitted, long current) {
    if (submitted != current) {
      throw conflict("version.stale", "Reload the legal figure before making changes.");
    }
  }

  private static CommandProcessingResult result(
      LegalFigureAccess.Company company, long resourceId, Map<String, Object> changes) {
    return new CommandProcessingResultBuilder()
        .withClientId(company.id())
        .withOfficeId(company.officeId())
        .withEntityId(resourceId)
        .with(changes)
        .build();
  }

  private static Timestamp auditTime() {
    return Timestamp.from(DateUtils.getAuditOffsetDateTime().toInstant());
  }

  private static JsonObject snapshot(String key, Details details) {
    JsonObject history = new JsonObject();
    history.add(key, LegalFigureInput.JSON.toJsonTree(details));
    return history;
  }

  private static JsonObject changes(Details before, Details after) {
    JsonObject changes = new JsonObject();
    compare(
        "",
        LegalFigureInput.JSON.toJsonTree(before),
        LegalFigureInput.JSON.toJsonTree(after),
        changes);
    return changes;
  }

  private static void compare(
      String field, JsonElement before, JsonElement after, JsonObject changes) {
    if (before.equals(after)) {
      return;
    }
    if (before.isJsonObject() && after.isJsonObject()) {
      var fields = new TreeSet<>(before.getAsJsonObject().keySet());
      fields.addAll(after.getAsJsonObject().keySet());
      for (String child : fields) {
        compare(
            field.isEmpty() ? child : field + "." + child,
            before.getAsJsonObject().has(child)
                ? before.getAsJsonObject().get(child)
                : JsonNull.INSTANCE,
            after.getAsJsonObject().has(child)
                ? after.getAsJsonObject().get(child)
                : JsonNull.INSTANCE,
            changes);
      }
    } else {
      changes.add(field, delta(before, after));
    }
  }

  private static JsonObject delta(JsonElement before, JsonElement after) {
    JsonObject change = new JsonObject();
    change.add("before", before);
    change.add("after", after);
    return change;
  }
}
