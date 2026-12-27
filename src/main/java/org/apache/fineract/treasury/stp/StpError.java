/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

/** Why the exchange with STP stopped. The names are stored and shown, so they are stable. */
public enum StpError {
  /** The contract cannot carry the order, for example because a text is too long. */
  ORDER_NOT_ACCEPTED,
  /** STP gave no usable answer. */
  UNAVAILABLE,
  MESSAGE_NOT_AUTHENTIC,
  MESSAGE_NOT_READABLE,
  SECRET_NOT_AVAILABLE
}
