/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Internal command used by scoring integrations to publish component upload/validation evidence. A
 * COMPLETED component carries the measurement its policy needs: bank-statement months, the worst
 * bureau delinquency category or the Syntage score in measuredValue, the SAT opinion (POSITIVE or
 * NEGATIVE) in resultCode, and payment, income and commitments for payment capacity.
 * reportedPoints, when the orchestrator already scored the block, must agree with the policy.
 */
public record CreditOriginationScoreComponentEventCommand(
    Long creditApplicationId,
    Long clientId,
    CreditOriginationScoreComponent component,
    String status,
    OffsetDateTime occurredOn,
    Long actorId,
    String source,
    String sourceReference,
    String eventKey,
    String reason,
    BigDecimal measuredValue,
    String resultCode,
    BigDecimal paymentAmount,
    BigDecimal incomeAmount,
    BigDecimal commitmentsAmount,
    Integer reportedPoints) {

  /** Evidence without a measurement, as published before v1.3. */
  public CreditOriginationScoreComponentEventCommand(
      final Long creditApplicationId,
      final Long clientId,
      final CreditOriginationScoreComponent component,
      final String status,
      final OffsetDateTime occurredOn,
      final Long actorId,
      final String source,
      final String sourceReference,
      final String eventKey,
      final String reason) {
    this(
        creditApplicationId,
        clientId,
        component,
        status,
        occurredOn,
        actorId,
        source,
        sourceReference,
        eventKey,
        reason,
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
