/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;

/** Decides which signatures a batch needs under the approved limits of its service. */
public interface TreasuryAuthorizationPolicy {

  Evaluation evaluate(TreasuryConfiguration configuration, Figures figures);

  record Figures(String serviceCode, int items, BigDecimal totalAmount, BigDecimal largestAmount) {}

  /**
   * @param permitted false when the batch may not be submitted at all
   * @param requirement signatures needed; null when not permitted
   * @param reasons codes of the limits that were reached or exceeded
   */
  record Evaluation(boolean permitted, Requirement requirement, List<String> reasons) {}
}
