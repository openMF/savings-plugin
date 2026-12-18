/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.data;

/**
 * Whether one evidence source of a timeline or report is complete. status is COMPLETE, PARTIAL (the
 * source exposes milestones or dates rather than every transition), UNAVAILABLE or NOT_AUTHORIZED;
 * detail explains the gap. Missing transitions are never reconstructed.
 */
public record FinancialPanelCompletenessData(String source, String status, String detail) {}
