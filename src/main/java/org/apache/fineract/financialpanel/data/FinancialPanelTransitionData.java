/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.time.OffsetDateTime;

/**
 * One recorded workflow transition or action. previousStatusEvidence says where previousStatus
 * comes from: RECORDED (stored with the event), PRIOR_RECORDED_EVENT (the preceding recorded event
 * of the same stage), FINERACT_LIFECYCLE (the Fineract loan state machine), INITIAL (the first
 * state), NOT_RECORDED (the source does not record it) or NOT_APPLICABLE (an action without a
 * status change). responsibleType is USER, CRM_USER or SYSTEM. timestampPrecision is INSTANT, or
 * DATE for sources that record only a date (stored at 00:00 UTC). source is the authoritative table
 * or system and sourceReference its record reference.
 */
public record FinancialPanelTransitionData(
    String taskKey,
    String applicationId,
    Long prospectId,
    Long loanId,
    String loanAccountNo,
    String section,
    String stage,
    String type,
    String previousStatus,
    String previousStatusEvidence,
    String newStatus,
    String actionDescription,
    String responsible,
    String responsibleType,
    OffsetDateTime occurredOn,
    String timestampPrecision,
    String source,
    String sourceReference) {}
