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
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Count;

/**
 * One page of the credit files matching every filter. The facets count the files matching the scope
 * filters (q, officeId, quarter), so they stay the same whatever status is selected. creditEvent of
 * each file is the one of the selected quarter, or else its latest.
 */
public record FinancialPanelRegulatoryFilesData(
    LocalDate businessDate,
    OffsetDateTime generatedAt,
    AppliedFilters filters,
    boolean populationComplete,
    long totalFilteredRecords,
    Facets facets,
    List<CreditRegulatoryFileData> pageItems,
    List<FinancialPanelSourceData> sources) {

  public record AppliedFilters(
      String q,
      Long officeId,
      String quarter,
      String creditStatus,
      String completeness,
      String certification,
      String retentionStatus,
      String legalHold,
      String c0441,
      String orderBy,
      String sortOrder,
      int offset,
      int limit) {}

  public record Facets(
      List<Count> creditStatus,
      List<Count> completeness,
      List<Count> certification,
      List<Count> retentionStatus,
      List<Count> legalHold,
      List<Count> c0441) {}
}
