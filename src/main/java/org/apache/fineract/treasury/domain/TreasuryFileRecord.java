/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.time.Instant;

/** Metadata of an exchanged file. Content and keys stay outside the database. */
public record TreasuryFileRecord(
    long id,
    Long batchId,
    long officeId,
    Direction direction,
    Type type,
    String serviceCode,
    String fileName,
    String layoutVersion,
    String contentSha256,
    Status status,
    String storageReference,
    String externalReference,
    ErrorClass errorClass,
    long createdBy,
    Instant createdAt,
    Instant processedAt,
    long version) {

  public enum Direction {
    OUTBOUND,
    INBOUND
  }

  public enum Type {
    PAYMENT_INSTRUCTION(Direction.OUTBOUND),
    ACKNOWLEDGEMENT(Direction.INBOUND),
    LAYOUT_ERROR(Direction.INBOUND),
    RESULT(Direction.INBOUND),
    STATEMENT(Direction.INBOUND),
    DEPOSIT_NOTICE(Direction.INBOUND);

    private final Direction direction;

    Type(Direction direction) {
      this.direction = direction;
    }

    public Direction direction() {
      return direction;
    }
  }

  public enum Status {
    REGISTERED,
    /** Outbound: encrypted and signed. Inbound: decrypted, with a verified signature. */
    SECURED,
    TRANSMITTED,
    PROCESSED,
    FAILED;

    public boolean canTransitionTo(Status next, Direction direction) {
      return switch (this) {
        case REGISTERED -> next == SECURED || next == FAILED;
        case SECURED ->
            next == FAILED || next == (direction == Direction.OUTBOUND ? TRANSMITTED : PROCESSED);
        case TRANSMITTED, PROCESSED, FAILED -> false;
      };
    }
  }

  public enum ErrorClass {
    LAYOUT,
    ENCRYPTION,
    SIGNATURE,
    TRANSPORT,
    CONTENT,
    UNKNOWN
  }
}
