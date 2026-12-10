/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancialAnalysisData.RateStatus.*;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.DatedCashFlow;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.Rate;
import org.apache.fineract.creditproduct.CreditFinancialAnalysisData.RateStatus;

/** Date-based annual effective return, available to policies that approve ACTUAL/365 Fixed. */
final class CreditDatedReturnCalculator {
  private static final int DAYS_IN_YEAR = 365;
  private static final int RATE_DIGITS = 8;
  private static final MathContext WORK = new MathContext(40, RoundingMode.HALF_EVEN);
  private static final BigDecimal RESIDUAL_TOLERANCE = new BigDecimal("1E-25");
  // 140 halvings over a width of 2 exceed the 40 significant working digits near 1.
  private static final int MAX_ITERATIONS = 140;
  private static final BigDecimal MAX_DISCOUNT_FACTOR = BigDecimal.TWO;

  private CreditDatedReturnCalculator() {}

  static Rate calculate(List<DatedCashFlow> cashFlows) {
    var cashByDay = new TreeMap<LocalDate, BigDecimal>();
    for (var flow : cashFlows) {
      if (flow.date() == null || flow.signedNetAmount() == null)
        return outcome(INVALID_CASH_FLOW, null, null, 0);
      cashByDay.merge(flow.date(), flow.signedNetAmount(), BigDecimal::add);
    }
    cashByDay.values().removeIf(value -> value.signum() == 0);
    if (cashByDay.size() < 2) return outcome(INVALID_CASH_FLOW, null, null, 0);

    var origin = cashByDay.firstKey();
    var terms = new ArrayList<Term>();
    int signChanges = 0;
    int previousSign = cashByDay.firstEntry().getValue().signum();
    for (var entry : cashByDay.entrySet()) {
      int sign = entry.getValue().signum();
      if (sign != previousSign) signChanges++;
      previousSign = sign;
      long days = ChronoUnit.DAYS.between(origin, entry.getKey());
      if (days > 999_999_999L) return outcome(INVALID_CASH_FLOW, null, null, 0);
      terms.add(new Term((int) days, entry.getValue()));
    }
    if (signChanges == 0) return outcome(INVALID_CASH_FLOW, null, null, 0);
    // After combining same-day flows the NPV is a sparse polynomial in the daily discount factor.
    // One sign change proves a unique positive root. With more, do not pick a rate by guess.
    if (signChanges > 1) return outcome(AMBIGUOUS_CASH_FLOW, null, null, 0);
    BigDecimal undiscounted =
        terms.stream().map(Term::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    if (undiscounted.signum() == 0)
      return outcome(CALCULATED, BigDecimal.ZERO.setScale(RATE_DIGITS), BigDecimal.ZERO, 0);
    return solve(terms);
  }

  private static Rate solve(List<Term> terms) {
    BigDecimal low = BigDecimal.ZERO;
    BigDecimal high = MAX_DISCOUNT_FACTOR;
    int lowSign = terms.getFirst().amount().signum();
    if (evaluate(terms, high).sign() == lowSign) return outcome(NON_CONVERGENT, null, null, 0);

    BigDecimal residual = null;
    for (int iteration = 1; iteration <= MAX_ITERATIONS; iteration++) {
      BigDecimal middle = low.add(high, WORK).divide(BigDecimal.TWO, WORK);
      var value = evaluate(terms, middle);
      residual = value.residual();
      if (value.sign() == lowSign) low = middle;
      else high = middle;
      if (residual.compareTo(RESIDUAL_TOLERANCE) <= 0 && low.signum() > 0) {
        BigDecimal rateLow = annualPercentage(high);
        BigDecimal rateHigh = annualPercentage(low);
        if (rateLow.equals(rateHigh) && rateLow.compareTo(BigDecimal.valueOf(-100)) > 0)
          return outcome(CALCULATED, rateLow, residual, iteration);
      }
    }
    return outcome(NON_CONVERGENT, null, residual, MAX_ITERATIONS);
  }

  private static BigDecimal annualPercentage(BigDecimal dailyDiscountFactor) {
    return BigDecimal.ONE
        .divide(dailyDiscountFactor.pow(DAYS_IN_YEAR, WORK), WORK)
        .subtract(BigDecimal.ONE, WORK)
        .movePointRight(2)
        .setScale(RATE_DIGITS, RoundingMode.HALF_EVEN);
  }

  private record Term(int days, BigDecimal amount) {}

  private record Evaluation(int sign, BigDecimal residual) {}

  private static Evaluation evaluate(List<Term> terms, BigDecimal factor) {
    // For factors above 1 divide the entire equation by the greatest power of the factor.
    boolean reverse = factor.compareTo(BigDecimal.ONE) > 0;
    BigDecimal discount = reverse ? BigDecimal.ONE.divide(factor, WORK) : factor;
    int last = terms.getLast().days();
    BigDecimal value = BigDecimal.ZERO;
    BigDecimal norm = BigDecimal.ZERO;
    for (var term : terms) {
      BigDecimal weighted =
          term.amount()
              .multiply(discount.pow(reverse ? last - term.days() : term.days(), WORK), WORK);
      value = value.add(weighted, WORK);
      norm = norm.add(weighted.abs(), WORK);
    }
    return new Evaluation(value.signum(), value.abs().divide(norm, WORK));
  }

  static Rate unavailable(RateStatus status) {
    return outcome(status, null, null, null);
  }

  private static Rate outcome(
      RateStatus status, BigDecimal rate, BigDecimal residual, Integer iterations) {
    return new Rate(
        status,
        rate,
        "DATED_NPV_ACTUAL_365_FIXED",
        "1",
        DAYS_IN_YEAR,
        WORK.getPrecision(),
        RATE_DIGITS,
        RESIDUAL_TOLERANCE,
        residual,
        iterations);
  }
}
