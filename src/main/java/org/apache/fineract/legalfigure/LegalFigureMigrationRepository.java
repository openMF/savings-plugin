/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.conflict;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.apache.fineract.legalfigure.LegalFigureMigration.Field;
import org.apache.fineract.legalfigure.LegalFigureMigration.Source;
import org.apache.fineract.legalfigure.LegalFigureMigration.SourceRow;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * SQL of the legacy migration. Datatable and column names are only interpolated after the service
 * has checked them against the registered client datatables and their actual columns; legacy tables
 * are only ever read.
 */
@Repository
class LegalFigureMigrationRepository {
  static final String ENTITY_FORM = "2";

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;

  LegalFigureMigrationRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.named = new NamedParameterJdbcTemplate(jdbc);
  }

  record RunRow(
      long id,
      String status,
      boolean dryRun,
      String profile,
      int batchSize,
      Long cursor,
      long sourceRows,
      Timestamp createdOn,
      LegalFigureViews.UserRef createdBy,
      Timestamp completedOn) {}

  record ItemRow(
      long id,
      long companyId,
      String outcome,
      String category,
      String reasons,
      String personType,
      String roles,
      String maskedRfc,
      String sources,
      int sourceCount,
      Long figureId) {}

  // ---------------------------------------------------------- sources

  boolean registered(String table) {
    Integer count =
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM x_registered_table
            WHERE registered_table_name = ? AND application_table_name = 'm_client'
            """,
            Integer.class,
            table);
    return count != null && count > 0;
  }

  /** Lower-case column names of a registered datatable. */
  Set<String> columns(String table) {
    Set<String> columns = new LinkedHashSet<>();
    jdbc.query(
        "SELECT * FROM " + table + " WHERE 1 = 0",
        rs -> {
          ResultSetMetaData metadata = rs.getMetaData();
          for (int i = 1; i <= metadata.getColumnCount(); i++) {
            columns.add(metadata.getColumnLabel(i).toLowerCase(Locale.ROOT));
          }
          return null;
        });
    return columns;
  }

  private static String visibleEntity(String alias) {
    return """
        JOIN m_client c ON c.id = %s.client_id AND c.legal_form_enum = %s
        JOIN m_office o ON o.id = c.office_id AND o.hierarchy LIKE ?
        """
        .formatted(alias, ENTITY_FORM);
  }

  long sourceRows(List<Source> sources, String hierarchy) {
    long total = 0;
    for (Source source : sources) {
      total +=
          Objects.requireNonNull(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM " + source.table() + " t " + visibleEntity("t"),
                  Long.class,
                  hierarchy + "%"));
    }
    return total;
  }

  /** The next visible ENTITY clients after {@code after} with rows in any mapped table. */
  List<Long> companies(List<Source> sources, long after, int limit, String hierarchy) {
    StringBuilder exists = new StringBuilder();
    for (Source source : sources) {
      exists
          .append(exists.isEmpty() ? "" : " OR ")
          .append("EXISTS (SELECT 1 FROM ")
          .append(source.table())
          .append(" t WHERE t.client_id = c.id)");
    }
    return jdbc.queryForList(
        """
        SELECT c.id FROM m_client c JOIN m_office o ON o.id = c.office_id
        WHERE c.legal_form_enum = %s AND o.hierarchy LIKE ? AND c.id > ? AND (%s)
        ORDER BY c.id LIMIT ?
        """
            .formatted(ENTITY_FORM, exists),
        Long.class,
        hierarchy + "%",
        after,
        limit);
  }

  /** At most {@code limit} rows of one table for one company, mapped fields only. */
  List<SourceRow> rows(Source source, String rowIdColumn, long companyId, int limit) {
    StringBuilder select = new StringBuilder(rowIdColumn + " AS lf_row_id");
    List<Field> fields = new ArrayList<>(source.columns().keySet());
    for (int i = 0; i < fields.size(); i++) {
      select.append(", ").append(source.columns().get(fields.get(i))).append(" AS lf_v").append(i);
    }
    return jdbc.query(
        "SELECT "
            + select
            + " FROM "
            + source.table()
            + " WHERE client_id = ? ORDER BY "
            + rowIdColumn
            + " LIMIT ?",
        (rs, n) -> {
          Map<Field, Object> values = new EnumMap<>(Field.class);
          for (int i = 0; i < fields.size(); i++) {
            Object value = rs.getObject("lf_v" + i);
            if (value != null) {
              values.put(fields.get(i), value);
            }
          }
          return new SourceRow(source.table(), rs.getLong("lf_row_id"), companyId, source, values);
        },
        companyId,
        limit);
  }

  /** Figures already created from any of the rows, by row reference. */
  Map<String, Long> migrated(Collection<SourceRow> rows) {
    Map<String, List<Long>> byTable = new LinkedHashMap<>();
    rows.forEach(r -> byTable.computeIfAbsent(r.table(), t -> new ArrayList<>()).add(r.rowId()));
    Map<String, Long> migrated = new HashMap<>();
    byTable.forEach(
        (table, ids) ->
            named.query(
                """
                SELECT source_row_id, figure_id FROM m_legal_figure_migration_source
                WHERE source_table = :table AND source_row_id IN (:ids)
                """,
                new MapSqlParameterSource("table", table).addValue("ids", ids),
                rs -> {
                  migrated.put(table + ":" + rs.getLong("source_row_id"), rs.getLong("figure_id"));
                }));
    return migrated;
  }

  void ledger(SourceRow row, long figureId, long runId, Timestamp now) {
    jdbc.update(
        """
        INSERT INTO m_legal_figure_migration_source (source_table, source_row_id, figure_id, run_id, migrated_on)
        VALUES (?, ?, ?, ?, ?)
        """,
        row.table(),
        row.rowId(),
        figureId,
        runId,
        now);
  }

  Long totalShares(long companyId) {
    return jdbc.queryForObject(
        "SELECT total_shares FROM m_client WHERE id = ?", Long.class, companyId);
  }

  /** Active values of the catalogs migration can resolve, by catalog name. */
  Map<String, List<CodeOption>> catalogs(Collection<String> names) {
    Map<String, List<CodeOption>> catalogs = new HashMap<>();
    named.query(
        """
        SELECT c.code_name, cv.id, cv.code_value, cv.code_description FROM m_code_value cv
        JOIN m_code c ON c.id = cv.code_id WHERE c.code_name IN (:names) AND cv.is_active = true
        ORDER BY cv.id
        """,
        new MapSqlParameterSource("names", names),
        rs -> {
          catalogs
              .computeIfAbsent(rs.getString("code_name"), n -> new ArrayList<>())
              .add(
                  new CodeOption(
                      rs.getLong("id"),
                      rs.getString("code_value"),
                      rs.getString("code_description"),
                      null));
        });
    return catalogs;
  }

  // -------------------------------------------------------------- runs

  boolean liveRunInProgress() {
    Integer count =
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM m_legal_figure_migration_run
            WHERE status = 'PROCESSING' AND dry_run = false
            """,
            Integer.class);
    return count != null && count > 0;
  }

  long insertRun(
      boolean dryRun, String profile, int batchSize, long sourceRows, long userId, Timestamp now) {
    GeneratedKeyHolder key = new GeneratedKeyHolder();
    named.update(
        """
        INSERT INTO m_legal_figure_migration_run
          (status, dry_run, profile_json, batch_size, source_rows, created_by, created_on, updated_on)
        VALUES ('PROCESSING', :dryRun, :profile, :batch, :rows, :user, :now, :now)
        """,
        new MapSqlParameterSource()
            .addValue("dryRun", dryRun)
            .addValue("profile", profile)
            .addValue("batch", batchSize)
            .addValue("rows", sourceRows)
            .addValue("user", userId)
            .addValue("now", now),
        key,
        new String[] {"id"});
    return Objects.requireNonNull(key.getKey()).longValue();
  }

  RunRow run(long id) {
    return jdbc
        .query(
            """
            SELECT r.*, u.id AS user_id, u.username, u.firstname, u.lastname
            FROM m_legal_figure_migration_run r LEFT JOIN m_appuser u ON u.id = r.created_by
            WHERE r.id = ?
            """,
            (rs, n) ->
                new RunRow(
                    rs.getLong("id"),
                    rs.getString("status"),
                    rs.getBoolean("dry_run"),
                    rs.getString("profile_json"),
                    rs.getInt("batch_size"),
                    LegalFigureReadRepository.nullableLong(rs, "company_cursor"),
                    rs.getLong("source_rows"),
                    rs.getTimestamp("created_on"),
                    LegalFigureReadRepository.user(
                        rs, "user_id", "username", "firstname", "lastname"),
                    rs.getTimestamp("completed_on")),
            id)
        .stream()
        .findFirst()
        .orElse(null);
  }

  /**
   * Holds a tenant lock on a dedicated connection while identity transactions commit separately.
   */
  <T> T withMigrationLock(Supplier<T> batch) {
    String sql = "SELECT id FROM m_legal_figure_migration_lock WHERE id = 1 FOR UPDATE NOWAIT";
    try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      connection.setAutoCommit(false);
      try {
        try (var statement = connection.prepareStatement(sql);
            var lock = statement.executeQuery()) {
          if (!lock.next()) {
            throw new IllegalStateException("Legal figure migration lock is missing.");
          }
        } catch (SQLException ex) {
          if ("55P03".equals(ex.getSQLState())
              || ex.getErrorCode() == 3572
              || ex.getErrorCode() == 1205) {
            throw conflict("migration.run.busy", "A migration batch is already processing.");
          }
          throw ex;
        }
        return batch.get();
      } finally {
        connection.rollback(); // Only the row lock lives on this connection.
      }
    } catch (SQLException ex) {
      throw new UncategorizedSQLException("Acquire tenant legal figure migration lock", sql, ex);
    }
  }

  void advance(long id, Long cursor, boolean completed, Timestamp now) {
    jdbc.update(
        """
        UPDATE m_legal_figure_migration_run SET company_cursor = ?, updated_on = ?,
          status = ?, completed_on = ? WHERE id = ?
        """,
        cursor,
        now,
        completed ? "COMPLETED" : "PROCESSING",
        completed ? now : null,
        id);
  }

  // ------------------------------------------------------------- items

  String itemOutcome(long runId, String groupKey) {
    return jdbc
        .queryForList(
            "SELECT outcome FROM m_legal_figure_migration_item WHERE run_id = ? AND group_key = ?",
            String.class,
            runId,
            groupKey)
        .stream()
        .findFirst()
        .orElse(null);
  }

  void insertItem(
      long runId,
      long companyId,
      String groupKey,
      LegalFigureMigration.Outcome outcome,
      LegalFigureMigration.Category category,
      List<String> reasons,
      String personType,
      String roles,
      String maskedRfc,
      String sources,
      int sourceCount,
      Long figureId,
      Timestamp now) {
    jdbc.update(
        """
        INSERT INTO m_legal_figure_migration_item
          (run_id, company_client_id, group_key, outcome, category, reason_codes, person_type, roles,
           masked_rfc, source_refs, source_count, figure_id, created_on)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        runId,
        companyId,
        groupKey,
        outcome.name(),
        category.name(),
        reasons.isEmpty() ? null : truncate(String.join(",", reasons), 1000),
        personType,
        roles,
        maskedRfc,
        truncate(sources, 2000),
        sourceCount,
        figureId,
        now);
  }

  private static String truncate(String value, int max) {
    return value.length() <= max ? value : value.substring(0, max);
  }

  Map<String, Long> counts(long runId) {
    Map<String, Long> counts = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT category, COUNT(*) AS items FROM m_legal_figure_migration_item WHERE run_id = ?
        GROUP BY category ORDER BY category
        """,
        rs -> {
          counts.put(rs.getString("category"), rs.getLong("items"));
        },
        runId);
    return counts;
  }

  /** Processed source rows, merged groups and merged rows of a run. */
  long[] totals(long runId) {
    return jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(source_count), 0) AS processed,
          COALESCE(SUM(CASE WHEN source_count > 1 AND outcome IN ('MIGRATED', 'WOULD_MIGRATE') THEN 1 ELSE 0 END), 0) AS merged_groups,
          COALESCE(SUM(CASE WHEN source_count > 1 AND outcome IN ('MIGRATED', 'WOULD_MIGRATE') THEN source_count - 1 ELSE 0 END), 0) AS merged_rows
        FROM m_legal_figure_migration_item WHERE run_id = ?
        """,
        (rs, n) ->
            new long[] {
              rs.getLong("processed"), rs.getLong("merged_groups"), rs.getLong("merged_rows")
            },
        runId);
  }

  long itemCount(long runId, String category) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_legal_figure_migration_item WHERE run_id = ?"
                + (category == null ? "" : " AND category = ?"),
            Long.class,
            category == null ? new Object[] {runId} : new Object[] {runId, category}));
  }

  List<ItemRow> items(long runId, String category, int offset, int limit) {
    List<Object> parameters = new ArrayList<>(List.of(runId));
    if (category != null) {
      parameters.add(category);
    }
    parameters.add(limit);
    parameters.add(offset);
    return jdbc.query(
        "SELECT * FROM m_legal_figure_migration_item WHERE run_id = ?"
            + (category == null ? "" : " AND category = ?")
            + " ORDER BY id LIMIT ? OFFSET ?",
        (rs, n) ->
            new ItemRow(
                rs.getLong("id"),
                rs.getLong("company_client_id"),
                rs.getString("outcome"),
                rs.getString("category"),
                rs.getString("reason_codes"),
                rs.getString("person_type"),
                rs.getString("roles"),
                rs.getString("masked_rfc"),
                rs.getString("source_refs"),
                rs.getInt("source_count"),
                LegalFigureReadRepository.nullableLong(rs, "figure_id")),
        parameters.toArray());
  }

  // --------------------------------------------------------- readiness

  /** The latest completed live run with its unresolved groups, or {@code null}. */
  Map<String, Object> lastCompletedRun() {
    return jdbc
        .queryForList(
            """
            SELECT r.id, r.completed_on,
              (SELECT COUNT(*) FROM m_legal_figure_migration_item i
                WHERE i.run_id = r.id AND i.outcome = 'QUARANTINED') AS unresolved
            FROM m_legal_figure_migration_run r
            WHERE r.status = 'COMPLETED' AND r.dry_run = false
            ORDER BY r.id DESC LIMIT 1
            """)
        .stream()
        .findFirst()
        .orElse(null);
  }

  /** Enabled roles holding a create or update permission on the datatable. */
  long rolesWithWriteAccess(String table) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            """
            SELECT COUNT(DISTINCT r.id) FROM m_role r
            JOIN m_role_permission rp ON rp.role_id = r.id
            JOIN m_permission p ON p.id = rp.permission_id
            WHERE r.is_disabled = false AND p.code IN (?, ?)
            """,
            Long.class,
            "CREATE_" + table,
            "UPDATE_" + table));
  }

  /** Legal figure event types enabled for external publication in this tenant. */
  long configuredEvents() {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM m_external_event_configuration WHERE enabled = true AND type IN
              ('LegalFigureCreatedBusinessEvent', 'LegalFigureUpdatedBusinessEvent', 'LegalFigureRemovedBusinessEvent')
            """,
            Long.class));
  }

  Boolean monitoringJobActive() {
    return jdbc
        .queryForList("SELECT is_active FROM job WHERE short_name = 'LF_DOCS'", Boolean.class)
        .stream()
        .findFirst()
        .orElse(null);
  }
}
