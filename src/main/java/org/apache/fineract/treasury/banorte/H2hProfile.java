/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import java.nio.file.Path;

/** A configured transport profile, already checked against the current tenant. */
public record H2hProfile(String reference, H2hProperties.Profile settings) {

  public Path root() {
    return Path.of(settings.root());
  }

  public H2hProperties.Crypto crypto() {
    return settings.crypto();
  }

  public boolean isProduction() {
    return settings.environment() == H2hProperties.Environment.PRODUCTION;
  }
}
