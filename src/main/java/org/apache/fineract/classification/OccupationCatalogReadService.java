/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.classification.ClassificationViews.CatalogRef;
import org.apache.fineract.classification.ClassificationViews.Occupation;
import org.apache.fineract.classification.ClassificationViews.SearchResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** SINCO reads. Search serves the active version's active occupations only. */
@Service
@RequiredArgsConstructor
public class OccupationCatalogReadService {
  static final int DEFAULT_LIMIT = 20;
  private static final Family FAMILY = Family.OCCUPATION;
  private static final String SELECT =
      """
      SELECT o.id, o.code, o.name, o.major_group, o.risk_level, o.is_active,
        cat.code AS catalog_code, cat.version AS catalog_version
      FROM m_occupation o JOIN m_occupation_catalog cat ON cat.id = o.catalog_id
      """;

  private final JdbcTemplate jdbc;
  private final ClassificationCatalogStore store;
  private final ClassificationCache cache;

  public Catalog activeCatalog() {
    return store.active(FAMILY).orElseThrow(() -> ClassificationErrors.unavailable(FAMILY));
  }

  public ClassificationViews.Metadata metadata() {
    return store.metadata(FAMILY);
  }

  /** Same matching and ranking as the SCIAN class search, over four-digit SINCO codes. */
  public SearchResult<Occupation> search(Catalog catalog, String query, int limit) {
    var search = ClassificationSearch.of(query, limit, FAMILY.entryCodeLength);
    return cache.get(
        FAMILY,
        catalog,
        "search",
        List.of(search.normalized(), search.limit()),
        () -> {
          List<Object> args = new ArrayList<>();
          args.add(catalog.id());
          String sql =
              SELECT
                  + " WHERE o.catalog_id = ? AND o.is_active = true AND "
                  + search.where("o", args)
                  + " ORDER BY "
                  + search.orderBy("o", args)
                  + " LIMIT ?";
          args.add(search.limit() + 1);
          var items = jdbc.query(sql, OccupationCatalogReadService::occupation, args.toArray());
          return search.result(new CatalogRef(catalog.code(), catalog.version()), items);
        });
  }

  /** Looks an occupation up by the id a record stored; it may belong to any imported version. */
  public Occupation byId(long id) {
    return jdbc
        .query(SELECT + " WHERE o.id = ?", OccupationCatalogReadService::occupation, id)
        .stream()
        .findFirst()
        .orElseThrow(
            () ->
                new ClassificationErrors.NotFound(
                    "occupation.not.found", "No SINCO occupation has this id."));
  }

  private static Occupation occupation(ResultSet rs, int n) throws SQLException {
    String risk = rs.getString("risk_level");
    return new Occupation(
        rs.getLong("id"),
        rs.getString("code"),
        rs.getString("name"),
        rs.getString("major_group").strip(),
        RiskLevel.effective(risk),
        risk != null,
        rs.getBoolean("is_active"),
        new CatalogRef(rs.getString("catalog_code"), rs.getString("catalog_version")));
  }
}
