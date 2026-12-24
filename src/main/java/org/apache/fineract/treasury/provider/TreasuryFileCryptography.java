/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.provider;

import org.apache.fineract.treasury.domain.TreasuryConfiguration;

/**
 * Protects file content. No implementation is registered yet. Implementations resolve key and
 * certificate references in a secret store and never log, return or persist key material.
 */
public interface TreasuryFileCryptography {

  /** Signs with the institution's key and encrypts for the bank. */
  byte[] encryptAndSign(TreasuryConfiguration.HostToHost keys, byte[] content);

  /** Returns content only when the bank's signature is valid; otherwise it throws. */
  byte[] decryptAndVerify(TreasuryConfiguration.HostToHost keys, byte[] content);
}
