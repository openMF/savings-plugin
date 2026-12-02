/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentMaturityService.Decision.*;
import static org.apache.fineract.investment.InvestmentRenewalService.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class InvestmentMaturityDecisionTest {
  @Test
  void onlyProposesAnApprovedExhaustionPath() {
    assertEquals(RENEW, InvestmentMaturityService.proposedPath(plan(PRINCIPAL_ONLY, 1, true)));
    assertEquals(
        RENEW, InvestmentMaturityService.proposedPath(plan(PRINCIPAL_AND_INTEREST, 2, true)));
    assertEquals(
        SETTLE_TO_MAIN_ACCOUNT,
        InvestmentMaturityService.proposedPath(plan(PRINCIPAL_ONLY, 0, true)));
    assertEquals(
        SETTLE_TO_MAIN_ACCOUNT, InvestmentMaturityService.proposedPath(plan(NONE, 0, true)));
    assertEquals(
        REVIEW_REQUIRED, InvestmentMaturityService.proposedPath(plan(PRINCIPAL_ONLY, 0, false)));
    assertEquals(
        REVIEW_REQUIRED,
        InvestmentMaturityService.proposedPath(plan(PRINCIPAL_AND_INTEREST, null, true)));
    assertEquals(
        REVIEW_REQUIRED, InvestmentMaturityService.proposedPath(plan(UNVERIFIED, 1, true)));
  }

  @Test
  void diagnosticBatchSizeIsBounded() {
    assertEquals(50, InvestmentServicingJobConfig.batchSize(null));
    assertEquals(1, InvestmentServicingJobConfig.batchSize("1"));
    assertEquals(100, InvestmentServicingJobConfig.batchSize("100"));
    assertThrows(RuntimeException.class, () -> InvestmentServicingJobConfig.batchSize("101"));
    assertThrows(RuntimeException.class, () -> InvestmentServicingJobConfig.batchSize("0"));
  }

  private static InvestmentRenewalService.Assessment plan(
      InvestmentRenewalService.Mode mode, Integer remaining, boolean nonRenewal) {
    return new InvestmentRenewalService.Assessment(
        "application",
        0,
        2,
        remaining,
        "2028-02-29",
        "DUE",
        mode,
        1L,
        null,
        false,
        nonRenewal,
        null,
        List.of());
  }
}
