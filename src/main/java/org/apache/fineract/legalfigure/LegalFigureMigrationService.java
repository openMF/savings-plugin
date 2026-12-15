/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.conflict;
import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import com.google.gson.JsonParser;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.legalfigure.LegalFigureMigration.Category;
import org.apache.fineract.legalfigure.LegalFigureMigration.Outcome;
import org.apache.fineract.legalfigure.LegalFigureMigration.Plan;
import org.apache.fineract.legalfigure.LegalFigureMigration.Profile;
import org.apache.fineract.legalfigure.LegalFigureMigration.Source;
import org.apache.fineract.legalfigure.LegalFigureMigration.SourceRow;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.Check;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.Item;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.ItemPage;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.LegacyTable;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.Readiness;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.Run;
import org.apache.fineract.legalfigure.LegalFigureMigrationViews.SourceRef;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Controlled, tenant-scoped migration of legacy client datatables into legal figures. Each call
 * processes one bounded batch of companies; each identity group is written in its own transaction
 * through the BE-01 write service, so live validation, locking, history and events all apply.
 * Legacy tables are only read. A dry run executes the same writes and rolls each one back.
 */
@Service
@Slf4j
class LegalFigureMigrationService {
  static final String EXECUTE = "EXECUTE_LEGALFIGUREMIGRATION";
  static final String ENTITY = "LEGALFIGUREMIGRATION";
  static final int MAX_ROWS_PER_COMPANY = 500;
  static final int MAX_ITEM_PAGE = 100;
  static final List<String> LEGACY_TABLES =
      List.of(
          "entity_legal_details",
          "entity_shareholding_individuals",
          "entity_shareholding_legal_entities",
          "entity_legal_representative",
          "entity_authorized_representative",
          "entity_ubo_natural_persons",
          "entity_ubo_legal_entities",
          "entity_resource_provider_beneficial_owner");
  private static final List<String> CATALOGS =
      List.of(
          "NACIONALIDAD", "Gender", "Customer Identifier", "BOARD_POSITION", "EXECUTIVE_POSITION");

  private final PlatformSecurityContext security;
  private final LegalFigureMigrationRepository repository;
  private final LegalFigureWriteService writes;
  private final LegalFigureRepository figures;
  private final TransactionTemplate groupTransaction;

  LegalFigureMigrationService(
      PlatformSecurityContext security,
      LegalFigureMigrationRepository repository,
      LegalFigureWriteService writes,
      LegalFigureRepository figures,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    this.security = security;
    this.repository = repository;
    this.writes = writes;
    this.figures = figures;
    // Each committed identity, its provenance and event survive a batch interruption together.
    this.groupTransaction = new TransactionTemplate(transactions);
    this.groupTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  // ---------------------------------------------------------------- API

  Run start(String json) {
    AppUser user = operator();
    user.validateHasPermissionTo(EXECUTE);
    Profile profile = LegalFigureMigration.profile(json);
    Map<String, String> rowIds = verify(profile.sources());
    String hierarchy = user.getOffice().getHierarchy();
    return repository.withMigrationLock(
        () -> {
          if (!profile.dryRun() && repository.liveRunInProgress()) {
            throw conflict(
                "migration.run.in.progress",
                "Finish the migration run in progress before another.");
          }
          long id =
              repository.insertRun(
                  profile.dryRun(),
                  LegalFigureMigration.describe(profile),
                  profile.batchSize(),
                  repository.sourceRows(profile.sources(), hierarchy),
                  user.getId(),
                  now());
          log.info("Legal figure migration run {} started (dryRun={}).", id, profile.dryRun());
          return batch(run(id), profile, rowIds, hierarchy);
        });
  }

  Run resume(long runId) {
    AppUser user = operator();
    user.validateHasPermissionTo(EXECUTE);
    return repository.withMigrationLock(
        () -> {
          var run = run(runId);
          Profile profile = LegalFigureMigration.profile(run.profile());
          return batch(run, profile, verify(profile.sources()), user.getOffice().getHierarchy());
        });
  }

  private AppUser operator() {
    AppUser user = security.authenticatedUser();
    if (!".".equals(user.getOffice().getHierarchy())) {
      throw new NoAuthorizationException("Legal figure migration requires a head office operator.");
    }
    return user;
  }

  Run report(long runId) {
    operator().validateHasReadPermission(ENTITY);
    return view(run(runId));
  }

  ItemPage items(long runId, String category, Integer offset, Integer limit) {
    operator().validateHasReadPermission(ENTITY);
    run(runId);
    if (category != null) {
      try {
        Category.valueOf(category);
      } catch (IllegalArgumentException ex) {
        throw invalid("category", "migration.category.invalid", "Choose a report category.");
      }
    }
    int from = LegalFigureReadService.bounded("offset", offset, 0, 0, 1_000_000);
    int size = LegalFigureReadService.bounded("limit", limit, 50, 1, MAX_ITEM_PAGE);
    long total = repository.itemCount(runId, category);
    List<Item> items =
        repository.items(runId, category, from, size).stream()
            .map(LegalFigureMigrationService::item)
            .toList();
    return new ItemPage(total, from, size, items);
  }

  Readiness readiness() {
    operator().validateHasReadPermission(ENTITY);
    List<Check> checks = new ArrayList<>();
    var last = repository.lastCompletedRun();
    checks.add(
        new Check(
            "MIGRATION_COMPLETED",
            last != null && !repository.liveRunInProgress(),
            last == null ? Map.of() : Map.of("runId", ((Number) last.get("id")).longValue())));
    long unresolved = last == null ? 0 : ((Number) last.get("unresolved")).longValue();
    checks.add(
        new Check(
            "NO_UNRESOLVED_ITEMS",
            last != null && unresolved == 0,
            Map.of("unresolved", unresolved)));
    List<LegacyTable> tables = new ArrayList<>();
    long writable = 0;
    for (String table : LEGACY_TABLES) {
      boolean registered = repository.registered(table);
      long roles = registered ? repository.rolesWithWriteAccess(table) : 0;
      writable += roles;
      tables.add(new LegacyTable(table, registered, roles));
    }
    checks.add(
        new Check(
            "LEGACY_WRITES_REVOKED", writable == 0, Map.of("rolesWithWriteAccess", writable)));
    long events = repository.configuredEvents();
    checks.add(new Check("EVENTS_ENABLED", events == 3, Map.of("enabled", events)));
    Boolean job = repository.monitoringJobActive();
    checks.add(
        new Check(
            "MONITORING_SCHEDULED",
            Boolean.TRUE.equals(job),
            Map.of("registered", job != null, "active", Boolean.TRUE.equals(job))));
    return new Readiness(checks.stream().allMatch(Check::passed), checks, tables);
  }

  // ---------------------------------------------------------- processing

  /** Checks every mapped table is a registered client datatable with the mapped columns. */
  private Map<String, String> verify(List<Source> sources) {
    Map<String, String> rowIds = new HashMap<>();
    for (int i = 0; i < sources.size(); i++) {
      Source source = sources.get(i);
      String path = "sources[" + i + "]";
      if (!repository.registered(source.table())) {
        throw invalid(
            path + ".table",
            "migration.table.not.registered",
            "Map a datatable registered for clients.");
      }
      Set<String> columns = repository.columns(source.table());
      if (!columns.contains("client_id")) {
        throw invalid(path + ".table", "migration.table.invalid", "The datatable has no client.");
      }
      for (var entry : source.columns().entrySet()) {
        if (!columns.contains(entry.getValue())) {
          throw invalid(
              path + ".columns." + entry.getKey().json,
              "migration.column.not.found",
              "The datatable has no such column.");
        }
      }
      rowIds.put(source.table(), columns.contains("id") ? "id" : "client_id");
    }
    return rowIds;
  }

  private Run batch(
      LegalFigureMigrationRepository.RunRow run,
      Profile profile,
      Map<String, String> rowIds,
      String hierarchy) {
    if (!"PROCESSING".equals(run.status())) {
      throw conflict("migration.run.completed", "This migration run has already completed.");
    }
    long runId = run.id();
    long cursor = run.cursor() == null ? 0 : run.cursor();
    List<Long> companies =
        repository.companies(profile.sources(), cursor, profile.batchSize(), hierarchy);
    var codes = resolver(repository.catalogs(CATALOGS));
    for (long company : companies) {
      company(runId, profile, rowIds, company, codes);
      cursor = company;
    }
    boolean completed = companies.size() < profile.batchSize();
    repository.advance(runId, cursor, completed, now());
    if (completed) {
      log.info("Legal figure migration run {} completed.", runId);
    }
    return view(run(runId));
  }

  private void company(
      long runId,
      Profile profile,
      Map<String, String> rowIds,
      long companyId,
      LegalFigureMigration.CodeResolver codes) {
    List<SourceRow> rows = new ArrayList<>();
    for (Source source : profile.sources()) {
      rows.addAll(
          repository.rows(source, rowIds.get(source.table()), companyId, MAX_ROWS_PER_COMPANY + 1));
    }
    if (rows.size() > MAX_ROWS_PER_COMPANY) {
      record(
          runId,
          companyId,
          LegalFigureMigration.hash("overflow:" + companyId),
          Outcome.QUARANTINED,
          List.of("company.too.many.rows"),
          null,
          List.of(),
          null);
      return;
    }
    Map<String, Long> migrated = repository.migrated(rows);
    Long total = repository.totalShares(companyId);
    long planned = 0;
    for (var entry : LegalFigureMigration.groups(companyId, rows).entrySet()) {
      String key = entry.getKey();
      List<SourceRow> group = entry.getValue();
      String previous = repository.itemOutcome(runId, key);
      if (previous != null) {
        if (profile.dryRun() && Outcome.WOULD_MIGRATE.name().equals(previous) && total != null) {
          Long shares = LegalFigureMigration.plan(group, total, codes).shares();
          planned += shares == null ? 0 : shares;
        }
        continue;
      }
      long done = group.stream().filter(r -> migrated.containsKey(r.reference())).count();
      if (done == group.size()) {
        record(
            runId,
            companyId,
            key,
            Outcome.SKIPPED,
            List.of("source.already.migrated"),
            null,
            group,
            migrated.get(group.getFirst().reference()));
        continue;
      }
      Plan plan = LegalFigureMigration.plan(group, total, codes);
      if (done > 0) {
        record(
            runId,
            companyId,
            key,
            Outcome.QUARANTINED,
            List.of("source.partially.migrated"),
            plan,
            group,
            null);
        continue;
      }
      if (!plan.valid()) {
        record(runId, companyId, key, Outcome.QUARANTINED, plan.reasons(), plan, group, null);
        continue;
      }
      if (profile.dryRun() && plan.shares() != null && total != null) {
        // Dry-run writes are rolled back, so earlier groups' shares are counted here instead.
        long available = total - planned - figures.assignedShares(companyId);
        if (plan.shares() > available) {
          record(
              runId,
              companyId,
              key,
              Outcome.QUARANTINED,
              List.of("shares.exceed.capital"),
              plan,
              group,
              null);
          continue;
        }
      }
      List<String> refused = write(runId, profile.dryRun(), companyId, key, plan, group);
      if (refused == null) {
        planned += plan.shares() == null ? 0 : plan.shares();
      } else if (!refused.isEmpty()) {
        Outcome outcome = refused.contains("duplicate.rfc") ? Outcome.SKIPPED : Outcome.QUARANTINED;
        record(runId, companyId, key, outcome, refused, plan, group, null);
      }
    }
  }

  /**
   * Writes one group in its own transaction. Returns {@code null} when the group was written (or
   * would be, in a dry run) and recorded, otherwise the reasons it was refused.
   */
  private List<String> write(
      long runId, boolean dryRun, long companyId, String key, Plan plan, List<SourceRow> group) {
    Map<String, Object> provenance = new LinkedHashMap<>();
    provenance.put("runId", runId);
    provenance.put("sources", group.stream().map(SourceRow::reference).toList());
    try {
      groupTransaction.executeWithoutResult(
          status -> {
            var result =
                writes.migrate(
                    companyId, LegalFigureInput.parse(plan.request().toString()), provenance);
            long figureId = result.getResourceId();
            if (dryRun) {
              status.setRollbackOnly();
              return;
            }
            Timestamp now = now();
            for (SourceRow row : group) {
              repository.ledger(row, figureId, runId, now);
            }
            repository.insertItem(
                runId,
                companyId,
                key,
                Outcome.MIGRATED,
                Category.MIGRATED,
                List.of(),
                plan.personType().name(),
                roles(plan),
                LegalFigureMigration.mask(plan.rfc()),
                references(group),
                group.size(),
                figureId,
                now);
          });
      if (dryRun) {
        // The write was rolled back; record the prediction on its own.
        record(runId, companyId, key, Outcome.WOULD_MIGRATE, List.of(), plan, group, null);
      }
      return null;
    } catch (PlatformApiDataValidationException ex) {
      return reasons(ex);
    } catch (LegalFigureErrors.LegalFigureConflict ex) {
      return List.of(LegalFigureMigration.reason(ex.code(), null));
    } catch (ClientNotFoundException ex) {
      return List.of("company.not.visible");
    } catch (RuntimeException ex) {
      log.warn(
          "Legal figure migration run {} interrupted at group {}: {}",
          runId,
          key,
          ex.getClass().getSimpleName());
      throw conflict(
          "migration.batch.interrupted", "Resume the migration run to retry this batch.");
    }
  }

  private void record(
      long runId,
      long companyId,
      String key,
      Outcome outcome,
      List<String> reasons,
      Plan plan,
      List<SourceRow> group,
      Long figureId) {
    Category category =
        switch (outcome) {
          case MIGRATED -> Category.MIGRATED;
          case WOULD_MIGRATE -> Category.WOULD_MIGRATE;
          case SKIPPED ->
              reasons.contains("duplicate.rfc")
                  ? Category.EXISTING_FIGURE
                  : Category.ALREADY_MIGRATED;
          case QUARANTINED -> LegalFigureMigration.category(reasons);
        };
    repository.insertItem(
        runId,
        companyId,
        key,
        outcome,
        category,
        reasons,
        plan == null ? null : plan.personType().name(),
        plan == null ? null : roles(plan),
        plan == null ? null : LegalFigureMigration.mask(plan.rfc()),
        references(group),
        group.size(),
        figureId,
        now());
  }

  static List<String> reasons(PlatformApiDataValidationException ex) {
    List<ApiParameterError> errors = ex.getErrors();
    if (errors == null || errors.isEmpty()) {
      return List.of(LegalFigureMigration.reason(ex.getGlobalisationMessageCode(), null));
    }
    return errors.stream()
        .map(
            e ->
                LegalFigureMigration.reason(
                    e.getUserMessageGlobalisationCode(), e.getParameterName()))
        .distinct()
        .toList();
  }

  private static String roles(Plan plan) {
    return plan.roles().stream().sorted().map(Enum::name).collect(Collectors.joining(","));
  }

  private static String references(List<SourceRow> group) {
    return group.stream().map(SourceRow::reference).collect(Collectors.joining(","));
  }

  /** Resolves a legacy catalog value by id, code or description, ignoring case and accents. */
  static LegalFigureMigration.CodeResolver resolver(Map<String, List<CodeOption>> catalogs) {
    return (catalog, value) -> {
      List<CodeOption> options = catalogs.getOrDefault(catalog, List.of());
      String text = value.toString().strip();
      if (text.matches("[0-9]{1,18}")) {
        long id = Long.parseLong(text);
        for (CodeOption option : options) {
          if (option.id() == id) {
            return id;
          }
        }
      }
      String folded = LegalFigureMigration.fold(text);
      if ("Customer Identifier".equals(catalog)) {
        folded = LegalFigureCatalogs.identificationType(text);
      }
      Long match = null;
      for (CodeOption option : options) {
        String code =
            "Customer Identifier".equals(catalog)
                ? LegalFigureCatalogs.identificationType(option.code())
                : LegalFigureMigration.fold(option.code());
        boolean same =
            folded.equals(code)
                || (option.description() != null
                    && folded.equals(LegalFigureMigration.fold(option.description())));
        if (same) {
          if (match != null && match != option.id()) {
            return null; // ambiguous: never guess
          }
          match = option.id();
        }
      }
      return match;
    };
  }

  // -------------------------------------------------------------- views

  private LegalFigureMigrationRepository.RunRow run(long runId) {
    var run = repository.run(runId);
    if (run == null) {
      throw new MigrationRunNotFound(runId);
    }
    return run;
  }

  private Run view(LegalFigureMigrationRepository.RunRow run) {
    long[] totals = repository.totals(run.id());
    @SuppressWarnings("unchecked")
    Map<String, Object> profile =
        (Map<String, Object>)
            LegalFigureHistory.plain(JsonParser.parseString(run.profile()).getAsJsonObject());
    return new Run(
        run.id(),
        run.status(),
        run.dryRun(),
        run.batchSize(),
        LegalFigureReadRepository.instant(run.createdOn()),
        run.createdBy(),
        LegalFigureReadRepository.instant(run.completedOn()),
        run.sourceRows(),
        totals[0],
        totals[1],
        totals[2],
        repository.counts(run.id()),
        "PROCESSING".equals(run.status()),
        profile);
  }

  private static Item item(LegalFigureMigrationRepository.ItemRow row) {
    List<SourceRef> sources = new ArrayList<>();
    if (row.sources() != null && !row.sources().isBlank()) {
      for (String reference : row.sources().split(",")) {
        int colon = reference.lastIndexOf(':');
        if (colon > 0) {
          sources.add(
              new SourceRef(
                  reference.substring(0, colon), Long.parseLong(reference.substring(colon + 1))));
        }
      }
    }
    return new Item(
        row.id(),
        row.companyId(),
        row.outcome(),
        row.category(),
        row.reasons() == null ? List.of() : Arrays.asList(row.reasons().split(",")),
        row.personType(),
        row.roles() == null ? null : Arrays.asList(row.roles().split(",")),
        row.maskedRfc(),
        sources,
        row.sourceCount(),
        row.figureId());
  }

  private static Timestamp now() {
    return Timestamp.from(DateUtils.getAuditOffsetDateTime().toInstant());
  }

  static final class MigrationRunNotFound extends AbstractPlatformResourceNotFoundException {
    MigrationRunNotFound(long id) {
      super(
          LegalFigureErrors.PREFIX + "migration.run.not.found",
          "No legal figure migration run was found.",
          id);
    }
  }
}
