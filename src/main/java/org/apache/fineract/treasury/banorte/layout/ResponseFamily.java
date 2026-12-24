/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Response types named in the WEB-1704 specification. Only their names are known: a file is read
 * once a {@link ResponseLayout} for its family is registered and configured.
 */
public enum ResponseFamily {
  RTP,
  ERR,
  RES,
  RE2,
  RE3,
  SYM,
  CEP,
  MT942;

  /** Recognizes a family by file extension, ignoring an encryption suffix. */
  public static Optional<ResponseFamily> of(String fileName) {
    String name = fileName.toUpperCase(Locale.ROOT).replaceFirst("\\.(PGP|GPG|ASC)$", "");
    String extension = name.substring(name.lastIndexOf('.') + 1);
    return Arrays.stream(values()).filter(f -> f.name().equals(extension)).findFirst();
  }
}
