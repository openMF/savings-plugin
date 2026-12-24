/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

/**
 * A refused or failed exchange step. Messages name fields, records and files, and never contain
 * file content, account data or key material.
 */
public class H2hException extends RuntimeException {
  private final H2hError error;

  public H2hException(H2hError error, String message) {
    super(message);
    this.error = error;
  }

  public H2hException(H2hError error, String message, Throwable cause) {
    super(message, cause);
    this.error = error;
  }

  public H2hError error() {
    return error;
  }
}
