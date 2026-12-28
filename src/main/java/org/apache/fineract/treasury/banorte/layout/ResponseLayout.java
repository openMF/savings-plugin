/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import org.apache.fineract.treasury.provider.StatementEntry;

/**
 * One version of a bank response file, registered as a Spring bean. This module registers none: see
 * {@link OutboundLayout}.
 */
public interface ResponseLayout {
  ResponseFamily family();

  String version();

  Assurance assurance();

  /**
   * @param fileName name the bank gave the file
   * @param content decrypted content, already verified as the profile requires
   */
  ParsedResponse parse(String fileName, byte[] content);

  /**
   * What the bank says about one operation. There is no value for settlement: a response file is
   * never proof that funds moved.
   */
  enum Meaning {
    ACKNOWLEDGED,
    IN_PROCESS,
    APPLIED,
    REJECTED,
    CANCELLED,
    /** The layout does not define the code. The record is kept for a person to review. */
    UNRECOGNIZED
  }

  /**
   * @param originalFileName our file being answered, without encryption suffix; null when the file
   *     answers none, as a statement
   */
  record ParsedResponse(String originalFileName, List<BankRecord> records) {
    public ParsedResponse {
      records = List.copyOf(records);
    }
  }

  /**
   * @param internalReference our reference as echoed by the bank; may be absent or unknown
   * @param entry what a statement says besides; null for an answer, and for a statement whose
   *     documentation does not define it, which then cannot be matched by itself
   */
  record BankRecord(
      String internalReference,
      String externalReference,
      String resultCode,
      Meaning meaning,
      BigDecimal amount,
      String currencyCode,
      StatementEntry entry) {
    public BankRecord {
      Objects.requireNonNull(meaning, "meaning");
    }

    public BankRecord(
        String internalReference,
        String externalReference,
        String resultCode,
        Meaning meaning,
        BigDecimal amount,
        String currencyCode) {
      this(internalReference, externalReference, resultCode, meaning, amount, currencyCode, null);
    }
  }
}
