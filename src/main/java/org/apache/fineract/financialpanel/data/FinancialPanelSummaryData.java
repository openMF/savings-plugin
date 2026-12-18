/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Global metrics over the complete authorized population (optionally one branch), never a page.
 * Every count is null for a section the user may not read.
 */
public record FinancialPanelSummaryData(
    LocalDate businessDate,
    OffsetDateTime generatedAt,
    Long officeId,
    String agingUnit,
    int inactiveThresholdDays,
    List<SectionSummary> sections,
    Totals totals,
    TenDayTarget prospectTenDayTarget,
    Deduplication deduplication,
    List<FinancialPanelSourceData> sources) {

  /**
   * population is every task of the section; pending counts tasks with a pending task or
   * requirement (equal to population for prospects and credits; collection loans in arrears).
   * overThreshold counts pending tasks with more than ten days without a recorded action.
   */
  public record SectionSummary(
      String section,
      boolean authorized,
      Long population,
      Long pending,
      AgingCounts aging,
      Long overThreshold,
      List<String> coverage) {}

  /** Pending tasks by traffic light; NONE is the neutral (same-day) category. */
  public record AgingCounts(long none, long yellow, long orange, long red, long unknown) {}

  /** Pending tasks across the authorized sections. */
  public record Totals(long pending, long yellow, long orange, long red, long unknown) {}

  /** Business rule: zero prospects more than ten days without action. met is actual == target. */
  public record TenDayTarget(int thresholdDays, long target, Long actual, Boolean met) {}

  /**
   * Records folded into another task by a verified identity, so they are counted once. rules lists
   * the applied correlation rules.
   */
  public record Deduplication(long registrationsFoldedIntoApplications, List<String> rules) {}

  /** Whether the user may read a section and which permissions it requires. */
  public record SectionAccess(String section, boolean authorized, List<String> permissions) {}
}
