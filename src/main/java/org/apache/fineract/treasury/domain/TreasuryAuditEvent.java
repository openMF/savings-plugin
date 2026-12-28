/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.time.Instant;
import java.time.LocalDate;

/** Append-only evidence of a treasury action, including every status transition. */
public record TreasuryAuditEvent(
    long id,
    Type type,
    Resource resource,
    long resourceId,
    String resourceReference,
    Long officeId,
    Dimension dimension,
    String fromStatus,
    String toStatus,
    String reason,
    String contentHash,
    String detailsJson,
    long actorId,
    String clientIp,
    LocalDate businessDate,
    Instant recordedAt) {

  public enum Resource {
    CONFIGURATION,
    TRANSACTION,
    ACCESSORY,
    BATCH,
    FILE,
    /** A spreadsheet that left the system. It is not stored, so its id is always 0. */
    REPORT,
    /** Something the treasury jobs could not finish by themselves. */
    ISSUE,
    /** A notice of STP. */
    STP_EVENT,
    /** An entry of a bank statement. */
    STATEMENT_RECORD
  }

  public enum Dimension {
    CLASSIFICATION,
    PROCESSING,
    AUTHORIZATION,
    RECONCILIATION
  }

  public enum Type {
    CONFIGURATION_PROPOSED,
    CONFIGURATION_APPROVED,
    CONFIGURATION_REJECTED,
    TRANSACTION_RECORDED,
    TRANSACTION_CLASSIFIED,
    ACCESSORY_GENERATED,
    ACCESSORY_CANCELLED,
    BATCH_CREATED,
    FILE_REGISTERED,
    REPORT_EXPORTED,
    ITEM_RESULT_RECORDED,
    STATUS_CHANGED,
    /** Native hold on the account of the customer who pays, and its end. */
    FUNDS_HELD,
    FUNDS_RELEASED,
    RETRY_REQUESTED,
    ISSUE_CLOSED,
    /** What an entry of a statement was matched with, or why it was not. */
    STATEMENT_DECIDED,
    /** The institution's accounting rule booked a movement that its bank confirmed. */
    SETTLEMENT_BOOKED,
    /** A refused attempt to break segregation of duties or to exceed a final limit. */
    ATTEMPT_BLOCKED
  }
}
