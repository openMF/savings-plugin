/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.apache.fineract.treasury.banorte.H2hError;

/**
 * Durable state of one exchanged file. Content, keys and account data are never stored with it.
 *
 * @param name name given by its layout or by the bank; outbound files travel with an additional
 *     encryption suffix
 * @param contentSha256 checksum before encryption; outbound only
 * @param fileSha256 checksum of the file as it travels
 * @param attempts failed attempts of the current step
 */
public record H2hFile(
    long id,
    Direction direction,
    String profileReference,
    String configurationVersion,
    String correlationId,
    String batchReference,
    String serviceCode,
    String family,
    String layoutVersion,
    Long answeredFileId,
    String name,
    LocalDate businessDate,
    Integer recordCount,
    BigDecimal totalAmount,
    String currencyCode,
    String contentSha256,
    String fileSha256,
    H2hFileStatus status,
    H2hError error,
    int attempts,
    Instant nextAttemptAt,
    Instant createdAt,
    Instant updatedAt,
    long version) {

  /** Suffix of encrypted files stated by the WEB-1704 folder contract. */
  static final String ENCRYPTED_SUFFIX = ".pgp";

  public enum Direction {
    OUTBOUND,
    INBOUND
  }

  String transferName() {
    return direction == Direction.OUTBOUND ? name + ENCRYPTED_SUFFIX : name;
  }
}
