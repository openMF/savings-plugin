/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.time.Instant;

/**
 * Signatures over one exact batch content. Maker, checker and exception approver are always three
 * different people, and a recorded signature cannot be rewritten.
 */
public record TreasuryAuthorization(
    long id,
    long batchId,
    long batchVersion,
    String contentHash,
    long configurationVersion,
    String policyReference,
    Requirement requirement,
    TreasuryAuthorizationStatus status,
    long makerId,
    Instant submittedAt,
    Signature checker,
    Signature exceptionApprover) {

  /** Signatures a batch needs, from the approved limits. */
  public enum Requirement {
    /** Maker and checker. */
    STANDARD,
    /** Close to a limit: maker and checker, who must record a comment. */
    REINFORCED,
    /** Over a limit: maker, checker and exception approver, both with a comment. */
    EXCEPTION
  }

  public enum Decision {
    APPROVED,
    REJECTED
  }

  public record Signature(long userId, Decision decision, String reason, Instant decidedAt) {}
}
