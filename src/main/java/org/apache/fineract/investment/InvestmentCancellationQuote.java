/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.math.BigDecimal;

interface InvestmentCancellationQuote {
  record Quote(
      BigDecimal earnedInterest,
      BigDecimal nativePrematureAmount,
      BigDecimal nativeInterestReduction) {}

  Quote calculate(InvestmentServicingAccess.Context context);
}
