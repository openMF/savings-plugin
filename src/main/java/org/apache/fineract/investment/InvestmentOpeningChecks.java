/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;

import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Prerequisites of an opening that other services do not already answer. Reads only. */
@Component
@RequiredArgsConstructor
class InvestmentOpeningChecks {
  private static final String IDENTITY_APPROVED = "Approved";
  private final JdbcTemplate jdbc;
  private final InvestmentNativeEvidence nativeEvidence;

  /**
   * A published rate matrix carries the exact policy revision its checker reviewed. The policy is
   * approved when that checker is not the person who wrote it; rate publication already rejects the
   * author of the rates.
   */
  boolean policyApproved(
      InvestmentSimulationAccess.PolicySnapshot policy,
      long product,
      InvestmentRateData.Configuration rate) {
    if (rate == null || rate.checkerId() == null || rate.policyRevision() != policy.revision())
      return false;
    var authors =
        jdbc.queryForList(
            "SELECT DISTINCT actor_id FROM m_investment_product_policy_audit WHERE product_id=? AND revision=?",
            Long.class,
            product,
            policy.revision());
    return !authors.isEmpty() && !authors.contains(rate.checkerId());
  }

  /** The latest electronic identity verification: null without one, otherwise its outcome. */
  Boolean identityVerified(long client) {
    var latest =
        jdbc.queryForList(
            "SELECT kyc_status FROM m_client_kyc_verification WHERE client_id=? ORDER BY created_on_utc DESC,id DESC LIMIT 1",
            String.class,
            client);
    return latest.isEmpty() ? null : IDENTITY_APPROVED.equalsIgnoreCase(latest.getFirst());
  }

  /** Both legs of the funding transfer post through the same clearing account. */
  List<Blocker> fundingAccounting(long mainAccount) {
    boolean mainPosts =
        Objects.requireNonNull(
                jdbc.queryForObject(
                    """
        SELECT COUNT(*) FROM m_savings_account a
          JOIN m_savings_product p ON p.id=a.product_id
          JOIN acc_product_mapping m ON m.product_id=p.id AND m.product_type=2
            AND m.financial_account_type=2 AND m.payment_type IS NULL AND m.charge_id IS NULL
          JOIN acc_gl_account g ON g.id=m.gl_account_id AND NOT g.disabled
        WHERE a.id=? AND p.accounting_type IN (2,3)
        """,
                    Long.class,
                    mainAccount))
            == 1;
    var result = new java.util.ArrayList<Blocker>();
    if (!mainPosts) result.add(Blocker.MAIN_ACCOUNT_ACCOUNTING_INVALID);
    if (!nativeEvidence.transferClearingAccountPresent())
      result.add(Blocker.FUNDING_CLEARING_ACCOUNT_MISSING);
    return result;
  }
}
