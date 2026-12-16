/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.classification.ClassificationCatalogStore.RiskChange;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Imports SCIAN and SINCO catalog versions and Compliance risk levels. One request is one
 * transaction: a rejected file leaves every catalog unchanged. Entries are matched by catalog
 * version and code, so re-imports update in place and keep the ids other records reference; entries
 * missing from a re-imported structure are deactivated, never deleted.
 */
@Service
@RequiredArgsConstructor
public class ClassificationImportService {
  static final String REQUEST = "request";

  private final JdbcTemplate jdbc;
  private final ClassificationCatalogStore store;

  /** An import request. Either file may be omitted, but not both. */
  public record Request(
      String version, InputStream structure, InputStream riskLevels, Boolean activate) {}

  @Schema(description = "A rejected row. Values are never echoed.")
  public record Failure(
      @Schema(description = "structure, riskLevels or request") String file,
      @Schema(description = "1-based data row; 0 for the file or request as a whole") long row,
      @Schema(example = "invalid-parent") String reason) {}

  @Schema(description = "Import audit summary.")
  public record Result(
      @Schema(description = "Audit record id; null when rejected") Long importId,
      @Schema(example = "INDUSTRY") String catalogType,
      @Schema(example = "SCIAN_MX") String catalogCode,
      @Schema(example = "2023") String version,
      @Schema(description = "Whether this version is the one served after the import")
          boolean active,
      long structureRows,
      long riskRows,
      long inserted,
      long updated,
      long unchanged,
      long deactivated,
      @Schema(description = "Entries whose effective risk level changed") long riskChanges,
      @Schema(description = "Active selectable entries of this version after the import")
          long activeEntries,
      List<Failure> validationFailures) {

    static Result rejected(Family family, String version, ClassificationCsv.Invalid invalid) {
      return new Result(
          null,
          family.name(),
          family.catalogCode,
          version,
          false,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          List.of(new Failure(invalid.file(), invalid.row(), invalid.reason())));
    }
  }

  private record Parsed<T>(T value, long rows, String sha256) {}

  private record Counts(long inserted, long updated, long unchanged, long deactivated) {
    static final Counts NONE = new Counts(0, 0, 0, 0);

    boolean changed() {
      return inserted + updated + deactivated > 0;
    }
  }

  @Transactional
  public Result importIndustry(Request request, long userId) {
    validate(request);
    Parsed<List<IndustryStructure.Node>> structure =
        request.structure() == null
            ? null
            : parse(
                request.structure(),
                IndustryStructure.FILE,
                IndustryStructure.HEADERS,
                IndustryStructure::parse);
    Parsed<Map<String, RiskLevelFile.Entry>> risks =
        riskLevels(request, Family.INDUSTRY.entryCodeLength);
    store.lock(Family.INDUSTRY);
    Catalog catalog = catalog(Family.INDUSTRY, request.version(), structure != null);
    Counts counts = structure == null ? Counts.NONE : syncIndustry(catalog, structure.value());
    List<RiskChange> changes = new ArrayList<>();
    long riskUpdates = risks == null ? 0 : applyRisks(Family.INDUSTRY, catalog, risks, changes);
    return finish(
        Family.INDUSTRY, request, catalog, structure, risks, counts, riskUpdates, changes, userId);
  }

  @Transactional
  public Result importOccupation(Request request, long userId) {
    validate(request);
    Parsed<List<OccupationStructure.Occupation>> structure =
        request.structure() == null
            ? null
            : parse(
                request.structure(),
                OccupationStructure.FILE,
                OccupationStructure.HEADERS,
                OccupationStructure::parse);
    Parsed<Map<String, RiskLevelFile.Entry>> risks =
        riskLevels(request, Family.OCCUPATION.entryCodeLength);
    store.lock(Family.OCCUPATION);
    Catalog catalog = catalog(Family.OCCUPATION, request.version(), structure != null);
    Counts counts = structure == null ? Counts.NONE : syncOccupations(catalog, structure.value());
    List<RiskChange> changes = new ArrayList<>();
    long riskUpdates = risks == null ? 0 : applyRisks(Family.OCCUPATION, catalog, risks, changes);
    return finish(
        Family.OCCUPATION,
        request,
        catalog,
        structure,
        risks,
        counts,
        riskUpdates,
        changes,
        userId);
  }

  private static void validate(Request request) {
    if (request.version() == null || !request.version().strip().matches("[0-9]{4}")) {
      throw new ClassificationCsv.Invalid(REQUEST, 0, "invalid-version");
    }
    if (request.structure() == null && request.riskLevels() == null) {
      throw new ClassificationCsv.Invalid(REQUEST, 0, "missing-file");
    }
  }

  private static <T> Parsed<T> parse(
      InputStream input,
      String file,
      List<String> headers,
      Function<List<ClassificationCsv.Row>, T> parser) {
    var csv = ClassificationCsv.read(file, input, headers);
    return new Parsed<>(parser.apply(csv.rows()), csv.rows().size(), csv.sha256());
  }

  private static Parsed<Map<String, RiskLevelFile.Entry>> riskLevels(
      Request request, int codeLength) {
    return request.riskLevels() == null
        ? null
        : parse(
            request.riskLevels(),
            RiskLevelFile.FILE,
            RiskLevelFile.HEADERS,
            rows -> RiskLevelFile.parse(rows, codeLength));
  }

  private Catalog catalog(Family family, String version, boolean hasStructure) {
    String normalized = version.strip();
    return store
        .version(family, normalized)
        .orElseGet(
            () -> {
              if (!hasStructure) {
                throw new ClassificationCsv.Invalid(
                    RiskLevelFile.FILE, 0, "unknown-catalog-version");
              }
              return store.create(family, normalized);
            });
  }

  private Result finish(
      Family family,
      Request request,
      Catalog catalog,
      Parsed<?> structure,
      Parsed<?> risks,
      Counts counts,
      long riskUpdates,
      List<RiskChange> changes,
      long userId) {
    long activeEntries = store.activeEntries(family, catalog.id());
    boolean activate =
        request.activate() != null ? request.activate() : store.active(family).isEmpty();
    boolean activated = activate && !catalog.active();
    if (activate && activeEntries == 0) {
      throw new ClassificationCsv.Invalid(REQUEST, 0, "catalog-empty");
    }
    if (activated) {
      store.activate(family, catalog);
    }
    if (counts.changed() || riskUpdates > 0 || activated) {
      store.touch(family, catalog.id());
    }
    long importId =
        store.audit(
            new ClassificationCatalogStore.Audit(
                family,
                catalog.version(),
                structure == null ? null : structure.sha256(),
                risks == null ? null : risks.sha256(),
                structure == null ? 0 : structure.rows(),
                risks == null ? 0 : risks.rows(),
                counts.inserted(),
                counts.updated(),
                counts.deactivated(),
                changes.size(),
                activated),
            userId);
    store.logRiskChanges(family, catalog, changes, importId, userId);
    return new Result(
        importId,
        family.name(),
        family.catalogCode,
        catalog.version(),
        catalog.active() || activated,
        structure == null ? 0 : structure.rows(),
        risks == null ? 0 : risks.rows(),
        counts.inserted(),
        counts.updated(),
        counts.unchanged(),
        counts.deactivated(),
        changes.size(),
        activeEntries,
        List.of());
  }

  // ------------------------------------------------------------------ SCIAN

  private record ExistingNode(
      long id, Long parentId, String name, String displayCode, String group, boolean active) {}

  private Counts syncIndustry(Catalog catalog, List<IndustryStructure.Node> nodes) {
    Map<String, ExistingNode> existing = new HashMap<>();
    jdbc.query(
        """
        SELECT code, id, parent_id, name, display_code, economic_group, is_active
        FROM m_industry_node WHERE catalog_id = ?
        """,
        rs -> {
          long parent = rs.getLong(3);
          Long parentId = rs.wasNull() ? null : parent;
          existing.put(
              rs.getString(1),
              new ExistingNode(
                  rs.getLong(2),
                  parentId,
                  rs.getString(4),
                  rs.getString(5),
                  rs.getString(6),
                  rs.getBoolean(7)));
        },
        catalog.id());
    Map<String, Long> ids = new HashMap<>();
    existing.forEach((code, node) -> ids.put(code, node.id()));
    long inserted = 0;
    long updated = 0;
    long unchanged = 0;
    for (var level : IndustryStructure.Level.values()) {
      List<Object[]> inserts = new ArrayList<>();
      List<Object[]> updates = new ArrayList<>();
      for (var node : nodes) {
        if (node.level() != level) {
          continue;
        }
        Long parentId = node.parentCode() == null ? null : ids.get(node.parentCode());
        String search = ClassificationText.search(node.name());
        ExistingNode current = existing.get(node.code());
        if (current == null) {
          inserts.add(
              new Object[] {
                catalog.id(),
                node.code(),
                level.name(),
                parentId,
                node.name(),
                search,
                node.displayCode(),
                node.economicGroup()
              });
        } else if (!current.active()
            || !Objects.equals(current.parentId(), parentId)
            || !current.name().equals(node.name())
            || !current.displayCode().equals(node.displayCode())
            || !Objects.equals(current.group(), node.economicGroup())) {
          updates.add(
              new Object[] {
                parentId,
                node.name(),
                search,
                node.displayCode(),
                node.economicGroup(),
                current.id()
              });
        } else {
          unchanged++;
        }
      }
      if (!inserts.isEmpty()) {
        batch(
            """
            INSERT INTO m_industry_node (catalog_id, code, level, parent_id, name, name_search,
              display_code, economic_group, is_active) VALUES (?, ?, ?, ?, ?, ?, ?, ?, true)
            """,
            inserts);
        inserted += inserts.size();
        jdbc.query(
            "SELECT code, id FROM m_industry_node WHERE catalog_id = ? AND level = ?",
            rs -> {
              ids.put(rs.getString(1), rs.getLong(2));
            },
            catalog.id(),
            level.name());
      }
      batch(
          """
          UPDATE m_industry_node SET parent_id = ?, name = ?, name_search = ?, display_code = ?,
            economic_group = ?, is_active = true WHERE id = ?
          """,
          updates);
      updated += updates.size();
    }
    Set<String> codes =
        nodes.stream().map(IndustryStructure.Node::code).collect(Collectors.toSet());
    List<Object[]> absent =
        existing.entrySet().stream()
            .filter(e -> e.getValue().active() && !codes.contains(e.getKey()))
            .map(e -> new Object[] {e.getValue().id()})
            .toList();
    batch("UPDATE m_industry_node SET is_active = false WHERE id = ?", absent);
    return new Counts(inserted, updated, unchanged, absent.size());
  }

  // ------------------------------------------------------------------ SINCO

  private record ExistingOccupation(long id, String name, boolean active) {}

  private Counts syncOccupations(
      Catalog catalog, List<OccupationStructure.Occupation> occupations) {
    Map<String, ExistingOccupation> existing = new HashMap<>();
    jdbc.query(
        "SELECT code, id, name, is_active FROM m_occupation WHERE catalog_id = ?",
        rs -> {
          existing.put(
              rs.getString(1),
              new ExistingOccupation(rs.getLong(2), rs.getString(3), rs.getBoolean(4)));
        },
        catalog.id());
    List<Object[]> inserts = new ArrayList<>();
    List<Object[]> updates = new ArrayList<>();
    long unchanged = 0;
    for (var occupation : occupations) {
      String search = ClassificationText.search(occupation.name());
      ExistingOccupation current = existing.get(occupation.code());
      if (current == null) {
        inserts.add(
            new Object[] {
              catalog.id(), occupation.code(), occupation.name(), search, occupation.majorGroup()
            });
      } else if (!current.active() || !current.name().equals(occupation.name())) {
        updates.add(new Object[] {occupation.name(), search, current.id()});
      } else {
        unchanged++;
      }
    }
    batch(
        """
        INSERT INTO m_occupation (catalog_id, code, name, name_search, major_group, is_active)
        VALUES (?, ?, ?, ?, ?, true)
        """,
        inserts);
    batch(
        "UPDATE m_occupation SET name = ?, name_search = ?, is_active = true WHERE id = ?",
        updates);
    Set<String> codes =
        occupations.stream().map(OccupationStructure.Occupation::code).collect(Collectors.toSet());
    List<Object[]> absent =
        existing.entrySet().stream()
            .filter(e -> e.getValue().active() && !codes.contains(e.getKey()))
            .map(e -> new Object[] {e.getValue().id()})
            .toList();
    batch("UPDATE m_occupation SET is_active = false WHERE id = ?", absent);
    return new Counts(inserts.size(), updates.size(), unchanged, absent.size());
  }

  // ------------------------------------------------------------------ risk levels

  private record Stored(long id, String risk) {}

  /** Sets listed risk levels; returns how many stored values changed and collects risk changes. */
  private long applyRisks(
      Family family,
      Catalog catalog,
      Parsed<Map<String, RiskLevelFile.Entry>> risks,
      List<RiskChange> changes) {
    Map<String, Stored> entries = new HashMap<>();
    jdbc.query(
        "SELECT e.code, e.id, e.risk_level FROM "
            + family.entryTable
            + " e WHERE e.catalog_id = ? AND "
            + family.selectable(),
        rs -> {
          entries.put(rs.getString(1), new Stored(rs.getLong(2), rs.getString(3)));
        },
        catalog.id());
    List<Object[]> updates = new ArrayList<>();
    for (var entry : risks.value().values()) {
      Stored stored = entries.get(entry.code());
      if (stored == null) {
        throw new ClassificationCsv.Invalid(RiskLevelFile.FILE, entry.row(), "unknown-code");
      }
      if (entry.level().name().equals(stored.risk())) {
        continue;
      }
      updates.add(new Object[] {entry.level().name(), stored.id()});
      RiskLevel previous = RiskLevel.effective(stored.risk());
      if (previous != entry.level()) {
        changes.add(new RiskChange(stored.id(), entry.code(), previous, entry.level()));
      }
    }
    batch("UPDATE " + family.entryTable + " SET risk_level = ? WHERE id = ?", updates);
    return updates.size();
  }

  private void batch(String sql, List<Object[]> rows) {
    if (!rows.isEmpty()) {
      jdbc.batchUpdate(sql, rows);
    }
  }
}
