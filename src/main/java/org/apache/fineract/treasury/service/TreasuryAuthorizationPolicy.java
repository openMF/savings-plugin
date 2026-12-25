/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;

/** Decides which signatures a batch needs under the approved limits. */
public interface TreasuryAuthorizationPolicy {

  /**
   * @param submitted what other batches in the same currency already use of today's limits
   */
  TreasuryLimitEvaluation evaluate(
      TreasuryConfiguration configuration,
      Figures figures,
      Map<TreasuryClassification, Usage> submitted);

  record Figures(String serviceCode, int items, BigDecimal totalAmount, BigDecimal largestAmount) {}

  record Usage(BigDecimal amount, long operations) {
    static final Usage NONE = new Usage(BigDecimal.ZERO, 0);

    Usage plus(Usage other) {
      return new Usage(amount.add(other.amount), operations + other.operations);
    }
  }
}
