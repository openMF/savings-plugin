/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.util.List;

/** Body of {@code PUT /v2/base-teller/vault-standard-funds/{officeId}/{currencyCode}}. */
public record VaultStandardFundRequest(List<Item> denominations) {

  /** One denomination of the fund; a zero quantity leaves it out. */
  public record Item(String denominationId, Long quantity) {}
}
