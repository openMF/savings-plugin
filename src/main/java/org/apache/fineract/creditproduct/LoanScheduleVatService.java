/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Charge;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Inputs;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.Installment;
import org.apache.fineract.creditproduct.LoanScheduleVatCalculator.InstallmentCharge;
import org.apache.fineract.creditproduct.LoanScheduleVatData.Breakdown;
import org.apache.fineract.creditproduct.LoanScheduleVatData.PolicyReference;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads one loan's native schedule, charges and charge tax details in a fixed number of queries,
 * whatever the number of installments, and never writes. Access is the native loan read: READ_LOAN
 * and the loan's office within the user's office hierarchy.
 */
@Service
@RequiredArgsConstructor
public class LoanScheduleVatService {
  private final PlatformSecurityContext security;
  private final LoanReadPlatformService loans;
  private final CreditProductPolicyVersions versions;
  private final CreditProductNativeAccess nativeAccess;
  private final JdbcTemplate jdbc;

  @Transactional(readOnly = true)
  public Breakdown breakdown(long loanId) {
    security.authenticatedUser().validateHasReadPermission("LOAN");
    if (loanId <= 0) throw new LoanNotFoundException(loanId);
    // Native read: throws LoanNotFoundException outside the user's office hierarchy.
    var loan = loans.retrieveOne(loanId);
    long productId = loan.getLoanProductId();
    LocalDate submitted = loan.getTimeline().getSubmittedOnDate();
    var version = submitted == null ? null : versions.effective(productId, submitted);
    var policy = version == null ? null : version.policy();
    var installments = installments(loanId);
    var vat = policy == null ? null : policy.vat();
    Map<LocalDate, CreditProductPolicyData.NativeTaxGroup> groups =
        vat != null && Boolean.TRUE.equals(vat.applyToInterest())
            ? nativeAccess.taxGroups(
                vat.taxGroupId(),
                installments.stream().map(Installment::dueDate).distinct().toList())
            : Map.of();
    return LoanScheduleVatCalculator.calculate(
        new Inputs(
            loanId,
            loan.getAccountNo(),
            productId,
            loan.getCurrency().getCode(),
            loan.getCurrency().getDecimalPlaces(),
            MoneyHelper.getRoundingMode(),
            submitted,
            DateUtils.getBusinessLocalDate(),
            version == null
                ? null
                : new PolicyReference(
                    productId, version.version(), version.effectiveFrom(), version.policyHash()),
            policy,
            installments,
            charges(loanId),
            installmentCharges(loanId),
            groups::get));
  }

  private List<Installment> installments(long loanId) {
    return jdbc.query(
        "SELECT installment,fromdate,duedate,is_down_payment,completed_derived,"
            + "obligations_met_on_date,principal_amount,interest_amount,interest_waived_derived,"
            + "interest_writtenoff_derived,fee_charges_amount,penalty_charges_amount"
            + " FROM m_loan_repayment_schedule WHERE loan_id=? ORDER BY installment",
        (rs, row) ->
            new Installment(
                rs.getInt("installment"),
                date(rs, "fromdate"),
                date(rs, "duedate"),
                rs.getBoolean("is_down_payment"),
                rs.getBoolean("completed_derived"),
                date(rs, "obligations_met_on_date"),
                rs.getBigDecimal("principal_amount"),
                rs.getBigDecimal("interest_amount"),
                rs.getBigDecimal("interest_waived_derived"),
                rs.getBigDecimal("interest_writtenoff_derived"),
                rs.getBigDecimal("fee_charges_amount"),
                rs.getBigDecimal("penalty_charges_amount")),
        loanId);
  }

  private List<Charge> charges(long loanId) {
    return jdbc.query(
        "SELECT lc.id,lc.charge_id,c.name,lc.is_penalty,lc.charge_time_enum,"
            + "lc.due_for_collection_as_of_date,lc.amount,lc.amount_paid_derived,"
            + "lc.amount_waived_derived,lc.amount_writtenoff_derived,"
            + "(SELECT COALESCE(SUM(d.amount),0) FROM m_loan_charge_tax_details d"
            + " WHERE d.loan_charge_id=lc.id) AS tax"
            + " FROM m_loan_charge lc JOIN m_charge c ON c.id=lc.charge_id"
            + " WHERE lc.loan_id=? AND lc.is_active=true ORDER BY lc.id",
        (rs, row) ->
            new Charge(
                rs.getLong("id"),
                rs.getLong("charge_id"),
                rs.getString("name"),
                rs.getBoolean("is_penalty"),
                rs.getInt("charge_time_enum"),
                date(rs, "due_for_collection_as_of_date"),
                rs.getBigDecimal("amount"),
                rs.getBigDecimal("amount_paid_derived"),
                rs.getBigDecimal("amount_waived_derived"),
                rs.getBigDecimal("amount_writtenoff_derived"),
                new BigDecimal(rs.getBigDecimal("tax").toPlainString())),
        loanId);
  }

  private List<InstallmentCharge> installmentCharges(long loanId) {
    return jdbc.query(
        "SELECT ic.loan_charge_id,s.installment,ic.amount,ic.amount_paid_derived,"
            + "ic.amount_waived_derived,ic.amount_writtenoff_derived"
            + " FROM m_loan_installment_charge ic"
            + " JOIN m_loan_repayment_schedule s ON s.id=ic.loan_schedule_id"
            + " JOIN m_loan_charge lc ON lc.id=ic.loan_charge_id"
            + " WHERE s.loan_id=? AND lc.is_active=true ORDER BY ic.loan_charge_id,s.installment",
        (rs, row) ->
            new InstallmentCharge(
                rs.getLong("loan_charge_id"),
                rs.getInt("installment"),
                rs.getBigDecimal("amount"),
                rs.getBigDecimal("amount_paid_derived"),
                rs.getBigDecimal("amount_waived_derived"),
                rs.getBigDecimal("amount_writtenoff_derived")),
        loanId);
  }

  private static LocalDate date(ResultSet rs, String column) throws SQLException {
    var value = rs.getDate(column);
    return value == null ? null : value.toLocalDate();
  }
}
