/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

/** Tenant-local catalog lookups supplied by the WEB-1571 SCIAN and SINCO implementation. */
public interface LegalFigureEconomicCatalog {
  boolean isActiveScianClass(long id);

  boolean isActiveSincoOccupation(long id);

  /**
   * Whether the tenant has active SCIAN classes and SINCO occupations to choose from, so that
   * shareholders can be captured.
   */
  default boolean isAvailable() {
    return true;
  }
}
