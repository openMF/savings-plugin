/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.provider;

import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;

/**
 * Reads and writes one version of a bank layout. No implementation is registered until the layouts
 * are certified. Implementations resolve account references through a secure registry, never round
 * an amount, and refuse content they do not fully understand.
 */
public interface TreasuryFileLayout {

  /** Matches the {@code layoutVersion} of a configured service. */
  String version();

  /**
   * @param transactions the batch's transactions in line order
   */
  SerializedFile serialize(TreasuryBatch batch, List<TreasuryTransaction> transactions);

  /**
   * @param content decrypted content whose signature was verified
   */
  List<LineResult> parse(TreasuryFileRecord.Type type, byte[] content);

  record SerializedFile(String fileName, byte[] content) {}

  /**
   * @param internalReference our reference as echoed by the bank
   * @param status status the bank's code means; receipt alone is {@code ACKNOWLEDGED}
   */
  record LineResult(
      String internalReference,
      String externalReference,
      String resultCode,
      TreasuryProcessingStatus status) {}
}
