/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Check;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Limit;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation.Outcome;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.springframework.stereotype.Component;

/**
 * Compares a batch with the limits of its service and of its business date. Reaching a maximum is
 * allowed and exceeding it is not; the reinforced review starts at the warning amount itself. A
 * missing limit never counts as "no limit".
 */
@Component
class LimitTreasuryAuthorizationPolicy implements TreasuryAuthorizationPolicy {

  @Override
  public TreasuryLimitEvaluation evaluate(
      TreasuryConfiguration configuration,
      Figures figures,
      Map<TreasuryClassification, Usage> submitted) {
    var service = configuration.service(figures.serviceCode());
    var account = service == null ? null : configuration.account(service.accountReference());
    if (account == null || service.limits() == null || configuration.authorization() == null)
      return new TreasuryLimitEvaluation(
          TreasuryRisk.UNAVAILABLE, null, List.of("SERVICE_NOT_CONFIGURED"), List.of());

    boolean exceptions = configuration.exceptionsAllowed();
    var limits = service.limits();
    List<Check> checks = new ArrayList<>();
    checks.add(
        check(
            exceptions,
            Limit.TRANSACTION,
            null,
            figures.largestAmount(),
            null,
            limits.maximumTransactionAmount(),
            limits.ceilingTransactionAmount()));
    checks.add(
        check(
            exceptions,
            Limit.BATCH,
            null,
            figures.totalAmount(),
            limits.warningBatchAmount(),
            limits.maximumBatchAmount(),
            limits.ceilingBatchAmount()));
    checks.add(
        check(
            exceptions,
            Limit.ITEM,
            null,
            BigDecimal.valueOf(figures.items()),
            null,
            count(limits.maximumBatchItems()),
            count(limits.ceilingBatchItems())));

    var batch = new Usage(figures.totalAmount(), figures.items());
    var daily =
        configuration.dailyLimits().stream()
            .filter(limit -> account.currencyCode().equals(limit.currencyCode()))
            .filter(
                limit ->
                    limit.classification() == null
                        || limit.classification() == service.classification())
            .toList();
    for (var limit : daily) {
      var others =
          limit.classification() == null
              ? submitted.values().stream().reduce(Usage.NONE, Usage::plus)
              : submitted.getOrDefault(limit.classification(), Usage.NONE);
      var day = others.plus(batch);
      checks.add(
          check(
              exceptions,
              Limit.DAILY,
              limit.classification(),
              day.amount(),
              limit.warningAmount(),
              limit.maximumAmount(),
              limit.ceilingAmount()));
      checks.add(
          check(
              exceptions,
              Limit.DAILY_OPERATION,
              limit.classification(),
              BigDecimal.valueOf(day.operations()),
              null,
              count(limit.maximumOperations()),
              count(limit.ceilingOperations())));
    }
    if (daily.stream().noneMatch(limit -> limit.classification() == null))
      checks.add(check(exceptions, Limit.DAILY, null, figures.totalAmount(), null, null, null));
    return conclude(checks);
  }

  private static Check check(
      boolean exceptions,
      Limit limit,
      TreasuryClassification classification,
      BigDecimal evaluated,
      BigDecimal warning,
      BigDecimal maximum,
      BigDecimal ceiling) {
    // Without exceptions the maximum is final, whatever ceiling is stated.
    var end = exceptions ? ceiling : maximum;
    Outcome outcome;
    if (maximum == null || end == null) outcome = Outcome.NOT_CONFIGURED;
    else if (evaluated.compareTo(end) > 0) outcome = Outcome.PROHIBITED;
    else if (evaluated.compareTo(maximum) > 0) outcome = Outcome.EXCEEDED;
    else if (warning != null && evaluated.compareTo(warning) >= 0) outcome = Outcome.WARNING;
    else outcome = Outcome.WITHIN;
    return new Check(
        limit, classification, evaluated, warning, maximum, exceptions ? ceiling : null, outcome);
  }

  private static TreasuryLimitEvaluation conclude(List<Check> checks) {
    var reasons =
        checks.stream()
            .filter(check -> check.outcome() != Outcome.WITHIN)
            .map(LimitTreasuryAuthorizationPolicy::reason)
            .distinct()
            .toList();
    TreasuryRisk risk;
    Requirement requirement;
    if (any(checks, Outcome.NOT_CONFIGURED)) {
      risk = TreasuryRisk.UNAVAILABLE;
      requirement = null;
    } else if (any(checks, Outcome.PROHIBITED)) {
      risk = TreasuryRisk.RED;
      requirement = null;
    } else if (any(checks, Outcome.EXCEEDED)) {
      risk = TreasuryRisk.RED;
      requirement = Requirement.EXCEPTION;
    } else if (any(checks, Outcome.WARNING)) {
      risk = TreasuryRisk.AMBER;
      requirement = Requirement.REINFORCED;
    } else {
      risk = TreasuryRisk.GREEN;
      requirement = Requirement.STANDARD;
    }
    return new TreasuryLimitEvaluation(risk, requirement, reasons, List.copyOf(checks));
  }

  private static boolean any(List<Check> checks, Outcome outcome) {
    return checks.stream().anyMatch(check -> check.outcome() == outcome);
  }

  private static String reason(Check check) {
    String limit = check.limit().name();
    return switch (check.outcome()) {
      case WARNING ->
          check.limit() == Limit.BATCH ? "WARNING_AMOUNT_REACHED" : limit + "_WARNING_REACHED";
      case NOT_CONFIGURED -> limit + "_LIMIT_NOT_CONFIGURED";
      case PROHIBITED ->
          limit + (check.ceiling() == null ? "_LIMIT_EXCEEDED" : "_CEILING_EXCEEDED");
      default -> limit + "_LIMIT_EXCEEDED";
    };
  }

  private static BigDecimal count(Integer value) {
    return value == null ? null : BigDecimal.valueOf(value);
  }
}
