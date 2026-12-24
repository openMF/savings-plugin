/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

/** Why a file was refused, held or failed. Codes are safe to store, log and show. */
public enum H2hError {
  TREASURY_UNAVAILABLE(true),
  BATCH_NOT_FOUND(false),
  BATCH_NOT_AUTHORIZED(false),
  BATCH_CONTENT_CHANGED(false),
  BATCH_MIXED(false),
  /** Payroll, other administrative movements, or another channel such as STP. */
  MOVEMENT_EXCLUDED(false),
  SERVICE_NOT_SUPPORTED(false),
  SERVICE_NOT_CONTRACTED(false),
  LAYOUT_NOT_AVAILABLE(true),
  LAYOUT_NOT_CERTIFIED(true),
  LAYOUT_INVALID(false),
  CONTROL_TOTAL_MISMATCH(false),
  RESPONSE_NOT_CONFIGURED(true),
  FILE_NOT_RECOGNIZED(true),
  FILE_REFUSED(false),
  FILE_TOO_LARGE(false),
  FILE_CHANGED(false),
  KEY_UNAVAILABLE(true),
  KEY_NOT_VALID(true),
  DECRYPTION_FAILED(false),
  SIGNATURE_INVALID(false),
  FOLDER_NOT_SECURE(true),
  STORAGE_FAILED(true);

  private final boolean recoverable;

  H2hError(boolean recoverable) {
    this.recoverable = recoverable;
  }

  /** Whether the same file may succeed later, once its cause outside the file is corrected. */
  public boolean isRecoverable() {
    return recoverable;
  }
}
