/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.util.EnumSet;
import java.util.Set;

/**
 * Progress of one exchanged file. It says nothing about the payments inside: no status here means
 * that money moved.
 */
public enum H2hFileStatus {
  /** Outbound: written and validated against its layout. Its content exists only as a checksum. */
  GENERATED,
  /** Signed and encrypted, and staged where the bank cannot see it. */
  ENCRYPTED,
  /** Committed before publishing, so that an interruption can never lead to a silent resend. */
  PUBLISHING,
  /** The bank can read, or has read, the file. */
  PUBLISHED,
  /** The bank may or may not have the file. Only an answer from the bank resolves this. */
  OUTCOME_UNKNOWN,
  /** Outbound: given up, and proven never to have been readable by the bank. */
  FAILED,

  RECEIVED,
  /** Inbound: decrypted, with every protection the bank documents verified. */
  VERIFIED,
  /** Inbound: understood, and its records stored. */
  PARSED,
  ARCHIVED,
  /** Inbound: set aside unprocessed. Its error tells whether it can be processed later. */
  QUARANTINED;

  Set<H2hFileStatus> next() {
    return switch (this) {
      case GENERATED -> EnumSet.of(ENCRYPTED, FAILED);
      case ENCRYPTED -> EnumSet.of(PUBLISHING, FAILED);
      case PUBLISHING -> EnumSet.of(PUBLISHED, OUTCOME_UNKNOWN, FAILED);
      case OUTCOME_UNKNOWN -> EnumSet.of(PUBLISHED);
      case RECEIVED -> EnumSet.of(VERIFIED, QUARANTINED);
      case VERIFIED -> EnumSet.of(PARSED);
      case PARSED -> EnumSet.of(ARCHIVED);
      case QUARANTINED -> EnumSet.of(RECEIVED);
      case PUBLISHED, FAILED, ARCHIVED -> EnumSet.noneOf(H2hFileStatus.class);
    };
  }
}
