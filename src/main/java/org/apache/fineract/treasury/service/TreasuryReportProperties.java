/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounds of the treasury reports on this server. They limit the work of one request, not what a
 * user may see.
 *
 * @param maximumDays business dates that one report can cover
 * @param maximumExportedTransactions movements in one spreadsheet. More are refused, never cut off
 */
@ConfigurationProperties(TreasuryReportProperties.PREFIX)
public record TreasuryReportProperties(Integer maximumDays, Integer maximumExportedTransactions) {
  static final String PREFIX = "fineract.module.treasury-reports";

  /** The finished file is held in memory while it is sent, and a sheet has 1,048,576 rows. */
  private static final int LARGEST_EXPORT = 500_000;

  public TreasuryReportProperties {
    if (maximumDays == null) maximumDays = 366;
    if (maximumExportedTransactions == null) maximumExportedTransactions = 50_000;
    if (maximumDays < 1
        || maximumExportedTransactions < 1
        || maximumExportedTransactions > LARGEST_EXPORT)
      throw new IllegalArgumentException(
          PREFIX
              + ": maximum-days must be positive and maximum-exported-transactions 1 to "
              + LARGEST_EXPORT
              + ".");
  }
}
