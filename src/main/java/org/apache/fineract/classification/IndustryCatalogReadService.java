/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.classification.ClassificationViews.CatalogRef;
import org.apache.fineract.classification.ClassificationViews.Children;
import org.apache.fineract.classification.ClassificationViews.IndustryClass;
import org.apache.fineract.classification.ClassificationViews.Node;
import org.apache.fineract.classification.ClassificationViews.PathNode;
import org.apache.fineract.classification.ClassificationViews.SearchResult;
import org.apache.fineract.classification.ClassificationViews.Sector;
import org.apache.fineract.classification.ClassificationViews.SubramaClasses;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** SCIAN reads. Navigation and search serve the active version's active nodes only. */
@Service
@RequiredArgsConstructor
public class IndustryCatalogReadService {
  static final int DEFAULT_LIMIT = 25;
  static final int MAX_LIMIT = 50;
  private static final Family FAMILY = Family.INDUSTRY;
  private static final String[] LEVELS = {"SECTOR", "SUBSECTOR", "RAMA", "SUBRAMA", "CLASE"};
  // Imports guarantee every class has a subrama, rama, subsector and sector.
  private static final String CLASS_SELECT =
      """
      SELECT c.id, c.code, c.name, c.risk_level, c.is_active, cat.code AS catalog_code,
        cat.version AS catalog_version, s.economic_group,
        s.id AS s_id, s.code AS s_code, s.display_code AS s_display, s.name AS s_name,
        ss.id AS ss_id, ss.code AS ss_code, ss.name AS ss_name,
        r.id AS r_id, r.code AS r_code, r.name AS r_name,
        sr.id AS sr_id, sr.code AS sr_code, sr.name AS sr_name
      FROM m_industry_node c
      JOIN m_industry_catalog cat ON cat.id = c.catalog_id
      JOIN m_industry_node sr ON sr.id = c.parent_id
      JOIN m_industry_node r ON r.id = sr.parent_id
      JOIN m_industry_node ss ON ss.id = r.parent_id
      JOIN m_industry_node s ON s.id = ss.parent_id
      WHERE c.level = 'CLASE'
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

  public List<Sector> sectors(Catalog catalog) {
    return cache.get(
        FAMILY,
        catalog,
        "sectors",
        List.of(),
        () ->
            List.copyOf(
                jdbc.query(
                    """
                    SELECT id, code, display_code, name, economic_group FROM m_industry_node
                    WHERE catalog_id = ? AND level = 'SECTOR' AND is_active = true ORDER BY code
                    """,
                    (rs, n) ->
                        new Sector(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5)),
                    catalog.id())));
  }

  public Children children(Catalog catalog, String code) {
    String key = nodeCode(code);
    return cache.get(FAMILY, catalog, "children", List.of(key), () -> loadChildren(catalog, key));
  }

  /** Looks up a class in the currently active version. */
  public IndustryClass classByCode(String code) {
    return classByCode(activeCatalog(), code);
  }

  public IndustryClass classByCode(Catalog catalog, String code) {
    if (code == null || !code.matches("[0-9]{6}")) {
      throw ClassificationErrors.invalid(
          "code", "industry.class.code.invalid", "A SCIAN class code has six digits.");
    }
    return cache.get(
        FAMILY,
        catalog,
        "class",
        List.of(code),
        () ->
            jdbc
                .query(
                    CLASS_SELECT + " AND c.catalog_id = ? AND c.code = ?",
                    IndustryCatalogReadService::industryClass,
                    catalog.id(),
                    code)
                .stream()
                .findFirst()
                .orElseThrow(IndustryCatalogReadService::classNotFound));
  }

  /** Looks a class up by the id a record stored; it may belong to any imported version. */
  public IndustryClass classById(long id) {
    return jdbc
        .query(CLASS_SELECT + " AND c.id = ?", IndustryCatalogReadService::industryClass, id)
        .stream()
        .findFirst()
        .orElseThrow(IndustryCatalogReadService::classNotFound);
  }

  /**
   * An all-digit query matches class codes by prefix, in code order, so an exact code comes first.
   * Any other query matches class names containing every word, ignoring accents and case; exact
   * names rank first, then names starting with the query, then names with a word starting with it.
   */
  public SearchResult<IndustryClass> search(Catalog catalog, String query, int limit) {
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
              CLASS_SELECT
                  + " AND c.catalog_id = ? AND c.is_active = true AND "
                  + search.where("c", args)
                  + " ORDER BY "
                  + search.orderBy("c", args)
                  + " LIMIT ?";
          args.add(search.limit() + 1);
          var items = jdbc.query(sql, IndustryCatalogReadService::industryClass, args.toArray());
          return search.result(ref(catalog), items);
        });
  }

  private Children loadChildren(Catalog catalog, String code) {
    PathNode parent =
        jdbc
            .query(
                """
                SELECT id, level, code, display_code, name FROM m_industry_node
                WHERE catalog_id = ? AND code = ? AND is_active = true
                """,
                (rs, n) ->
                    new PathNode(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5)),
                catalog.id(),
                code)
            .stream()
            .findFirst()
            .orElseThrow(
                () ->
                    new ClassificationErrors.NotFound(
                        "industry.node.not.found", "No active SCIAN node has this code."));
    String childLevel = LEVELS[List.of(LEVELS).indexOf(parent.level()) + 1];
    if (!"RAMA".equals(parent.level())) {
      var nodes =
          jdbc.query(
              """
              SELECT id, code, level, name, risk_level FROM m_industry_node
              WHERE parent_id = ? AND is_active = true ORDER BY code
              """,
              (rs, n) -> node(rs, 1),
              parent.id());
      return new Children(ref(catalog), parent, childLevel, List.copyOf(nodes), List.of());
    }
    Map<Long, SubramaClasses> groups = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT sr.id, sr.code, sr.level, sr.name, sr.risk_level,
          c.id, c.code, c.level, c.name, c.risk_level
        FROM m_industry_node sr JOIN m_industry_node c ON c.parent_id = sr.id AND c.is_active = true
        WHERE sr.parent_id = ? AND sr.is_active = true ORDER BY sr.code, c.code
        """,
        rs -> {
          long subrama = rs.getLong(1);
          SubramaClasses group = groups.get(subrama);
          if (group == null) {
            group = new SubramaClasses(node(rs, 1), new ArrayList<>());
            groups.put(subrama, group);
          }
          group.classes().add(node(rs, 6));
        },
        parent.id());
    var subramas =
        groups.values().stream()
            .map(g -> new SubramaClasses(g.subrama(), List.copyOf(g.classes())))
            .toList();
    return new Children(ref(catalog), parent, childLevel, List.of(), subramas);
  }

  /** Accepts a sector code or range (31, 31-33, 31–33) or a 3 to 5 digit node code. */
  private static String nodeCode(String code) {
    if (code != null && code.matches("[0-9]{6}")) {
      throw ClassificationErrors.invalid(
          "code", "industry.node.has.no.children", "A SCIAN class has no children.");
    }
    if (code == null || !code.matches("[0-9]{2}(?:[-–][0-9]{2})?|[0-9]{3,5}")) {
      throw ClassificationErrors.invalid(
          "code", "industry.node.code.invalid", "Use a SCIAN sector, subsector, rama or subrama.");
    }
    return code.length() > 2 && !Character.isDigit(code.charAt(2)) ? code.substring(0, 2) : code;
  }

  private static Node node(ResultSet rs, int from) throws SQLException {
    String level = rs.getString(from + 2);
    String risk = rs.getString(from + 4);
    boolean isClass = "CLASE".equals(level);
    return new Node(
        rs.getLong(from),
        rs.getString(from + 1),
        level,
        rs.getString(from + 3),
        isClass ? RiskLevel.effective(risk) : null,
        isClass ? risk != null : null);
  }

  private static IndustryClass industryClass(ResultSet rs, int n) throws SQLException {
    String risk = rs.getString("risk_level");
    return new IndustryClass(
        rs.getLong("id"),
        rs.getString("code"),
        rs.getString("name"),
        rs.getString("economic_group"),
        RiskLevel.effective(risk),
        risk != null,
        rs.getBoolean("is_active"),
        new CatalogRef(rs.getString("catalog_code"), rs.getString("catalog_version")),
        List.of(
            new PathNode(
                rs.getLong("s_id"),
                "SECTOR",
                rs.getString("s_code"),
                rs.getString("s_display"),
                rs.getString("s_name")),
            path(rs, "ss", "SUBSECTOR"),
            path(rs, "r", "RAMA"),
            path(rs, "sr", "SUBRAMA")));
  }

  private static PathNode path(ResultSet rs, String alias, String level) throws SQLException {
    String code = rs.getString(alias + "_code");
    return new PathNode(
        rs.getLong(alias + "_id"), level, code, code, rs.getString(alias + "_name"));
  }

  private static ClassificationErrors.NotFound classNotFound() {
    return new ClassificationErrors.NotFound(
        "industry.class.not.found", "No SCIAN class has this code or id.");
  }

  static CatalogRef ref(Catalog catalog) {
    return new CatalogRef(catalog.code(), catalog.version());
  }
}
