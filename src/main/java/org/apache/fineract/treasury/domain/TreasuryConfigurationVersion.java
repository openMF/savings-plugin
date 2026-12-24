/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.time.Instant;

/** A proposed or decided configuration. The highest approved version is the one in force. */
public record TreasuryConfigurationVersion(
    long version,
    Status status,
    TreasuryConfiguration configuration,
    String configurationHash,
    long makerId,
    Instant submittedAt,
    Long checkerId,
    Instant decidedAt,
    String reason) {

  public enum Status {
    PENDING_APPROVAL,
    APPROVED,
    REJECTED
  }
}
