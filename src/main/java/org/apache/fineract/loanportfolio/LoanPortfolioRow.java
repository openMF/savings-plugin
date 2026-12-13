/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.apache.fineract.infrastructure.core.data.EnumOptionData;
import org.apache.fineract.portfolio.accountdetails.service.AccountEnumerations;
import org.apache.fineract.portfolio.loanaccount.data.LoanStatusEnumData;
import org.apache.fineract.portfolio.loanproduct.service.LoanEnumerations;

public record LoanPortfolioRow(
    long id,
    String accountNo,
    String externalId,
    Long clientId,
    String clientName,
    Long clientOfficeId,
    Group group,
    long loanProductId,
    String loanProductName,
    String loanOfficerName,
    LoanStatusEnumData status,
    EnumOptionData loanType,
    Currency currency,
    BigDecimal principal,
    BigDecimal annualInterestRate,
    BigDecimal interestRatePerPeriod,
    Integer numberOfRepayments,
    Timeline timeline,
    Summary summary,
    boolean inArrears,
    Map<String, Map<String, Object>> datatables) {

  public record Group(long id, String name, Long officeId) {}

  public record Currency(String code) {}

  public record Timeline(
      String actualDisbursementDate,
      String expectedDisbursementDate,
      String actualMaturityDate,
      String expectedMaturityDate,
      String submittedOnDate,
      String closedOnDate) {}

  public record Summary(
      BigDecimal principalOutstanding, BigDecimal totalOutstanding, BigDecimal totalOverdue) {}

  static LoanPortfolioRow read(ResultSet rs, Map<String, Map<String, Object>> datatables)
      throws SQLException {
    Long groupId = rs.getObject("group_id", Long.class);
    int status = rs.getInt("loan_status_id");
    return new LoanPortfolioRow(
        rs.getLong("id"),
        rs.getString("account_no"),
        rs.getString("external_id"),
        rs.getObject("client_id", Long.class),
        rs.getString("client_name"),
        rs.getObject("client_office_id", Long.class),
        groupId == null
            ? null
            : new Group(
                groupId, rs.getString("group_name"), rs.getObject("group_office_id", Long.class)),
        rs.getLong("product_id"),
        rs.getString("product_name"),
        rs.getString("officer_name"),
        LoanEnumerations.status(status),
        AccountEnumerations.loanType(rs.getInt("loan_type_enum")),
        new Currency(rs.getString("currency_code")),
        rs.getBigDecimal("principal_amount"),
        rs.getBigDecimal("annual_nominal_interest_rate"),
        rs.getBigDecimal("nominal_interest_rate_per_period"),
        rs.getObject("number_of_repayments", Integer.class),
        new Timeline(
            rs.getString("disbursedon_date"),
            rs.getString("expected_disbursedon_date"),
            rs.getString("maturedon_date"),
            rs.getString("expected_maturedon_date"),
            rs.getString("submittedon_date"),
            rs.getString("closedon_date")),
        status < 300
            ? null
            : new Summary(
                amount(rs, "principal_outstanding_derived"),
                amount(rs, "total_outstanding_derived"),
                amount(rs, "total_overdue_derived")),
        status >= 300 && rs.getDate("overdue_since_date_derived") != null,
        datatables);
  }

  private static BigDecimal amount(ResultSet rs, String field) throws SQLException {
    BigDecimal value = rs.getBigDecimal(field);
    return value == null ? BigDecimal.ZERO : value;
  }
}
