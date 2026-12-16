/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

/** Catalog version rows, locking, revisions, import audit and the risk change log. */
@Component
@RequiredArgsConstructor
class ClassificationCatalogStore {

  /** The two catalog families. Table names are constants, never request values. */
  enum Family {
    INDUSTRY("SCIAN_MX", "m_industry_catalog", "m_industry_node", 6),
    OCCUPATION("SINCO_MX", "m_occupation_catalog", "m_occupation", 4);

    final String catalogCode;
    final String catalogTable;
    final String entryTable;
    final int entryCodeLength;

    Family(String catalogCode, String catalogTable, String entryTable, int entryCodeLength) {
      this.catalogCode = catalogCode;
      this.catalogTable = catalogTable;
      this.entryTable = entryTable;
      this.entryCodeLength = entryCodeLength;
    }

    /** SQL condition selecting the selectable entries of an entry table aliased {@code e}. */
    String selectable() {
      return this == INDUSTRY ? "e.level = 'CLASE'" : "1 = 1";
    }
  }

  record Catalog(long id, String code, String version, boolean active, long revision) {}

  record RiskChange(long entryId, String entryCode, RiskLevel previous, RiskLevel current) {}

  record Audit(
      Family family,
      String version,
      String structureSha256,
      String riskSha256,
      long structureRows,
      long riskRows,
      long inserted,
      long updated,
      long deactivated,
      long riskChanges,
      boolean activated) {}

  private final JdbcTemplate jdbc;

  /** Serializes imports and risk maintenance of one family across application instances. */
  void lock(Family family) {
    jdbc.queryForObject(
        "SELECT catalog_type FROM m_classification_catalog_lock WHERE catalog_type = ? FOR UPDATE",
        String.class,
        family.name());
  }

  Optional<Catalog> active(Family family) {
    return first(
        "SELECT id, code, version, is_active, revision FROM "
            + family.catalogTable
            + " WHERE code = ? AND is_active = true",
        family.catalogCode);
  }

  Optional<Catalog> version(Family family, String version) {
    return first(
        "SELECT id, code, version, is_active, revision FROM "
            + family.catalogTable
            + " WHERE code = ? AND version = ?",
        family.catalogCode,
        version);
  }

  Catalog create(Family family, String version) {
    var now = Timestamp.valueOf(DateUtils.getAuditLocalDateTime());
    jdbc.update(
        "INSERT INTO "
            + family.catalogTable
            + " (code, version, is_active, revision, created_on, updated_on) VALUES (?, ?, false, 0, ?, ?)",
        family.catalogCode,
        version,
        now,
        now);
    return version(family, version).orElseThrow();
  }

  /** Makes the version the family's only active one. */
  void activate(Family family, Catalog catalog) {
    var now = Timestamp.valueOf(DateUtils.getAuditLocalDateTime());
    jdbc.update(
        "UPDATE "
            + family.catalogTable
            + " SET is_active = false, revision = revision + 1, updated_on = ? WHERE code = ? AND is_active = true AND id <> ?",
        now,
        family.catalogCode,
        catalog.id());
    jdbc.update(
        "UPDATE " + family.catalogTable + " SET is_active = true WHERE id = ?", catalog.id());
  }

  /** Invalidates every cached read of the version. */
  void touch(Family family, long catalogId) {
    jdbc.update(
        "UPDATE "
            + family.catalogTable
            + " SET revision = revision + 1, updated_on = ? WHERE id = ?",
        Timestamp.valueOf(DateUtils.getAuditLocalDateTime()),
        catalogId);
  }

  long activeEntries(Family family, long catalogId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM "
            + family.entryTable
            + " e WHERE e.catalog_id = ? AND e.is_active = true AND "
            + family.selectable(),
        Long.class,
        catalogId);
  }

  long audit(Audit audit, long userId) {
    var keys = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          PreparedStatement statement =
              connection.prepareStatement(
                  """
                  INSERT INTO m_classification_import (catalog_type, catalog_code, catalog_version,
                    structure_sha256, risk_sha256, structure_rows, risk_rows, inserted, updated,
                    deactivated, risk_changes, activated, imported_by, imported_on)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                  """,
                  new String[] {"id"});
          statement.setString(1, audit.family().name());
          statement.setString(2, audit.family().catalogCode);
          statement.setString(3, audit.version());
          statement.setString(4, audit.structureSha256());
          statement.setString(5, audit.riskSha256());
          statement.setLong(6, audit.structureRows());
          statement.setLong(7, audit.riskRows());
          statement.setLong(8, audit.inserted());
          statement.setLong(9, audit.updated());
          statement.setLong(10, audit.deactivated());
          statement.setLong(11, audit.riskChanges());
          statement.setBoolean(12, audit.activated());
          statement.setLong(13, userId);
          statement.setTimestamp(14, Timestamp.valueOf(DateUtils.getAuditLocalDateTime()));
          return statement;
        },
        keys);
    return Objects.requireNonNull(keys.getKey(), "import audit id").longValue();
  }

  /** Appends effective risk changes for BE-02 to rescore. {@code importId} is null for commands. */
  void logRiskChanges(
      Family family, Catalog catalog, List<RiskChange> changes, Long importId, long userId) {
    if (changes.isEmpty()) {
      return;
    }
    var now = Timestamp.valueOf(DateUtils.getAuditLocalDateTime());
    jdbc.batchUpdate(
        """
        INSERT INTO m_classification_risk_change (catalog_type, catalog_code, catalog_version,
          entry_id, entry_code, previous_risk_level, new_risk_level, source, import_id, changed_by,
          changed_on) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        changes.stream()
            .map(
                change ->
                    new Object[] {
                      family.name(),
                      catalog.code(),
                      catalog.version(),
                      change.entryId(),
                      change.entryCode(),
                      change.previous().name(),
                      change.current().name(),
                      importId == null ? "COMMAND" : "IMPORT",
                      importId,
                      userId,
                      now
                    })
            .toList());
  }

  ClassificationViews.Metadata metadata(Family family) {
    var versions =
        jdbc.query(
            "SELECT c.version, c.is_active, c.revision, c.updated_on, (SELECT COUNT(*) FROM "
                + family.entryTable
                + " e WHERE e.catalog_id = c.id AND e.is_active = true AND "
                + family.selectable()
                + ") FROM "
                + family.catalogTable
                + " c WHERE c.code = ? ORDER BY c.version DESC",
            (rs, n) ->
                new ClassificationViews.CatalogVersion(
                    rs.getString(1),
                    rs.getBoolean(2),
                    rs.getLong(5),
                    rs.getLong(3),
                    iso(rs.getTimestamp(4))),
            family.catalogCode);
    var active = versions.stream().filter(ClassificationViews.CatalogVersion::active).findFirst();
    return new ClassificationViews.Metadata(
        family.catalogCode,
        active.map(ClassificationViews.CatalogVersion::version).orElse(null),
        active.map(ClassificationViews.CatalogVersion::activeEntries).orElse(0L),
        RiskLevel.DEFAULT,
        versions);
  }

  List<ClassificationViews.ImportRecord> imports(Family family, int limit) {
    return jdbc.query(
        """
        SELECT id, catalog_type, catalog_code, catalog_version, structure_sha256, risk_sha256,
          structure_rows, risk_rows, inserted, updated, deactivated, risk_changes, activated,
          imported_by, imported_on
        FROM m_classification_import WHERE catalog_type = ? ORDER BY id DESC LIMIT ?
        """,
        (rs, n) ->
            new ClassificationViews.ImportRecord(
                rs.getLong(1),
                rs.getString(2),
                new ClassificationViews.CatalogRef(rs.getString(3), rs.getString(4)),
                rs.getString(5),
                rs.getString(6),
                rs.getLong(7),
                rs.getLong(8),
                rs.getLong(9),
                rs.getLong(10),
                rs.getLong(11),
                rs.getLong(12),
                rs.getBoolean(13),
                rs.getLong(14),
                iso(rs.getTimestamp(15))),
        family.name(),
        limit);
  }

  /** Risk changes after {@code afterId}, oldest first, optionally only those not yet rescored. */
  List<ClassificationViews.RiskChange> riskChanges(long afterId, boolean pendingOnly, int limit) {
    return jdbc.query(
        """
        SELECT id, catalog_type, catalog_code, catalog_version, entry_id, entry_code,
          previous_risk_level, new_risk_level, source, import_id, changed_by, changed_on, processed_on
        FROM m_classification_risk_change WHERE id > ?
        """
            + (pendingOnly ? " AND processed_on IS NULL" : "")
            + " ORDER BY id LIMIT ?",
        (rs, n) -> {
          long importId = rs.getLong(10);
          Long nullableImport = rs.wasNull() ? null : importId;
          return new ClassificationViews.RiskChange(
              rs.getLong(1),
              rs.getString(2),
              new ClassificationViews.CatalogRef(rs.getString(3), rs.getString(4)),
              rs.getLong(5),
              rs.getString(6),
              RiskLevel.valueOf(rs.getString(7)),
              RiskLevel.valueOf(rs.getString(8)),
              rs.getString(9),
              nullableImport,
              rs.getLong(11),
              iso(rs.getTimestamp(12)),
              iso(rs.getTimestamp(13)));
        },
        afterId,
        limit);
  }

  private static String iso(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime().toString();
  }

  private Optional<Catalog> first(String sql, Object... args) {
    return jdbc
        .query(
            sql,
            (rs, n) ->
                new Catalog(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getBoolean(4),
                    rs.getLong(5)),
            args)
        .stream()
        .findFirst();
  }
}
