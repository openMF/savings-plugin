/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.LimitExceeded;
import org.springframework.stereotype.Component;

/**
 * Compares a batch with the limits of its service. Reaching a maximum is allowed and exceeding it
 * is not; the reinforced review starts at the warning amount itself.
 */
@Component
class LimitTreasuryAuthorizationPolicy implements TreasuryAuthorizationPolicy {

  @Override
  public Evaluation evaluate(TreasuryConfiguration configuration, Figures figures) {
    var service = configuration.service(figures.serviceCode());
    if (service == null || service.limits() == null || configuration.authorization() == null)
      return new Evaluation(false, null, List.of("SERVICE_NOT_CONFIGURED"));
    var limits = service.limits();
    List<String> exceeded = new ArrayList<>();
    if (figures.largestAmount().compareTo(limits.maximumTransactionAmount()) > 0)
      exceeded.add("TRANSACTION_LIMIT_EXCEEDED");
    if (figures.totalAmount().compareTo(limits.maximumBatchAmount()) > 0)
      exceeded.add("BATCH_LIMIT_EXCEEDED");
    if (figures.items() > limits.maximumBatchItems()) exceeded.add("ITEM_LIMIT_EXCEEDED");
    if (!exceeded.isEmpty()) {
      boolean permitted =
          configuration.authorization().limitExceeded() == LimitExceeded.EXCEPTION_APPROVAL;
      return new Evaluation(
          permitted, permitted ? Requirement.EXCEPTION : null, List.copyOf(exceeded));
    }
    return figures.totalAmount().compareTo(limits.warningBatchAmount()) >= 0
        ? new Evaluation(true, Requirement.REINFORCED, List.of("WARNING_AMOUNT_REACHED"))
        : new Evaluation(true, Requirement.STANDARD, List.of());
  }
}
