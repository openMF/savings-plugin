/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.springframework.stereotype.Component;

/**
 * Applies the one approved rule for a source system and category, and only when the evidence agrees
 * with it. There is no fallback rule and no guessing from amounts, names or descriptions.
 */
@Component
class RuleBasedTreasuryTransactionClassifier implements TreasuryTransactionClassifier {

  @Override
  public Result classify(TreasuryConfiguration configuration, Evidence evidence) {
    var rule =
        configuration.classificationRules().stream()
            .filter(
                r ->
                    r.sourceSystem().equals(evidence.sourceSystem())
                        && r.sourceCategory().equals(evidence.sourceCategory()))
            .findFirst()
            .orElse(null);
    if (rule == null)
      return new Result(TreasuryTransactionType.UNCLASSIFIED, null, "NO_MATCHING_RULE");
    String contradiction =
        rule.transactionType()
            .contradiction(
                evidence.direction(),
                evidence.channel(),
                evidence.hasClient(),
                evidence.hasLoan(),
                evidence.hasAccessory());
    return contradiction == null
        ? new Result(rule.transactionType(), rule.id(), "MATCHED")
        : new Result(TreasuryTransactionType.UNCLASSIFIED, rule.id(), contradiction);
  }
}
