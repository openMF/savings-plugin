/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewValidation.invalid;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Ownership and scope checks against native tables through the tenant-routed JdbcTemplate. A client
 * outside the user's office hierarchy is reported as not found.
 */
@Component
@RequiredArgsConstructor
public class CreditFinancingPreviewAccess {
  /** Native LoanStatus.ACTIVE and SavingsAccountStatusType.ACTIVE. */
  static final int ACTIVE = 300;

  /** Native DepositAccountType.SAVINGS_DEPOSIT. */
  static final int SAVINGS_DEPOSIT = 100;

  private final JdbcTemplate jdbc;

  public record AccountReference(long id, long productId, String currencyCode) {}

  public record ClientReference(boolean active, LegalForm legalForm) {
    CreditProductPolicyData.CustomerType customerType() {
      return legalForm == LegalForm.PERSON
          ? CreditProductPolicyData.CustomerType.NATURAL_PERSON
          : legalForm == LegalForm.ENTITY
              ? CreditProductPolicyData.CustomerType.LEGAL_ENTITY
              : null;
    }

    boolean eligibleFor(CreditProductPolicyData.Policy policy) {
      var type = customerType();
      return active && type != null && policy.targetCustomerTypes().contains(type);
    }
  }

  public ClientReference visibleClient(long clientId, String hierarchy) {
    return jdbc
        .query(
            "SELECT c.status_enum,c.legal_form_enum FROM m_client c JOIN m_office o ON o.id=c.office_id"
                + " WHERE c.id=? AND o.hierarchy LIKE ?",
            (rs, row) ->
                new ClientReference(
                    rs.getInt("status_enum") == ACTIVE,
                    LegalForm.fromInt(rs.getInt("legal_form_enum"))),
            clientId,
            hierarchy + "%")
        .stream()
        .findFirst()
        .orElseThrow(() -> new ClientNotFoundException(clientId));
  }

  public AccountReference renewalLoan(long clientId, long loanId) {
    var rows =
        jdbc.queryForList(
            "SELECT id,product_id,currency_code,loan_status_id FROM m_loan WHERE id=? AND"
                + " client_id=?",
            loanId,
            clientId);
    if (rows.isEmpty())
      throw invalid("renewalLoanId", "No loan of this client was found with this ID.");
    var row = rows.getFirst();
    if (((Number) row.get("loan_status_id")).intValue() != ACTIVE)
      throw invalid("renewalLoanId", "Only an active loan can be renewed.");
    return new AccountReference(
        loanId, ((Number) row.get("product_id")).longValue(), (String) row.get("currency_code"));
  }

  public AccountReference collateralAccount(long clientId, long accountId, String field) {
    var rows =
        jdbc.queryForList(
            "SELECT id,product_id,currency_code,status_enum FROM m_savings_account WHERE id=? AND"
                + " client_id=? AND deposit_type_enum=?",
            accountId,
            clientId,
            SAVINGS_DEPOSIT);
    if (rows.isEmpty())
      throw invalid(field, "No savings account of this client was found with this ID.");
    var row = rows.getFirst();
    if (((Number) row.get("status_enum")).intValue() != ACTIVE)
      throw invalid(field, "Only an active savings account can evidence liquid collateral.");
    return new AccountReference(
        accountId, ((Number) row.get("product_id")).longValue(), (String) row.get("currency_code"));
  }
}
