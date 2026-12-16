/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.legalfigure.LegalFigureEconomicCatalog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * WEB-1572 shareholding validation against the tenant's catalogs: an id is selectable when it is an
 * active entry of the active catalog version. The tenant-routed JdbcTemplate keeps every lookup
 * inside the caller's tenant database.
 */
@Component
@RequiredArgsConstructor
public class ClassificationLegalFigureCatalog implements LegalFigureEconomicCatalog {
  private final JdbcTemplate jdbc;

  @Override
  public boolean isActiveScianClass(long id) {
    return exists(
        """
        SELECT COUNT(*) FROM m_industry_node n JOIN m_industry_catalog c ON c.id = n.catalog_id
        WHERE n.id = ? AND n.level = 'CLASE' AND n.is_active = true AND c.is_active = true
        """,
        id);
  }

  @Override
  public boolean isActiveSincoOccupation(long id) {
    return exists(
        """
        SELECT COUNT(*) FROM m_occupation o JOIN m_occupation_catalog c ON c.id = o.catalog_id
        WHERE o.id = ? AND o.is_active = true AND c.is_active = true
        """,
        id);
  }

  @Override
  public boolean isAvailable() {
    return exists(
            """
            SELECT COUNT(*) FROM m_industry_catalog c WHERE c.is_active = true AND EXISTS (
              SELECT 1 FROM m_industry_node n
              WHERE n.catalog_id = c.id AND n.level = 'CLASE' AND n.is_active = true)
            """)
        && exists(
            """
            SELECT COUNT(*) FROM m_occupation_catalog c WHERE c.is_active = true AND EXISTS (
              SELECT 1 FROM m_occupation o WHERE o.catalog_id = c.id AND o.is_active = true)
            """);
  }

  private boolean exists(String sql, Object... args) {
    Long count = jdbc.queryForObject(sql, Long.class, args);
    return count != null && count > 0;
  }
}
