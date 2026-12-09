/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GeoCatalogImportService {
  private static final int BATCH_SIZE = 500;
  // Source state IDs follow the INEGI order, whereas native STATE code order does not.
  private static final Map<String, String> STATE_CODES =
      Map.ofEntries(
          Map.entry("01", "AGU"),
          Map.entry("02", "BCN"),
          Map.entry("03", "BCS"),
          Map.entry("04", "CAM"),
          Map.entry("05", "COA"),
          Map.entry("06", "COL"),
          Map.entry("07", "CHP"),
          Map.entry("08", "CHH"),
          Map.entry("09", "CDMX"),
          Map.entry("10", "DUR"),
          Map.entry("11", "GUA"),
          Map.entry("12", "GRO"),
          Map.entry("13", "HID"),
          Map.entry("14", "JAL"),
          Map.entry("15", "MEX"),
          Map.entry("16", "MIC"),
          Map.entry("17", "MOR"),
          Map.entry("18", "NAY"),
          Map.entry("19", "NLE"),
          Map.entry("20", "OAX"),
          Map.entry("21", "PUE"),
          Map.entry("22", "QUE"),
          Map.entry("23", "ROO"),
          Map.entry("24", "SLP"),
          Map.entry("25", "SIN"),
          Map.entry("26", "SON"),
          Map.entry("27", "TAB"),
          Map.entry("28", "TAM"),
          Map.entry("29", "TLA"),
          Map.entry("30", "VER"),
          Map.entry("31", "YUC"),
          Map.entry("32", "ZAC"));

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate namedJdbc;

  public record Counts(
      long countries,
      long states,
      long municipalities,
      long cities,
      long settlements,
      long postalCodes) {}

  public record Failure(long row, String reason) {}

  public record Result(
      long inputRows,
      long validRows,
      long insertedRecords,
      long updatedRecords,
      long rejectedRecords,
      Counts catalogCounts,
      List<Failure> validationFailures) {}

  @Transactional
  public Result importMexico(InputStream input) {
    // A tenant-scoped database lock serializes imports across application instances.
    jdbc.queryForObject(
        "SELECT catalog_revision FROM m_geo_country WHERE id = 'MX' FOR UPDATE", Long.class);
    Map<String, Integer> stateMapping = new HashMap<>();
    jdbc.query(
        """
        SELECT cv.code_value, cv.id FROM m_code_value cv JOIN m_code c ON c.id = cv.code_id
        WHERE c.code_name = 'STATE' AND cv.is_active = true
        """,
        rs -> {
          stateMapping.put(rs.getString(1), rs.getInt(2));
        });
    var job = new ImportJob(stateMapping);
    long inputRows = GeoCatalogCsv.read(input, job::accept);
    job.flush();
    if (count(
            """
        SELECT COUNT(*) FROM m_geo_settlement s JOIN m_geo_settlement_import i ON i.id = s.id
        WHERE s.city_id <> i.city_id OR s.postal_code <> i.postal_code
        """)
        != 0) {
      throw new GeoCatalogCsv.Invalid(inputRows, "existing-settlement-relationship-changed");
    }
    job.inserted +=
        jdbc.update(
            """
        INSERT INTO m_geo_settlement (id, city_id, name, settlement_type, postal_code)
        SELECT i.id, i.city_id, i.name, i.settlement_type, i.postal_code
        FROM m_geo_settlement_import i LEFT JOIN m_geo_settlement s ON s.id = i.id WHERE s.id IS NULL
        """);
    job.updated +=
        jdbc.update(
            """
        UPDATE m_geo_settlement SET
          name = (SELECT i.name FROM m_geo_settlement_import i WHERE i.id = m_geo_settlement.id),
          settlement_type = (SELECT i.settlement_type FROM m_geo_settlement_import i WHERE i.id = m_geo_settlement.id)
        WHERE EXISTS (SELECT 1 FROM m_geo_settlement_import i WHERE i.id = m_geo_settlement.id
          AND (i.name <> m_geo_settlement.name OR i.settlement_type <> m_geo_settlement.settlement_type))
        """);
    if (count(
            """
        SELECT COUNT(*) FROM (
          SELECT s.postal_code FROM m_geo_settlement s JOIN m_geo_city c ON c.id = s.city_id
          GROUP BY s.postal_code HAVING COUNT(DISTINCT c.municipality_id) > 1
        ) conflicting_postal_codes
        """)
        != 0) {
      throw new GeoCatalogCsv.Invalid(inputRows, "postal-code-municipality-conflict");
    }
    jdbc.update(
        """
        UPDATE m_geo_municipality SET representative_postal_code =
          (SELECT MIN(s.postal_code) FROM m_geo_city c JOIN m_geo_settlement s ON s.city_id = c.id
           WHERE c.municipality_id = m_geo_municipality.id)
        """);
    jdbc.update("DELETE FROM m_geo_settlement_import");
    jdbc.update("UPDATE m_geo_country SET catalog_revision = catalog_revision + 1 WHERE id = 'MX'");
    return new Result(inputRows, inputRows, job.inserted, job.updated, 0, counts(), List.of());
  }

  Counts counts() {
    return new Counts(
        1,
        count("SELECT COUNT(*) FROM m_geo_state"),
        count("SELECT COUNT(*) FROM m_geo_municipality"),
        count("SELECT COUNT(*) FROM m_geo_city"),
        count("SELECT COUNT(*) FROM m_geo_settlement"),
        count("SELECT COUNT(DISTINCT postal_code) FROM m_geo_settlement"));
  }

  private long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  private record Place(String parent, String name) {}

  private record Settlement(String id, String city, String name, String type, String postalCode) {}

  private class ImportJob {
    private final Map<String, Integer> stateMapping;
    private final Map<String, String> states = new HashMap<>();
    private final Map<String, Place> municipalities = new HashMap<>();
    private final Map<String, Place> cities = new HashMap<>();
    private final Map<String, Settlement> batch = new LinkedHashMap<>();
    private long inserted;
    private long updated;
    private long row;

    ImportJob(Map<String, Integer> stateMapping) {
      this.stateMapping = stateMapping;
    }

    void accept(GeoCatalogCsv.Row item) {
      row++;
      if (first(states, item.stateId(), item.state())) {
        syncState(item);
      }
      if (first(
          municipalities, item.municipalityId(), new Place(item.stateId(), item.municipality()))) {
        syncPlace(
            "municipality",
            "state_id",
            item.municipalityId(),
            new Place(item.stateId(), item.municipality()));
      }
      if (first(cities, item.cityId(), new Place(item.municipalityId(), item.city()))) {
        syncPlace(
            "city",
            "municipality_id",
            item.cityId(),
            new Place(item.municipalityId(), item.city()));
      }
      first(
          batch,
          item.settlementId(),
          new Settlement(
              item.settlementId(),
              item.cityId(),
              item.settlement(),
              item.type(),
              item.postalCode()));
      if (batch.size() == BATCH_SIZE) {
        flush();
      }
    }

    private <T> boolean first(Map<String, T> entries, String id, T value) {
      T existing = entries.putIfAbsent(id, value);
      if (existing != null && !existing.equals(value)) {
        throw new GeoCatalogCsv.Invalid(row, "conflicting-duplicate-id");
      }
      return existing == null;
    }

    private void syncState(GeoCatalogCsv.Row item) {
      String stateCode = STATE_CODES.get(item.stateId());
      if (stateCode == null) {
        throw new GeoCatalogCsv.Invalid(row, "unknown-state-id");
      }
      Integer code = stateMapping.get(stateCode);
      if (code == null) {
        throw new GeoCatalogCsv.Invalid(row, "missing-native-state-mapping");
      }
      List<Integer> exists =
          jdbc.query(
              "SELECT state_code_value_id FROM m_geo_state WHERE id = ?",
              (rs, n) -> rs.getInt(1),
              item.stateId());
      if (exists.isEmpty()) {
        inserted +=
            jdbc.update(
                "INSERT INTO m_geo_state (id, country_id, name, state_code_value_id) VALUES (?, 'MX', ?, ?)",
                item.stateId(),
                item.state(),
                code);
      } else {
        updated +=
            jdbc.update(
                """
            UPDATE m_geo_state SET name = ?, state_code_value_id = ? WHERE id = ?
              AND (name <> ? OR state_code_value_id IS NULL OR state_code_value_id <> ?)
            """,
                item.state(),
                code,
                item.stateId(),
                item.state(),
                code);
      }
    }

    private void syncPlace(String table, String parentColumn, String id, Place value) {
      // Identifiers are fixed by the two calls in accept; only row values are bound.
      String relation = "m_geo_" + table;
      List<Place> existing =
          jdbc.query(
              "SELECT " + parentColumn + ", name FROM " + relation + " WHERE id = ?",
              (rs, n) -> new Place(rs.getString(1), rs.getString(2)),
              id);
      boolean municipality = table.equals("municipality");
      if (existing.isEmpty()) {
        if (municipality) {
          inserted +=
              jdbc.update(
                  "INSERT INTO m_geo_municipality (id, state_id, name, name_search) VALUES (?,?,?,?)",
                  id,
                  value.parent(),
                  value.name(),
                  GeoNames.search(value.name()));
        } else {
          inserted +=
              jdbc.update(
                  "INSERT INTO m_geo_city (id, municipality_id, name) VALUES (?,?,?)",
                  id,
                  value.parent(),
                  value.name());
        }
      } else {
        Place original = existing.getFirst();
        if (!value.parent().equals(original.parent())) {
          throw new GeoCatalogCsv.Invalid(row, "existing-geographic-relationship-changed");
        }
        if (!value.name().equals(original.name())) {
          updated +=
              municipality
                  ? jdbc.update(
                      "UPDATE m_geo_municipality SET name = ?, name_search = ? WHERE id = ?",
                      value.name(),
                      GeoNames.search(value.name()),
                      id)
                  : jdbc.update("UPDATE m_geo_city SET name = ? WHERE id = ?", value.name(), id);
        }
      }
    }

    void flush() {
      if (batch.isEmpty()) {
        return;
      }
      namedJdbc.query(
          """
          SELECT id, city_id, name, settlement_type, postal_code FROM m_geo_settlement_import
          WHERE id IN (:ids)
          """,
          Map.of("ids", batch.keySet()),
          rs -> {
            var existing =
                new Settlement(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5));
            if (!existing.equals(batch.remove(existing.id()))) {
              throw new GeoCatalogCsv.Invalid(row, "conflicting-duplicate-id");
            }
          });
      List<Object[]> args = new ArrayList<>(batch.size());
      batch
          .values()
          .forEach(
              s -> args.add(new Object[] {s.id(), s.city(), s.name(), s.type(), s.postalCode()}));
      jdbc.batchUpdate(
          """
          INSERT INTO m_geo_settlement_import (id, city_id, name, settlement_type, postal_code) VALUES (?,?,?,?,?)
          """,
          args);
      batch.clear();
    }
  }
}
