/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

/** A failure of the exchange with STP. Messages never quote accounts, names or secrets. */
public class StpException extends RuntimeException {
  private final StpError error;

  public StpException(StpError error, String message) {
    this(error, message, null);
  }

  public StpException(StpError error, String message, Throwable cause) {
    super(message, cause);
    this.error = error;
  }

  public StpError error() {
    return error;
  }
}
