/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

/** Whether a credit application opens a credit or continues a previous one. */
public enum CreditApplicationType {
  NEW,
  RENEWAL,
  RESTRUCTURING;

  /** A continued credit needs a Credit Bureau query made for the application itself. */
  public boolean requiresUpdatedBureau() {
    return this != NEW;
  }
}
