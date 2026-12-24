/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;

/**
 * What the approved limits say about one batch.
 *
 * @param requirement signatures needed, or null when the batch may not be submitted at all
 * @param reasons codes of the limits that were reached, exceeded or not configured
 */
public record TreasuryLimitEvaluation(
    TreasuryRisk risk, Requirement requirement, List<String> reasons, List<Check> checks) {

  public boolean permitted() {
    return requirement != null;
  }

  public enum Limit {
    TRANSACTION,
    BATCH,
    ITEM,
    /** Amount of everything submitted for the business date, including this batch. */
    DAILY,
    DAILY_OPERATION
  }

  public enum Outcome {
    WITHIN,
    WARNING,
    /** Over a maximum that an exception approval may override. */
    EXCEEDED,
    /** Over a limit that nobody can override. */
    PROHIBITED,
    NOT_CONFIGURED
  }

  /**
   * One comparison. Amounts are in the currency of the batch; items and operations are counts.
   *
   * @param classification group a daily limit applies to, or null for all groups
   * @param ceiling limit nobody can override; null where the maximum itself is final
   */
  public record Check(
      Limit limit,
      TreasuryClassification classification,
      BigDecimal evaluated,
      BigDecimal warning,
      BigDecimal maximum,
      BigDecimal ceiling,
      Outcome outcome) {}
}
