/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;

/** Keeps file metadata only. Content belongs in the storage named by its storage reference. */
public interface TreasuryFileStore {

  /**
   * Registers a file once per direction, name and checksum, so a redelivered file is not processed
   * twice. A batch has at most one live payment instruction file.
   */
  TreasuryFileRecord register(NewFile request);

  /** Records encrypted or verified content together with where it is stored. */
  TreasuryFileRecord secure(long id, long expectedVersion, String storageReference);

  /** Marks an outbound file as transmitted or an inbound one as processed. */
  TreasuryFileRecord complete(long id, long expectedVersion, String externalReference);

  TreasuryFileRecord fail(
      long id, long expectedVersion, TreasuryFileRecord.ErrorClass errorClass, String reason);

  TreasuryFileRecord find(long id);

  List<TreasuryFileRecord> forBatch(long batchId);

  /**
   * @param batchId required for payment instructions; optional for inbound files, which may cover
   *     no batch at all, such as account statements
   */
  record NewFile(
      Long batchId, TreasuryFileRecord.Type type, String fileName, String contentSha256) {}
}
