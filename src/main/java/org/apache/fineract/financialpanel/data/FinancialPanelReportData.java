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
 * Time-and-motion report: every recorded transition whose event date (UTC) falls inside the
 * requested scope, oldest first, with its responsible user or system and timestamp. The report is
 * never truncated: a scope holding more than maxTransitions is refused and must be narrowed.
 */
public record FinancialPanelReportData(
    OffsetDateTime generatedAt,
    Scope scope,
    String timeZone,
    int maxTransitions,
    long totalTransitions,
    List<FinancialPanelTransitionData> transitions,
    boolean complete,
    List<FinancialPanelCompletenessData> completeness,
    List<FinancialPanelSourceData> sources) {

  /** Inclusive UTC event-date window, optional section and authorized branch. */
  public record Scope(LocalDate from, LocalDate to, String section, Long officeId) {}
}
