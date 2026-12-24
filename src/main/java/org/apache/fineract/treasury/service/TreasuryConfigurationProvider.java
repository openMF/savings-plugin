/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.Optional;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;

/** Reads the configuration in force for the current tenant. */
public interface TreasuryConfigurationProvider {

  /** The highest approved version, or empty when treasury was never configured. */
  Optional<TreasuryConfigurationVersion> active();

  /** The version in force, or a refusal when treasury is not enabled for the tenant. */
  TreasuryConfigurationVersion requireEnabled();
}
