/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

/** The same guarantees at the isolation level of the pinned Fineract image. */
class BanorteOutboundReadCommittedIntegrationTest extends BanorteOutboundExchangeIntegrationTest {
  @Override
  String isolation() {
    return "read committed";
  }
}
