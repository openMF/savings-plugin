/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.apache.fineract.creditproduct.CreditProductPolicyValidation.invalid;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads native loan products and referenced native configuration through Fineract's tenant-routed
 * JdbcTemplate. Nothing native is ever written and no tenant state is cached.
 */
@Component
@RequiredArgsConstructor
public class CreditProductNativeAccess {
  /** Native ChargeAppliesTo.LOAN. */
  static final int CHARGE_APPLIES_TO_LOAN = 1;

  private final JdbcTemplate jdbc;

  /** Locks the native product row so concurrent policy writers serialize on it. */
  public void lock(long loanProductId) {
    if (jdbc.queryForList(
            "SELECT id FROM m_product_loan WHERE id=? FOR UPDATE", Long.class, loanProductId)
        .isEmpty()) throw new CreditProductPolicyService.NotFound();
  }

  public NativeLoanProduct product(long loanProductId) {
    if (loanProductId <= 0)
      throw invalid("loanProductId", "A positive native loan product ID is required.");
    var rows =
        jdbc.query(
            "SELECT p.id,p.name,p.short_name,p.currency_code,p.currency_digits,p.currency_multiplesof,"
                + "p.start_date,p.close_date,p.principal_amount,p.min_principal_amount,"
                + "p.max_principal_amount,p.annual_nominal_interest_rate,"
                + "p.nominal_interest_rate_per_period,p.min_nominal_interest_rate_per_period,"
                + "p.max_nominal_interest_rate_per_period,p.interest_period_frequency_enum,"
                + "p.interest_method_enum,p.amortization_method_enum,p.is_equal_amortization,"
                + "p.repay_every,p.repayment_period_frequency_enum,p.number_of_repayments,"
                + "p.min_number_of_repayments,p.max_number_of_repayments,"
                + "p.grace_on_principal_periods,p.grace_on_interest_periods,"
                + "p.grace_interest_free_periods,p.days_in_month_enum,p.days_in_year_enum,"
                + "p.loan_schedule_type,p.interest_recalculation_enabled,"
                + "p.is_linked_to_floating_interest_rates,p.enable_down_payment,"
                + "p.disbursed_amount_percentage_for_down_payment,p.hold_guarantee_funds,"
                + "p.allow_multiple_disbursals,g.mandatory_guarantee,a.id AS attributes_id,"
                + "a.amortization_method_enum AS override_amortization,"
                + "a.interest_method_enum AS override_interest_method,"
                + "a.repay_every AS override_repay_every,a.moratorium AS override_moratorium"
                + " FROM m_product_loan p"
                + " LEFT JOIN m_product_loan_guarantee_details g ON g.loan_product_id=p.id"
                + " LEFT JOIN m_product_loan_configurable_attributes a ON a.loan_product_id=p.id"
                + " WHERE p.id=?",
            (rs, row) ->
                new NativeLoanProduct(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("short_name"),
                    rs.getString("currency_code"),
                    rs.getInt("currency_digits"),
                    integer(rs, "currency_multiplesof"),
                    date(rs, "start_date"),
                    date(rs, "close_date"),
                    rs.getBigDecimal("principal_amount"),
                    rs.getBigDecimal("min_principal_amount"),
                    rs.getBigDecimal("max_principal_amount"),
                    rs.getBigDecimal("annual_nominal_interest_rate"),
                    rs.getBigDecimal("nominal_interest_rate_per_period"),
                    rs.getBigDecimal("min_nominal_interest_rate_per_period"),
                    rs.getBigDecimal("max_nominal_interest_rate_per_period"),
                    integer(rs, "interest_period_frequency_enum"),
                    integer(rs, "interest_method_enum"),
                    integer(rs, "amortization_method_enum"),
                    rs.getBoolean("is_equal_amortization"),
                    integer(rs, "repay_every"),
                    integer(rs, "repayment_period_frequency_enum"),
                    integer(rs, "number_of_repayments"),
                    integer(rs, "min_number_of_repayments"),
                    integer(rs, "max_number_of_repayments"),
                    integer(rs, "grace_on_principal_periods"),
                    integer(rs, "grace_on_interest_periods"),
                    integer(rs, "grace_interest_free_periods"),
                    integer(rs, "days_in_month_enum"),
                    integer(rs, "days_in_year_enum"),
                    rs.getString("loan_schedule_type"),
                    rs.getBoolean("interest_recalculation_enabled"),
                    rs.getBoolean("is_linked_to_floating_interest_rates"),
                    rs.getBoolean("enable_down_payment"),
                    rs.getBigDecimal("disbursed_amount_percentage_for_down_payment"),
                    rs.getBoolean("hold_guarantee_funds"),
                    rs.getBigDecimal("mandatory_guarantee"),
                    rs.getBoolean("allow_multiple_disbursals"),
                    rs.getObject("attributes_id") == null
                        ? null
                        : new NativeOverrides(
                            bool(rs, "override_amortization"),
                            bool(rs, "override_interest_method"),
                            bool(rs, "override_repay_every"),
                            bool(rs, "override_moratorium")),
                    List.of()),
            loanProductId);
    if (rows.isEmpty()) throw new CreditProductPolicyService.NotFound();
    if (rows.size() != 1)
      throw invalid("loanProductId", "Native guarantee and override details must be unique.");
    var product = rows.getFirst();
    var charges =
        jdbc.queryForList(
            "SELECT charge_id FROM m_product_loan_charge WHERE product_loan_id=? ORDER BY charge_id",
            Long.class,
            loanProductId);
    return withCharges(product, List.copyOf(charges));
  }

  /** Resolves every reference; a missing or wrongly-typed reference is rejected as invalid. */
  public NativeContext context(Policy policy, NativeLoanProduct product, LocalDate asOf) {
    List<NativeCharge> charges = new ArrayList<>();
    for (int i = 0; i < policy.fees().size(); i++)
      charges.add(charge(policy.fees().get(i).chargeId(), "fees[" + i + "].chargeId"));
    NativeTaxGroup tax = policy.vat() == null ? null : taxGroup(policy.vat().taxGroupId(), asOf);
    List<NativeProductReference> renewal = new ArrayList<>();
    if (policy.renewal().allowed())
      for (long id : policy.renewal().eligibleLoanProductIds())
        renewal.add(
            reference(
                "SELECT id,name,currency_code,close_date FROM m_product_loan WHERE id=?",
                id,
                "renewal.eligibleLoanProductIds"));
    List<NativeProductReference> savings = new ArrayList<>();
    if (policy.collateral() != null
        && policy.collateral().eligibleCollateralSavingsProductIds() != null)
      for (long id : policy.collateral().eligibleCollateralSavingsProductIds())
        savings.add(
            reference(
                "SELECT id,name,currency_code,NULL AS close_date FROM m_savings_product"
                    + " WHERE id=? AND deposit_type_enum=100",
                id,
                "collateral.eligibleCollateralSavingsProductIds"));
    List<NativeCharge> lateInterest = null;
    if (policy.lateInterest() != null) {
      lateInterest = new ArrayList<>();
      var ids = policy.lateInterest().penaltyChargeIds();
      for (int i = 0; i < ids.size(); i++)
        lateInterest.add(
            penaltyCharge(
                ids.get(i), policy.currencyCode(), "lateInterest.penaltyChargeIds[" + i + "]"));
      lateInterest = List.copyOf(lateInterest);
    }
    return new NativeContext(
        product,
        List.copyOf(charges),
        tax,
        List.copyOf(renewal),
        List.copyOf(savings),
        lateInterest);
  }

  public NativeCharge charge(long chargeId, String field) {
    var charge = loanCharge(chargeId, field);
    if (charge.penalty()) throw invalid(field, "A native non-penalty loan charge is required.");
    return charge;
  }

  /** An active native penalty loan charge in the policy currency. */
  NativeCharge penaltyCharge(long chargeId, String currencyCode, String field) {
    var charge = loanCharge(chargeId, field);
    if (!charge.penalty() || !charge.active() || !charge.currencyCode().equals(currencyCode))
      throw invalid(
          field, "An active native penalty loan charge in the policy currency is required.");
    return charge;
  }

  private NativeCharge loanCharge(long chargeId, String field) {
    var rows =
        jdbc.query(
            "SELECT id,name,currency_code,amount,charge_applies_to_enum,charge_time_enum,"
                + "charge_calculation_enum,charge_payment_mode_enum,is_penalty,is_active,min_cap,"
                + "max_cap,tax_group_id FROM m_charge WHERE id=? AND is_deleted=false",
            (rs, row) ->
                new NativeCharge(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("currency_code"),
                    rs.getBigDecimal("amount"),
                    rs.getInt("charge_applies_to_enum"),
                    rs.getInt("charge_time_enum"),
                    rs.getInt("charge_calculation_enum"),
                    integer(rs, "charge_payment_mode_enum"),
                    rs.getBoolean("is_penalty"),
                    rs.getBoolean("is_active"),
                    rs.getBigDecimal("min_cap"),
                    rs.getBigDecimal("max_cap"),
                    number(rs, "tax_group_id")),
            chargeId);
    if (rows.isEmpty()) throw invalid(field, "Native charge was not found.");
    var charge = rows.getFirst();
    if (charge.appliesTo() != CHARGE_APPLIES_TO_LOAN)
      throw invalid(field, "A native non-penalty loan charge is required.");
    return charge;
  }

  NativeTaxGroup taxGroup(long taxGroupId, LocalDate asOf) {
    var names =
        jdbc.queryForList("SELECT name FROM m_tax_group WHERE id=?", String.class, taxGroupId);
    if (names.isEmpty()) throw invalid("vat.taxGroupId", "Native tax group was not found.");
    var totals =
        jdbc.queryForMap(
            "SELECT COALESCE(SUM(r.rate),0) AS percentage,"
                + " CASE WHEN COUNT(r.rate)=COUNT(*) THEN COUNT(r.rate) ELSE 0 END AS components"
                + " FROM (SELECT CASE WHEN c.start_date IS NULL OR c.start_date<?"
                + " THEN c.percentage ELSE (SELECT h.percentage FROM m_tax_component_history h"
                + " WHERE h.tax_component_id=c.id AND h.start_date<? AND h.end_date>=?"
                + " ORDER BY h.start_date DESC,h.id DESC LIMIT 1) END AS rate"
                + " FROM m_tax_group_mappings m JOIN m_tax_component c ON c.id=m.tax_component_id"
                + " WHERE m.tax_group_id=? AND (m.start_date IS NULL OR m.start_date<?)"
                + " AND (m.end_date IS NULL OR m.end_date>=?)) r",
            Date.valueOf(asOf),
            Date.valueOf(asOf),
            Date.valueOf(asOf),
            taxGroupId,
            Date.valueOf(asOf),
            Date.valueOf(asOf));
    return new NativeTaxGroup(
        taxGroupId,
        names.getFirst(),
        new BigDecimal(totals.get("percentage").toString()).stripTrailingZeros(),
        ((Number) totals.get("components")).intValue());
  }

  /**
   * {@link #taxGroup} for many dates with three queries instead of two per date. The rules are the
   * same: a mapping applies when it starts before the date and has not ended, a component uses its
   * current percentage when that starts before the date and otherwise the history row covering the
   * date, and a group with any component lacking a rate has no active components. A missing group
   * maps every date to null.
   */
  Map<LocalDate, NativeTaxGroup> taxGroups(long taxGroupId, Collection<LocalDate> dates) {
    var names =
        jdbc.queryForList("SELECT name FROM m_tax_group WHERE id=?", String.class, taxGroupId);
    Map<LocalDate, NativeTaxGroup> result = new HashMap<>();
    if (names.isEmpty()) {
      for (var date : dates) result.put(date, null);
      return result;
    }
    record Mapping(
        long componentId, LocalDate from, LocalDate to, BigDecimal percentage, LocalDate start) {}
    record History(
        long componentId, long id, BigDecimal percentage, LocalDate from, LocalDate to) {}
    var mappings =
        jdbc.query(
            "SELECT m.tax_component_id,m.start_date,m.end_date,c.percentage,c.start_date AS"
                + " component_start FROM m_tax_group_mappings m JOIN m_tax_component c"
                + " ON c.id=m.tax_component_id WHERE m.tax_group_id=?",
            (rs, row) ->
                new Mapping(
                    rs.getLong("tax_component_id"),
                    date(rs, "start_date"),
                    date(rs, "end_date"),
                    rs.getBigDecimal("percentage"),
                    date(rs, "component_start")),
            taxGroupId);
    var history =
        jdbc.query(
            "SELECT h.tax_component_id,h.id,h.percentage,h.start_date,h.end_date"
                + " FROM m_tax_component_history h WHERE h.tax_component_id IN"
                + " (SELECT m.tax_component_id FROM m_tax_group_mappings m WHERE m.tax_group_id=?)",
            (rs, row) ->
                new History(
                    rs.getLong("tax_component_id"),
                    rs.getLong("id"),
                    rs.getBigDecimal("percentage"),
                    date(rs, "start_date"),
                    date(rs, "end_date")),
            taxGroupId);
    for (var asOf : dates) {
      BigDecimal percentage = BigDecimal.ZERO;
      int all = 0;
      int rated = 0;
      for (var m : mappings) {
        if ((m.from() != null && !m.from().isBefore(asOf))
            || (m.to() != null && m.to().isBefore(asOf))) continue;
        all++;
        BigDecimal rate =
            m.start() == null || m.start().isBefore(asOf)
                ? m.percentage()
                : history.stream()
                    .filter(
                        h ->
                            h.componentId() == m.componentId()
                                && h.from() != null
                                && h.from().isBefore(asOf)
                                && h.to() != null
                                && !h.to().isBefore(asOf))
                    .max(
                        java.util.Comparator.comparing(History::from)
                            .thenComparingLong(History::id))
                    .map(History::percentage)
                    .orElse(null);
        if (rate == null) continue;
        rated++;
        percentage = percentage.add(rate);
      }
      result.put(
          asOf,
          new NativeTaxGroup(
              taxGroupId,
              names.getFirst(),
              percentage.stripTrailingZeros(),
              rated == all ? rated : 0));
    }
    return result;
  }

  private NativeProductReference reference(String sql, long id, String field) {
    var rows =
        jdbc.query(
            sql,
            (rs, row) ->
                new NativeProductReference(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("currency_code"),
                    date(rs, "close_date")),
            id);
    if (rows.isEmpty()) throw invalid(field, "Referenced native product was not found: " + id);
    return rows.getFirst();
  }

  private static NativeLoanProduct withCharges(NativeLoanProduct p, List<Long> charges) {
    return new NativeLoanProduct(
        p.loanProductId(),
        p.name(),
        p.shortName(),
        p.currencyCode(),
        p.currencyDigits(),
        p.currencyMultiple(),
        p.startDate(),
        p.closeDate(),
        p.defaultPrincipal(),
        p.minimumPrincipal(),
        p.maximumPrincipal(),
        p.annualNominalInterestRate(),
        p.nominalInterestRatePerPeriod(),
        p.minimumNominalInterestRatePerPeriod(),
        p.maximumNominalInterestRatePerPeriod(),
        p.interestPeriodFrequency(),
        p.interestMethod(),
        p.amortizationMethod(),
        p.equalAmortization(),
        p.repaymentEvery(),
        p.repaymentFrequency(),
        p.numberOfRepayments(),
        p.minimumNumberOfRepayments(),
        p.maximumNumberOfRepayments(),
        p.graceOnPrincipalPeriods(),
        p.graceOnInterestPeriods(),
        p.graceInterestFreePeriods(),
        p.daysInMonth(),
        p.daysInYear(),
        p.loanScheduleType(),
        p.interestRecalculationEnabled(),
        p.floatingInterestRate(),
        p.nativeDownPaymentEnabled(),
        p.nativeDownPaymentPercentage(),
        p.holdGuaranteeFunds(),
        p.mandatoryGuaranteePercentage(),
        p.multipleDisbursals(),
        p.overrides(),
        charges);
  }

  private static Integer integer(ResultSet rs, String column) throws SQLException {
    var value = (Number) rs.getObject(column);
    return value == null ? null : value.intValue();
  }

  private static Long number(ResultSet rs, String column) throws SQLException {
    var value = (Number) rs.getObject(column);
    return value == null ? null : value.longValue();
  }

  private static Boolean bool(ResultSet rs, String column) throws SQLException {
    var value = rs.getObject(column);
    return value == null ? null : rs.getBoolean(column);
  }

  private static LocalDate date(ResultSet rs, String column) throws SQLException {
    var value = rs.getDate(column);
    return value == null ? null : value.toLocalDate();
  }
}
