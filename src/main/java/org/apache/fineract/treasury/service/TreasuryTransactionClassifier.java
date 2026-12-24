/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;

/** Decides what a movement is. Anything not positively identified stays unclassified. */
public interface TreasuryTransactionClassifier {

  Result classify(TreasuryConfiguration configuration, Evidence evidence);

  record Evidence(
      String sourceSystem,
      String sourceCategory,
      TreasuryDirection direction,
      TreasuryChannel channel,
      boolean hasClient,
      boolean hasLoan,
      boolean hasAccessory) {}

  /**
   * @param ruleId rule that was applied or contradicted, or null when none matched
   * @param code {@code MATCHED}, or why the movement stayed unclassified
   */
  record Result(TreasuryTransactionType type, String ruleId, String code) {}
}
