/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;

/**
 * Native schedule evidence for a quotation. Implementations only calculate: they never create a
 * loan, persist a schedule or post anything.
 */
public interface CreditAmortizationNativeSchedule {
  /** The native schedule for these terms; never null, failures are reported in its detail. */
  NativeSchedule calculate(NativeTerms terms);
}
