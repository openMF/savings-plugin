/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.apache.fineract.economicactivity.EconomicActivityViews.CongruenceStatus.*;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.ClassificationViews.IndustryClass;
import org.apache.fineract.classification.ClassificationViews.Occupation;
import org.apache.fineract.classification.IndustryCatalogReadService;
import org.apache.fineract.classification.OccupationCatalogReadService;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class EconomicActivityCatalog {
  private final IndustryCatalogReadService industries;
  private final OccupationCatalogReadService occupations;
  private final JdbcTemplate jdbc;

  record Pair(Occupation occupation, IndustryClass industry) {}

  // A committed catalog risk change must either see the activity in a later rescore or precede
  // the activity's own calculation. Shared locks also keep both factor reads consistent.
  void lockForWrite() {
    jdbc.queryForList(
        "SELECT catalog_type FROM m_classification_catalog_lock ORDER BY catalog_type FOR SHARE",
        String.class);
  }

  Pair proposed(long occupation, String code) {
    if (code == null || !code.matches("[0-9]{6}")) {
      throw invalidClass();
    }
    IndustryClass industry;
    try {
      industry = industries.classByCode(code);
    } catch (AbstractPlatformResourceNotFoundException ex) {
      throw invalidClass();
    }
    if (!industry.active()) {
      throw invalidClass();
    }
    Occupation job;
    try {
      job = occupations.byId(occupation);
    } catch (AbstractPlatformResourceNotFoundException ex) {
      throw invalidOccupation();
    }
    if (!job.active()
        || !jdbc.queryForList(
                """
        SELECT o.id FROM m_occupation o JOIN m_occupation_catalog c ON c.id = o.catalog_id
        WHERE o.id = ? AND c.is_active = true
        """,
                Long.class,
                occupation)
            .contains(occupation)) {
      throw invalidOccupation();
    }
    return new Pair(job, industry);
  }

  Pair existing(EconomicActivityRepository.Activity activity) {
    return activity == null
        ? null
        : new Pair(
            occupations.byId(activity.occupation()),
            industries.classById(activity.industryClass()));
  }

  EconomicActivityViews.Congruence congruence(
      Pair pair, EconomicActivityRepository.Acknowledged ack) {
    if (pair == null) {
      return new EconomicActivityViews.Congruence(NOT_SELECTED, null, false, null, null);
    }
    var sector = pair.industry().path().getFirst();
    var rules =
        jdbc.query(
            """
        SELECT r.industry_sector_id, r.allowed FROM m_occupation_industry_rule r
        JOIN m_occupation o ON o.catalog_id = r.occupation_catalog_id AND o.major_group = r.occupation_major_group
        JOIN m_industry_node s ON s.id = r.industry_sector_id
        JOIN m_industry_node selected ON selected.catalog_id = s.catalog_id
        WHERE o.id = ? AND selected.id = ?
        """,
            (rs, row) -> new Rule(rs.getLong(1), rs.getBoolean(2)),
            pair.occupation().id(),
            sector.id());
    Boolean allowed =
        rules.stream()
            .filter(rule -> rule.sector() == sector.id())
            .map(Rule::allowed)
            .findFirst()
            .orElseGet(() -> rules.stream().anyMatch(Rule::allowed) ? Boolean.FALSE : null);
    boolean confirmed = ack != null && ack.matches(pair.occupation().id(), pair.industry().id());
    return new EconomicActivityViews.Congruence(
        allowed == null ? NO_RULE : allowed ? COMPATIBLE : INCOMPATIBLE,
        allowed,
        confirmed,
        Boolean.FALSE.equals(allowed) ? "error.msg.economic.activity.congruence.review" : null,
        confirmed ? ack.view() : null);
  }

  private record Rule(long sector, boolean allowed) {}

  private static RuntimeException invalidClass() {
    return EconomicActivityErrors.invalid(
        "industryClassCode", "class.invalid", "Select an active six-digit SCIAN class.");
  }

  private static RuntimeException invalidOccupation() {
    return EconomicActivityErrors.invalid(
        "occupationId", "occupation.invalid", "Select an active occupation.");
  }
}
