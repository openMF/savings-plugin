/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.provider;

import java.util.List;

/**
 * Moves already encrypted files to and from the bank. No implementation is registered until
 * connectivity is contracted.
 *
 * <p>Callers must commit the batch as {@code TRANSMITTING} before {@link #deliver}. Implementations
 * use bounded timeouts, resolve the profile reference in a secret store, and report {@link
 * Outcome#UNCERTAIN} whenever they cannot prove whether the bank has the file. They never retry on
 * their own.
 */
public interface TreasuryFileTransport {

  Receipt deliver(String transportProfileReference, EncryptedFile file);

  /** Lists files waiting for this institution, without removing them. */
  List<EncryptedFile> collect(String transportProfileReference);

  /** Confirms that a collected file is safely stored, so the bank's copy may be removed. */
  void acknowledge(String transportProfileReference, String fileName);

  enum Outcome {
    DELIVERED,
    /** Proven not to have reached the bank. */
    NOT_DELIVERED,
    UNCERTAIN
  }

  record Receipt(Outcome outcome, String externalReference) {}

  record EncryptedFile(String fileName, byte[] content) {}
}
