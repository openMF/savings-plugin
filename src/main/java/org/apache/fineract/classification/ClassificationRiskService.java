/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.classification.ClassificationCatalogStore.RiskChange;
import org.apache.fineract.classification.ClassificationViews.CatalogRef;
import org.apache.fineract.classification.ClassificationViews.IndustryRules;
import org.apache.fineract.classification.ClassificationViews.MajorGroupRules;
import org.apache.fineract.classification.ClassificationViews.SectorRule;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Compliance maintenance of risk levels and occupation major group to sector rules. Writes run as
 * native commands (permission check, optional maker-checker, m_portfolio_command_source audit) and
 * apply to the active catalog versions.
 */
@Service
@RequiredArgsConstructor
public class ClassificationRiskService {
  static final String INDUSTRY_CLASS_RISK = "INDUSTRY_CLASS_RISK";
  static final String OCCUPATION_RISK = "OCCUPATION_RISK";
  static final String OCCUPATION_INDUSTRY_RULE = "OCCUPATION_INDUSTRY_RULE";
  static final int MAX_RULES = 50;

  private final JdbcTemplate jdbc;
  private final ClassificationCatalogStore store;
  private final PlatformSecurityContext context;

  record Entry(long id, String code, long catalogId, String risk) {}

  // ------------------------------------------------------------------ input

  /** Validates a risk-level body and returns its canonical command JSON. */
  static String riskJson(String json) {
    JsonObject body = object(json);
    if (body.size() != 1 || !body.has("riskLevel")) {
      throw ClassificationErrors.invalid(
          "riskLevel", "risk.level.invalid", "The body must contain only riskLevel.");
    }
    var canonical = new JsonObject();
    canonical.addProperty("riskLevel", riskLevel(body.get("riskLevel")).name());
    return canonical.toString();
  }

  /** Validates a rules body for a major group and returns its canonical command JSON. */
  static String rulesJson(String majorGroup, String json) {
    if (majorGroup == null || !majorGroup.matches("[0-9]")) {
      throw ClassificationErrors.invalid(
          "majorGroup", "occupation.major.group.invalid", "A SINCO major group is one digit.");
    }
    JsonObject body = object(json);
    if (body.size() != 1 || !body.has("rules") || !body.get("rules").isJsonArray()) {
      throw ClassificationErrors.invalid(
          "rules", "occupation.rules.invalid", "The body must contain only a rules array.");
    }
    JsonArray rules = body.getAsJsonArray("rules");
    if (rules.size() > MAX_RULES) {
      throw ClassificationErrors.invalid(
          "rules", "occupation.rules.invalid", "At most " + MAX_RULES + " rules are allowed.");
    }
    var canonical = new JsonArray();
    Set<String> sectors = new LinkedHashSet<>();
    for (JsonElement element : rules) {
      if (!element.isJsonObject()) {
        throw ClassificationErrors.invalid(
            "rules", "occupation.rules.invalid", "Each rule is an object.");
      }
      JsonObject rule = element.getAsJsonObject();
      JsonElement sector = rule.get("sectorCode");
      JsonElement allowed = rule.get("allowed");
      if (rule.size() != 2
          || !isString(sector)
          || !sector.getAsString().matches("[0-9]{2}(?:[-–][0-9]{2})?")
          || allowed == null
          || !allowed.isJsonPrimitive()
          || !allowed.getAsJsonPrimitive().isBoolean()) {
        throw ClassificationErrors.invalid(
            "rules",
            "occupation.rules.invalid",
            "Each rule has a sectorCode such as 21 or 31-33 and an allowed boolean.");
      }
      String code = sector.getAsString().substring(0, 2);
      if (!sectors.add(code)) {
        throw ClassificationErrors.invalid(
            "rules", "occupation.rules.duplicate.sector", "Each sector may appear only once.");
      }
      var item = new JsonObject();
      item.addProperty("sectorCode", code);
      item.addProperty("allowed", allowed.getAsBoolean());
      canonical.add(item);
    }
    var result = new JsonObject();
    result.addProperty("majorGroup", majorGroup);
    result.add("rules", canonical);
    return result.toString();
  }

  /** The id of an entry of the family's active version, for the command's resource id. */
  long activeEntryId(Family family, String code) {
    if (code == null || !code.matches("[0-9]{" + family.entryCodeLength + "}")) {
      throw ClassificationErrors.invalid(
          "code",
          "risk.code.invalid",
          "Use a " + family.entryCodeLength + "-digit " + family.catalogCode + " code.");
    }
    Catalog catalog =
        store.active(family).orElseThrow(() -> ClassificationErrors.unavailable(family));
    return jdbc
        .query(
            "SELECT e.id FROM "
                + family.entryTable
                + " e WHERE e.catalog_id = ? AND e.code = ? AND "
                + family.selectable(),
            (rs, n) -> rs.getLong(1),
            catalog.id(),
            code)
        .stream()
        .findFirst()
        .orElseThrow(() -> entryNotFound(family));
  }

  // ------------------------------------------------------------------ commands

  @Transactional
  public CommandProcessingResult updateRisk(Family family, long entryId, String json) {
    RiskLevel level = RiskLevel.valueOf(object(riskJson(json)).get("riskLevel").getAsString());
    long userId = context.authenticatedUser().getId();
    store.lock(family);
    Entry entry =
        jdbc
            .query(
                "SELECT e.id, e.code, e.catalog_id, e.risk_level FROM "
                    + family.entryTable
                    + " e WHERE e.id = ? AND "
                    + family.selectable(),
                (rs, n) ->
                    new Entry(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4)),
                entryId)
            .stream()
            .findFirst()
            .orElseThrow(() -> entryNotFound(family));
    Map<String, Object> changes = new LinkedHashMap<>();
    if (!level.name().equals(entry.risk())) {
      jdbc.update(
          "UPDATE " + family.entryTable + " SET risk_level = ? WHERE id = ?",
          level.name(),
          entry.id());
      RiskLevel previous = RiskLevel.effective(entry.risk());
      Catalog catalog = catalogById(family, entry.catalogId());
      if (previous != level) {
        store.logRiskChanges(
            family,
            catalog,
            List.of(new RiskChange(entry.id(), entry.code(), previous, level)),
            null,
            userId);
        changes.put("previousRiskLevel", previous.name());
      }
      changes.put("riskLevel", level.name());
      store.touch(family, catalog.id());
    }
    return new CommandProcessingResultBuilder().withEntityId(entry.id()).with(changes).build();
  }

  @Transactional
  public CommandProcessingResult replaceRules(String json) {
    // Revalidate: a maker-checker approval replays the stored JSON later.
    JsonObject submitted = object(json);
    JsonElement group = submitted.remove("majorGroup");
    String majorGroup = isString(group) ? group.getAsString() : null;
    JsonObject body = object(rulesJson(majorGroup, submitted.toString()));
    long userId = context.authenticatedUser().getId();
    store.lock(Family.OCCUPATION);
    Catalog occupations =
        store
            .active(Family.OCCUPATION)
            .orElseThrow(() -> ClassificationErrors.unavailable(Family.OCCUPATION));
    Catalog industry =
        store
            .active(Family.INDUSTRY)
            .orElseThrow(() -> ClassificationErrors.unavailable(Family.INDUSTRY));
    Integer occupationsInGroup =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_occupation WHERE catalog_id = ? AND major_group = ? AND is_active = true",
            Integer.class,
            occupations.id(),
            majorGroup);
    if (occupationsInGroup == null || occupationsInGroup == 0) {
      throw ClassificationErrors.invalid(
          "majorGroup",
          "occupation.major.group.not.found",
          "The active SINCO version has no occupation in this major group.");
    }
    Map<String, Long> sectors = new HashMap<>();
    jdbc.query(
        "SELECT code, id FROM m_industry_node WHERE catalog_id = ? AND level = 'SECTOR' AND is_active = true",
        rs -> {
          sectors.put(rs.getString(1), rs.getLong(2));
        },
        industry.id());
    var now = Timestamp.valueOf(DateUtils.getAuditLocalDateTime());
    List<Object[]> rows = new ArrayList<>();
    for (JsonElement element : body.getAsJsonArray("rules")) {
      JsonObject rule = element.getAsJsonObject();
      Long sectorId = sectors.get(rule.get("sectorCode").getAsString());
      if (sectorId == null) {
        throw ClassificationErrors.invalid(
            "rules",
            "occupation.rules.sector.not.found",
            "Each sectorCode must be an active sector of the active SCIAN version.");
      }
      rows.add(
          new Object[] {
            occupations.id(), majorGroup, sectorId, rule.get("allowed").getAsBoolean(), userId, now
          });
    }
    int removed =
        jdbc.update(
            """
            DELETE FROM m_occupation_industry_rule WHERE occupation_catalog_id = ?
              AND occupation_major_group = ?
              AND industry_sector_id IN (SELECT id FROM m_industry_node WHERE catalog_id = ? AND level = 'SECTOR')
            """,
            occupations.id(),
            majorGroup,
            industry.id());
    if (!rows.isEmpty()) {
      jdbc.batchUpdate(
          """
          INSERT INTO m_occupation_industry_rule (occupation_catalog_id, occupation_major_group,
            industry_sector_id, allowed, updated_by, updated_on) VALUES (?, ?, ?, ?, ?, ?)
          """,
          rows);
    }
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("majorGroup", majorGroup);
    changes.put("removedRules", removed);
    changes.put("rules", rows.size());
    return new CommandProcessingResultBuilder()
        .withEntityId(occupations.id())
        .withSubEntityId(Long.parseLong(majorGroup))
        .with(changes)
        .build();
  }

  // ------------------------------------------------------------------ reads

  public IndustryRules rules() {
    Catalog occupations =
        store
            .active(Family.OCCUPATION)
            .orElseThrow(() -> ClassificationErrors.unavailable(Family.OCCUPATION));
    Catalog industry =
        store
            .active(Family.INDUSTRY)
            .orElseThrow(() -> ClassificationErrors.unavailable(Family.INDUSTRY));
    Map<String, List<SectorRule>> groups = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT r.occupation_major_group, s.code, s.display_code, s.name, r.allowed
        FROM m_occupation_industry_rule r JOIN m_industry_node s ON s.id = r.industry_sector_id
        WHERE r.occupation_catalog_id = ? AND s.catalog_id = ?
        ORDER BY r.occupation_major_group, s.code
        """,
        rs -> {
          groups
              .computeIfAbsent(rs.getString(1).strip(), g -> new ArrayList<>())
              .add(
                  new SectorRule(
                      rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)));
        },
        occupations.id(),
        industry.id());
    return new IndustryRules(
        new CatalogRef(occupations.code(), occupations.version()),
        new CatalogRef(industry.code(), industry.version()),
        groups.entrySet().stream()
            .map(e -> new MajorGroupRules(e.getKey(), List.copyOf(e.getValue())))
            .toList());
  }

  // ------------------------------------------------------------------ helpers

  private Catalog catalogById(Family family, long id) {
    return jdbc.query(
            "SELECT id, code, version, is_active, revision FROM "
                + family.catalogTable
                + " WHERE id = ?",
            (rs, n) ->
                new Catalog(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getBoolean(4),
                    rs.getLong(5)),
            id)
        .getFirst();
  }

  private static RiskLevel riskLevel(JsonElement value) {
    if (!isString(value)) {
      throw ClassificationErrors.invalid(
          "riskLevel", "risk.level.invalid", "riskLevel must be LOW, MEDIUM or HIGH.");
    }
    return RiskLevel.parse(value.getAsString())
        .orElseThrow(
            () ->
                ClassificationErrors.invalid(
                    "riskLevel", "risk.level.invalid", "riskLevel must be LOW, MEDIUM or HIGH."));
  }

  private static boolean isString(JsonElement value) {
    return value instanceof JsonPrimitive primitive && primitive.isString();
  }

  private static JsonObject object(String json) {
    try {
      JsonElement parsed = json == null ? null : JsonParser.parseString(json);
      if (parsed != null && parsed.isJsonObject()) {
        return parsed.getAsJsonObject();
      }
    } catch (JsonParseException e) {
      // Reported below without echoing the body.
    }
    throw ClassificationErrors.invalid("body", "body.invalid", "The body must be a JSON object.");
  }

  private static ClassificationErrors.NotFound entryNotFound(Family family) {
    return family == Family.INDUSTRY
        ? new ClassificationErrors.NotFound(
            "industry.class.not.found", "No SCIAN class has this code or id.")
        : new ClassificationErrors.NotFound(
            "occupation.not.found", "No SINCO occupation has this code or id.");
  }
}
