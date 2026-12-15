/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/** Contracts of the legacy legal figure migration API. No source value is ever returned. */
public final class LegalFigureMigrationViews {
  private LegalFigureMigrationViews() {}

  @Schema(
      description =
          "A migration run. counts holds identity groups per category: MIGRATED, WOULD_MIGRATE"
              + " (dry run), ALREADY_MIGRATED, EXISTING_FIGURE, CONFLICTING_IDENTITY,"
              + " MISSING_RFC, INVALID_IDENTITY, MISSING_CAPITAL, UNCONVERTIBLE_PERCENTAGE,"
              + " MISSING_CATALOG, INVALID_ROLE_COMBINATION, UNRESOLVED_DOCUMENT and"
              + " OTHER_REJECTED.")
  public record Run(
      long id,
      @Schema(allowableValues = {"PROCESSING", "COMPLETED"}) String status,
      boolean dryRun,
      int batchSize,
      String createdOn,
      LegalFigureViews.UserRef createdBy,
      String completedOn,
      @Schema(description = "Source rows of the mapped tables for visible ENTITY clients.")
          long sourceRecords,
      @Schema(description = "Source rows examined so far, including skipped ones.")
          long processedRecords,
      @Schema(description = "Groups built from more than one source row.") long mergedGroups,
      @Schema(description = "Source rows merged into another row's figure.") long mergedRows,
      Map<String, Long> counts,
      @Schema(description = "Continue the run while true.") boolean hasMore,
      Map<String, Object> profile) {}

  @Schema(description = "A legacy source row.")
  public record SourceRef(String table, long rowId) {}

  @Schema(
      description =
          "One legacy identity: one company and one normalized RFC, or one row without RFC."
              + " reasonCodes are stable codes such as rfc.missing, name.not.split,"
              + " conflict:<field>, capital.unknown, percentage.not.integral,"
              + " catalog.unresolved:<field> or a legal figure validation code with its field.")
  public record Item(
      long id,
      long companyId,
      @Schema(allowableValues = {"MIGRATED", "WOULD_MIGRATE", "SKIPPED", "QUARANTINED"})
          String outcome,
      String category,
      List<String> reasonCodes,
      String personType,
      List<String> roles,
      @Schema(description = "First four and last three characters only.") String maskedRfc,
      List<SourceRef> sources,
      int sourceCount,
      Long figureId) {}

  @Schema(description = "A page of migration items in creation order.")
  public record ItemPage(long totalFilteredRecords, int offset, int limit, List<Item> pageItems) {}

  @Schema(description = "A cutover check.")
  public record Check(String code, boolean passed, Map<String, Object> details) {}

  @Schema(description = "A legacy client datatable and the roles that can still write to it.")
  public record LegacyTable(String table, boolean registered, long rolesWithWriteAccess) {}

  @Schema(
      description =
          "Whether the tenant may switch from the legacy datatables to legal figures. ready is"
              + " true only when every check passes.")
  public record Readiness(boolean ready, List<Check> checks, List<LegacyTable> legacyTables) {}
}
