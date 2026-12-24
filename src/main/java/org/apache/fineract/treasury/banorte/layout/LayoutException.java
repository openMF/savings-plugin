/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;

/** Content that does not follow its layout. The message locates the problem without quoting it. */
public class LayoutException extends H2hException {

  public LayoutException(String location, String problem) {
    super(H2hError.LAYOUT_INVALID, location + " " + problem + ".");
  }

  private LayoutException(H2hError error, String message) {
    super(error, message);
  }

  static LayoutException controlTotal(String field) {
    return new LayoutException(
        H2hError.CONTROL_TOTAL_MISMATCH, field + " does not match the records of the file.");
  }
}
