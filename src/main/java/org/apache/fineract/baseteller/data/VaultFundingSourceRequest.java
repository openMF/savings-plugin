/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

/**
 * Body of the funding source requests. Creating one requires {@code name} and {@code
 * glAccountId}; {@code active} defaults to true. Updating changes only the fields given.
 */
public record VaultFundingSourceRequest(String name, Long glAccountId, Boolean active) {}
