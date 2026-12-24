/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;

/**
 * One version of an instruction file, registered as a Spring bean. This module registers none: the
 * official Banorte layouts were not available when it was written.
 *
 * <p>{@link #serialize} must depend only on its arguments, because a file is generated again before
 * encryption and compared with the checksum recorded for it.
 */
public interface OutboundLayout {
  BankService service();

  String version();

  Assurance assurance();

  /** Letters by which the bank recognizes the service in a file name. */
  String filePrefix();

  Set<FundsGroup> groups();

  /** Treasury transaction types that may travel in this file. */
  Set<String> transactionTypes();

  Set<String> currencies();

  /** Name without encryption suffix. It starts with {@link #filePrefix()}. */
  String fileName(LocalDate businessDate, int sequence);

  byte[] serialize(Batch batch, String fileName);

  /** Reads a generated file back, independently of the batch it was made from. */
  Summary inspect(byte[] content);

  /**
   * @param references our references, in file order
   */
  record Summary(int recordCount, BigDecimal totalAmount, List<String> references) {}
}
