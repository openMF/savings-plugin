/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

/** Traffic light of a batch. It informs the signers and never replaces a signature. */
public enum TreasuryRisk {
  /** Within every limit: one checker. */
  GREEN,
  /** A warning amount was reached: one checker, who must record a comment. */
  AMBER,
  /** Over a limit, or no longer valid. It needs an exception approval, or cannot proceed at all. */
  RED,
  /** A limit that is needed to evaluate the batch is not configured. It cannot proceed. */
  UNAVAILABLE
}
