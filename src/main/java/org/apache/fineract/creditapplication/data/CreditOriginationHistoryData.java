/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Recorded origination history of one credit application, newest first: published stage and
 * score-component events, Fineract lifecycle dates, the prospect registration and the verified
 * Twenty CRM timeline. Only references, statuses, recorded reasons and actors are exposed: never
 * documents, CURP, natural-person RFC, birth dates, bank statements or provider measurements.
 */
public record CreditOriginationHistoryData(
    Long creditApplicationId,
    String applicationId,
    Long clientId,
    String customerName,
    List<Event> events,
    boolean truncated,
    List<CreditOriginationDecisionData> humanDecisions,
    CreditOriginationSyncData crmSync) {

  /**
   * type is STAGE_EVENT, SCORE_COMPONENT_EVENT, PROSPECT_REGISTERED, LOAN_SUBMITTED, LOAN_APPROVED,
   * LOAN_DISBURSED, CRM_STAGE_ENTERED, CRM_STAGE_COMPLETED, CRM_STAGE_ACTION, CRM_SCORE_COMPONENT,
   * CRM_HUMAN_DECISION or CRM_DEPOSIT_OFFER. subject is the score component, the human decision
   * type or the offer type. Fineract lifecycle dates are at UTC midnight. truncated is true when
   * more than the newest 500 published events exist.
   */
  public record Event(
      OffsetDateTime occurredOn,
      String type,
      String stage,
      String subject,
      String status,
      Long actorId,
      String actorName,
      String source,
      String sourceReference,
      String reason) {}
}
