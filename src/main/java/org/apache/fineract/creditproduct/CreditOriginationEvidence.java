/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.Preview;
import org.apache.fineract.creditproduct.CreditOriginationReadinessData.Valuation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Reads approved evidence from the authenticated tenant. References alone confer no authority. */
@Component
@RequiredArgsConstructor
class CreditOriginationEvidence {
  private final JdbcTemplate jdbc;

  static boolean validReference(String value) {
    return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,79}");
  }

  Valuation valuation(String reference, Preview preview) {
    return jdbc
        .query(
            """
        SELECT v.reference, v.currency_code, v.appraised_value, v.effective_from, v.valid_through, v.approved_by
        FROM m_credit_property_valuation v JOIN m_appuser u ON u.id=v.approved_by
        WHERE v.reference=? AND v.client_id=? AND v.loan_product_id=? AND v.revoked=false
        """,
            (rs, row) ->
                new Valuation(
                    rs.getString("reference"),
                    rs.getString("currency_code"),
                    rs.getBigDecimal("appraised_value"),
                    rs.getDate("effective_from").toLocalDate(),
                    rs.getDate("valid_through").toLocalDate(),
                    rs.getLong("approved_by")),
            reference,
            preview.clientId(),
            preview.loanProductId())
        .stream()
        .filter(v -> v.reference().equals(reference))
        .findFirst()
        .orElse(null);
  }

  Long bonusApprover(
      String reference,
      Preview preview,
      String termsHash,
      CreditBonusAssessment.Selection item,
      LocalDate disbursement) {
    return jdbc
        .query(
            """
        SELECT a.reference, a.approved_by
        FROM m_credit_bonus_approval a JOIN m_appuser u ON u.id=a.approved_by
        WHERE a.reference=? AND a.client_id=? AND a.loan_product_id=? AND a.financing_hash=?
          AND a.terms_hash=? AND a.bonus_code=? AND a.fee_code=? AND a.percentage=?
          AND a.effective_from<=? AND a.valid_through>=? AND a.revoked=false
        """,
            (rs, row) ->
                rs.getString("reference").equals(reference) ? rs.getLong("approved_by") : null,
            reference,
            preview.clientId(),
            preview.loanProductId(),
            preview.previewHash(),
            termsHash,
            item.bonusCode(),
            item.feeCode(),
            item.percentage(),
            preview.businessDate(),
            disbursement.isAfter(preview.businessDate()) ? disbursement : preview.businessDate())
        .stream()
        .filter(java.util.Objects::nonNull)
        .findFirst()
        .orElse(null);
  }
}
