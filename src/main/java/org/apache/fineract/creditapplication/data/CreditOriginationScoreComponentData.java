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
 * Latest published evidence for one parametric-score component and its v1.3 evaluation. Status is
 * the recorded source status, or UNAVAILABLE when no evidence was ever published. evaluation is
 * COMPLETED, IN_PROGRESS, PENDING, FAILED, PAUSED, INVALID_EVIDENCE, POLICY_UNRESOLVED or
 * NOT_APPLICABLE. points stays null until a block is evaluated and while mandatory filters are
 * unsatisfied; missing evidence is never reported as zero. provisionalPoints is what an evaluated
 * block scored while its points are withheld. measuredValue is the bank-statement months, worst
 * bureau category, Syntage score or the display-only payment-capacity percentage. Provider
 * payloads, documents and identity data are never exposed, only their references.
 */
public record CreditOriginationScoreComponentData(
    String code,
    String displayName,
    boolean required,
    String status,
    String evidenceSource,
    String evidenceReference,
    OffsetDateTime occurredOn,
    OffsetDateTime lastUpdatedOn,
    String reason,
    String kind,
    String applicability,
    String evaluation,
    String evaluationDetail,
    Integer points,
    int maxPoints,
    BigDecimal measuredValue,
    Integer requiredValue,
    String resultCode,
    Integer provisionalPoints) {}
