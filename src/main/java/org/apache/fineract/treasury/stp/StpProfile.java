/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

import java.io.IOException;
import java.nio.file.Path;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;

/** Settings of this server for one tenant's connection with STP. */
public record StpProfile(String reference, StpProperties.Profile settings) {

  /**
   * Reads a secret each time it is needed, so that a rotation needs no restart. The file must be
   * reachable by its owner only.
   */
  public byte[] secret(String name) {
    String file = settings.secretFiles().get(name);
    if (file == null)
      throw new StpException(StpError.SECRET_NOT_AVAILABLE, "The profile has no " + name + ".");
    try {
      return SecureFiles.readSecret(Path.of(file));
    } catch (IOException | H2hException e) {
      throw new StpException(
          StpError.SECRET_NOT_AVAILABLE, "The file of " + name + " cannot be used.", e);
    }
  }
}
