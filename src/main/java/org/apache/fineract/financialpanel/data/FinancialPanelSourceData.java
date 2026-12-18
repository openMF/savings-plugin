/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

import java.time.OffsetDateTime;

/**
 * Synchronization status of one authoritative source. source is TWENTY_CRM or MIFOS_X; scope is
 * CREDIT_PIPELINE (credit Opportunities), DEPOSIT_INVESTMENT_PROSPECTS (deposit and investment
 * Opportunities) or MIFOS_X. status is AVAILABLE, UNAVAILABLE or LIVE; observedAt is the oldest CRM
 * observation used, and staleCount the CRM snapshots older than maxAgeSeconds that were left out.
 */
public record FinancialPanelSourceData(
    String source,
    String scope,
    String status,
    OffsetDateTime observedAt,
    Integer maxAgeSeconds,
    Long staleCount) {}
