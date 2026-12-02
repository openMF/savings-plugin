/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductData.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class InvestmentRenewalReadinessTest {
  @Test
  void usesTheSmallerLimitAndSupportsATermOnlyPolicy() {
    var request = request(90, InterestPayoutMode.AT_MATURITY, true, false, 3);
    assertEquals(
        1,
        InvestmentRenewalService.limit(request, policy(2, InterestPayoutMode.AT_MATURITY, false)));
    assertEquals(
        1,
        InvestmentRenewalService.limit(
            request, policy(null, InterestPayoutMode.AT_MATURITY, false)));
    assertEquals(
        2,
        InvestmentRenewalService.limit(
            request(60, InterestPayoutMode.AT_MATURITY, true, false, 3),
            policy(2, InterestPayoutMode.AT_MATURITY, false)));
    assertNull(
        InvestmentRenewalService.limit(
            request(60, InterestPayoutMode.AT_MATURITY, true, false, 3),
            policy(null, InterestPayoutMode.AT_MATURITY, false)));
  }

  @Test
  void requiresCompatiblePolicyAndDoesNotCapitalizeMonthlyPayouts() {
    assertEquals(
        InvestmentRenewalService.Mode.NONE,
        InvestmentRenewalService.mode(
            request(90, InterestPayoutMode.MONTHLY, false, false, 0), null));
    assertEquals(
        InvestmentRenewalService.Mode.PRINCIPAL_ONLY,
        InvestmentRenewalService.mode(
            request(90, InterestPayoutMode.MONTHLY, true, false, 1),
            policy(2, InterestPayoutMode.MONTHLY, false)));
    assertEquals(
        InvestmentRenewalService.Mode.PRINCIPAL_AND_INTEREST,
        InvestmentRenewalService.mode(
            request(90, InterestPayoutMode.CAPITALIZE_ON_RENEWAL, true, true, 1),
            policy(2, InterestPayoutMode.CAPITALIZE_ON_RENEWAL, true)));
    assertEquals(
        InvestmentRenewalService.Mode.UNVERIFIED,
        InvestmentRenewalService.mode(
            request(90, InterestPayoutMode.MONTHLY, true, true, 1),
            policy(2, InterestPayoutMode.MONTHLY, true)));
  }

  private static InvestmentApplicationData.Request request(
      int term, InterestPayoutMode payout, boolean auto, boolean cap, int count) {
    return new InvestmentApplicationData.Request(
        1, 2, BigDecimal.valueOf(100), term, "2028-01-31", 3, payout, cap, auto, count, null, null);
  }

  private static Policy policy(Integer global, InterestPayoutMode payout, boolean capitalization) {
    return new Policy(
        InvestmentType.PROMISSORY_NOTE,
        "MXN",
        1,
        365,
        1,
        null,
        null,
        true,
        global,
        List.of(new TermRenewalLimit(90, 1)),
        RenewalRatePolicy.RATE_EFFECTIVE_AT_RENEWAL,
        capitalization,
        capitalization,
        payout,
        PrincipalSettlementMode.AT_MATURITY,
        false,
        PenaltyMode.NONE,
        null,
        true);
  }
}
