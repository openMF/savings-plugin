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
 * One page of the filtered, authorized task population. totalFilteredRecords counts every task
 * matching all filters. facets count the tasks matching the scope filters (q, officeId,
 * responsibleStaffId, responsible) by section, stage and aging, so filter chips show authoritative
 * totals whatever section, stage or aging is selected.
 */
public record FinancialPanelTasksData(
    LocalDate businessDate,
    OffsetDateTime generatedAt,
    AppliedFilters filters,
    String agingUnit,
    long totalFilteredRecords,
    Facets facets,
    List<FinancialPanelTaskData> pageItems,
    List<FinancialPanelSummaryData.SectionAccess> sections,
    List<FinancialPanelSourceData> sources) {

  public record AppliedFilters(
      String section,
      String q,
      String stage,
      String aging,
      Long officeId,
      Long responsibleStaffId,
      String responsible,
      String orderBy,
      String sortOrder,
      int offset,
      int limit) {}

  public record Facets(List<Count> sections, List<StageCount> stages, List<Count> aging) {}

  public record Count(String code, long count) {}

  public record StageCount(String section, String code, long count) {}
}
