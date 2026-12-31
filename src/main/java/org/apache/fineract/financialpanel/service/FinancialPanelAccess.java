/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.util.List;
import java.util.Map;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.SectionAccess;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Section permissions. READ_FINANCIAL_PANEL opens the panel; prospects need READ_PROSPECT (credit
 * prospects also READ_LOAN), credits READ_LOAN, and collections READ_LOAN plus READ_AUDIT because
 * their aging and timeline come from the Mifos X audit log. ALL_FUNCTIONS and ALL_FUNCTIONS_READ
 * grant every read, as in Fineract.
 */
record FinancialPanelAccess(boolean prospects, boolean loans, boolean audit) {

  static final String PANEL = "FINANCIAL_PANEL";
  static final String PROSPECT = "PROSPECT";
  static final String LOAN = "LOAN";
  static final String AUDIT = "AUDIT";

  static FinancialPanelAccess of(final AppUser user) {
    user.validateHasReadPermission(PANEL);
    return new FinancialPanelAccess(
        canRead(user, PROSPECT), canRead(user, LOAN), canRead(user, AUDIT));
  }

  static boolean canRead(final AppUser user, final String resource) {
    return !user.hasNotPermissionForAnyOf(
        "ALL_FUNCTIONS", "ALL_FUNCTIONS_READ", "READ_" + resource);
  }

  /** The user's hierarchy prefix ending in '%'. */
  static String hierarchy(final AppUser user) {
    return user.getOffice().getHierarchy() + "%";
  }

  /**
   * A branch outside the user's office hierarchy is refused, whether or not it exists, so the
   * response never reveals another hierarchy's offices.
   */
  static void requireOffice(
      final NamedParameterJdbcTemplate jdbcTemplate,
      final Long officeId,
      final String officeHierarchy) {
    if (officeId == null) {
      return;
    }
    final Integer visible =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_office o WHERE o.id = :id"
                + " AND o.hierarchy LIKE :officeHierarchy",
            Map.of("id", officeId, "officeHierarchy", officeHierarchy),
            Integer.class);
    if (visible == null || visible == 0) {
      throw new NoAuthorizationException(
          "The branch filter is outside the user's office hierarchy.");
    }
  }

  boolean section(final FinancialPanelSection section) {
    return switch (section) {
      case PROSPECTS -> prospects;
      case CREDITS -> loans;
      case COLLECTIONS -> loans && audit;
    };
  }

  /** Credit applications still in registration or verification need both permissions. */
  boolean creditProspects() {
    return prospects && loans;
  }

  boolean any() {
    return prospects || loans;
  }

  void require(final FinancialPanelSection section) {
    if (!section(section)) {
      throw new NoAuthorizationException(
          "User has no authority to read the "
              + section.name()
              + " section of the financial panel");
    }
  }

  List<SectionAccess> describe() {
    return List.of(
        new SectionAccess(
            FinancialPanelSection.PROSPECTS.name(),
            prospects,
            List.of("READ_PROSPECT", "READ_LOAN (credit prospects)")),
        new SectionAccess(FinancialPanelSection.CREDITS.name(), loans, List.of("READ_LOAN")),
        new SectionAccess(
            FinancialPanelSection.COLLECTIONS.name(),
            loans && audit,
            List.of("READ_LOAN", "READ_AUDIT")));
  }
}
