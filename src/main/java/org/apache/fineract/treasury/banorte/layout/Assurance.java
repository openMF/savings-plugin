/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

/** Where a layout definition comes from. */
public enum Assurance {
  /** Made up for tests. Says nothing about what the bank accepts. */
  SYNTHETIC,
  /** Transcribed from an official document, not yet accepted by the bank. */
  DOCUMENTED,
  /** Accepted by the bank in certification. The only kind a production profile uses. */
  CERTIFIED
}
