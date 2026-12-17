/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentEventCommand;
import org.apache.fineract.creditapplication.data.CreditOriginationStageEventCommand;

/** Internal integration boundary; this is intentionally not exposed as a user stage-toggle API. */
public interface CreditOriginationStageEventService {

  /**
   * Records an idempotent source event, returning false when it was already recorded. Completing
   * PARAMETRIC_SCORE requires a finalized v1.3 score (every applicable mandatory filter satisfied
   * and the Credit Bureau, payment capacity, Syntage and SAT blocks evaluated, not paused), and
   * completing any later phase requires PARAMETRIC_SCORE to be complete. PAUSED is only accepted
   * for PARAMETRIC_SCORE, with the deposit/investment offer reference, when the recorded payment
   * capacity shows commitments of at least 30% of income. No event approves, rejects, creates or
   * disburses a loan.
   */
  boolean recordStageEvent(CreditOriginationStageEventCommand command);

  /**
   * Records idempotent parametric-score component evidence, returning false when duplicated. A
   * COMPLETED component must carry the measurement its policy scores, and reported points must
   * match the policy.
   */
  boolean recordScoreComponentEvent(CreditOriginationScoreComponentEventCommand command);
}
