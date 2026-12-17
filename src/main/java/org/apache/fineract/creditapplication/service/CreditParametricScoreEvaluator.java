/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.Applicability;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.Kind;

/**
 * Deterministic v1.3 parametric-score policy. It never calls a provider: it re-evaluates the
 * evidence the orchestrator recorded and validates any points the orchestrator reported, so Mifos
 * and the orchestrator cannot silently disagree. Missing or incomplete evidence is never scored as
 * zero, and band boundaries are compared exactly with BigDecimal, without rounding.
 */
final class CreditParametricScoreEvaluator {

  static final int TOTAL_POINTS = 100;
  static final int BLOCKS = 4;
  static final String PAUSE_REASON = "COMMITMENTS_AT_OR_ABOVE_30_PERCENT_OF_INCOME";

  static final String COMPLETED = "COMPLETED";
  static final String SAT_POSITIVE = "POSITIVE";
  static final String SAT_NEGATIVE = "NEGATIVE";

  private static final BigDecimal INCOME_SHARE = new BigDecimal("0.30");
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  private static final BigDecimal TEN = BigDecimal.TEN;
  private static final BigDecimal EIGHT = BigDecimal.valueOf(8);
  private static final BigDecimal SEVEN = BigDecimal.valueOf(7);

  private CreditParametricScoreEvaluator() {}

  /** Evaluates every component and the score for the profile whose requirements apply. */
  static Result evaluate(
      final CreditCustomerProfile profile,
      final Map<CreditOriginationScoreComponent, Evidence> evidence) {
    final Map<CreditOriginationScoreComponent, ComponentResult> components =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    for (CreditOriginationScoreComponent component : CreditOriginationScoreComponent.values()) {
      components.put(component, evaluate(component, profile, evidence.get(component)));
    }

    int requiredFilters = 0;
    int satisfiedFilters = 0;
    int evaluatedBlocks = 0;
    int points = 0;
    int unevaluatedMaximum = 0;
    boolean paused = false;
    final List<String> pending = new ArrayList<>();
    if (profile == null) {
      pending.add("CUSTOMER_PROFILE");
    }
    for (ComponentResult result : components.values()) {
      final CreditOriginationScoreComponent component = result.component();
      if (result.applicability() != Applicability.REQUIRED) {
        continue;
      }
      final boolean done = result.evaluation() == Evaluation.COMPLETED;
      if (component.getKind() == Kind.FILTER) {
        requiredFilters++;
        satisfiedFilters += done ? 1 : 0;
      } else if (done) {
        evaluatedBlocks++;
        points += result.points();
      } else {
        unevaluatedMaximum += component.getMaxPoints();
      }
      paused |= result.evaluation() == Evaluation.PAUSED;
      if (!done) {
        pending.add(component.name());
      }
    }

    final boolean filtersSatisfied = profile != null && satisfiedFilters == requiredFilters;
    final boolean finalized = filtersSatisfied && evaluatedBlocks == BLOCKS && !paused;
    final Integer accumulated = filtersSatisfied ? points : null;
    Outcome projected = null;
    if (filtersSatisfied && !paused) {
      final Outcome lowest = Outcome.of(points);
      projected = lowest == Outcome.of(points + unevaluatedMaximum) ? lowest : null;
    }
    final State state;
    if (paused) {
      state = State.PAUSED;
    } else if (!filtersSatisfied) {
      state = State.FILTERS_PENDING;
    } else {
      state = finalized ? State.FINALIZED : State.IN_PROGRESS;
    }
    return new Result(
        state,
        filtersSatisfied,
        satisfiedFilters,
        requiredFilters,
        evaluatedBlocks,
        accumulated,
        finalized ? points : null,
        finalized ? Outcome.of(points) : null,
        projected,
        paused,
        paused ? PAUSE_REASON : null,
        List.copyOf(pending),
        filtersSatisfied ? components : withoutPoints(components));
  }

  /** Evaluates one component; used for the board and to validate evidence before it is stored. */
  static ComponentResult evaluate(
      final CreditOriginationScoreComponent component,
      final CreditCustomerProfile profile,
      final Evidence evidence) {
    final Applicability applicability = component.applicability(profile);
    if (applicability == Applicability.NOT_APPLICABLE) {
      return new ComponentResult(
          component, applicability, Evaluation.NOT_APPLICABLE, null, null, null, null);
    }
    final Integer required =
        component == CreditOriginationScoreComponent.BANK_STATEMENTS && profile != null
            ? profile.getRequiredStatementMonths()
            : null;
    final String status = evidence == null ? null : normalize(evidence.status());
    if (!COMPLETED.equals(status)) {
      return new ComponentResult(
          component,
          applicability,
          notCompleted(status),
          null,
          null,
          required,
          status == null ? "NO_EVIDENCE" : null);
    }
    final Measurement measurement =
        evidence.measurement() == null ? Measurement.EMPTY : evidence.measurement();
    return switch (component) {
      case BANK_STATEMENTS -> bankStatements(applicability, profile, measurement);
      case CREDIT_BUREAU ->
          scored(
              component,
              applicability,
              measurement,
              measurement.measuredValue(),
              bureauPoints(measurement.measuredValue()),
              Set.of());
      case SYNTAGE ->
          scored(
              component,
              applicability,
              measurement,
              measurement.measuredValue(),
              syntagePoints(measurement.measuredValue()),
              Set.of());
      case SAT ->
          scored(
              component,
              applicability,
              measurement,
              null,
              satPoints(measurement.resultCode()),
              Set.of());
      case PAYMENT_CAPACITY -> paymentCapacity(applicability, measurement);
      default -> new ComponentResult(component, applicability, Evaluation.COMPLETED, null, null);
    };
  }

  /** Worst delinquency category in the last 12 months: 1 = 40, 2 = 30, 3 = 10, above 3 = 0. */
  static Integer bureauPoints(final BigDecimal category) {
    if (!isWholeNumber(category) || category.signum() <= 0) {
      return null;
    }
    return switch (category.intValueExact()) {
      case 1 -> 40;
      case 2 -> 30;
      case 3 -> 10;
      default -> 0;
    };
  }

  /** Syntage score: 10 = 15; 8 to below 10 = 10; 7 to below 8 = 5; below 7 = 0. */
  static Integer syntagePoints(final BigDecimal score) {
    if (score == null || score.signum() < 0 || score.compareTo(TEN) > 0) {
      return null;
    }
    if (score.compareTo(TEN) == 0) {
      return 15;
    }
    if (score.compareTo(EIGHT) >= 0) {
      return 10;
    }
    return score.compareTo(SEVEN) >= 0 ? 5 : 0;
  }

  /** SAT tax compliance opinion: positive = 5, negative = 0. */
  static Integer satPoints(final String opinion) {
    return switch (normalize(opinion)) {
      case SAT_POSITIVE -> 5;
      case SAT_NEGATIVE -> 0;
      default -> null;
    };
  }

  /**
   * Payment / (30% of income - commitments) x 100: below 50% = 40, 50-69% = 30, 70-89% = 15, above
   * 89% = 0. Ratios strictly between 69 and 70 or between 89 and 90 fall between the written bands;
   * the local table does not decide them, so only orchestrator-reported points that match one of
   * the two adjacent bands resolve them. Commitments of at least 30% of income pause the
   * application; the ratio is then undefined and is never divided by zero.
   */
  static Capacity capacity(
      final BigDecimal payment, final BigDecimal income, final BigDecimal commitments) {
    if (payment == null
        || income == null
        || commitments == null
        || payment.signum() <= 0
        || income.signum() < 0
        || commitments.signum() < 0) {
      return Capacity.INVALID;
    }
    final BigDecimal available = income.multiply(INCOME_SHARE).subtract(commitments);
    if (available.signum() <= 0) {
      return new Capacity(true, false, null, Set.of(), null);
    }
    final BigDecimal scaled = payment.multiply(HUNDRED);
    // Display-only ratio; banding below compares exact products and never uses it.
    final BigDecimal ratio = scaled.divide(available, MathContext.DECIMAL64);
    if (scaled.compareTo(available.multiply(BigDecimal.valueOf(50))) < 0) {
      return Capacity.points(40, ratio);
    }
    if (scaled.compareTo(available.multiply(BigDecimal.valueOf(69))) <= 0) {
      return Capacity.points(30, ratio);
    }
    if (scaled.compareTo(available.multiply(BigDecimal.valueOf(70))) < 0) {
      return new Capacity(false, false, null, Set.of(30, 15), ratio);
    }
    if (scaled.compareTo(available.multiply(BigDecimal.valueOf(89))) <= 0) {
      return Capacity.points(15, ratio);
    }
    if (scaled.compareTo(available.multiply(BigDecimal.valueOf(90))) < 0) {
      return new Capacity(false, false, null, Set.of(15, 0), ratio);
    }
    return Capacity.points(0, ratio);
  }

  static String normalize(final String value) {
    return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
  }

  private static ComponentResult bankStatements(
      final Applicability applicability,
      final CreditCustomerProfile profile,
      final Measurement measurement) {
    final BigDecimal months = measurement.measuredValue();
    final CreditOriginationScoreComponent component =
        CreditOriginationScoreComponent.BANK_STATEMENTS;
    final Integer required = profile == null ? null : profile.getRequiredStatementMonths();
    if (!isWholeNumber(months) || months.signum() < 0) {
      return new ComponentResult(
          component,
          applicability,
          Evaluation.INVALID_EVIDENCE,
          null,
          null,
          required,
          "MEASUREMENT_MISSING");
    }
    if (required == null) {
      return new ComponentResult(
          component,
          applicability,
          Evaluation.PENDING,
          null,
          months,
          null,
          "CUSTOMER_PROFILE_UNRESOLVED");
    }
    final boolean sufficient = months.compareTo(BigDecimal.valueOf(required)) >= 0;
    return new ComponentResult(
        component,
        applicability,
        sufficient ? Evaluation.COMPLETED : Evaluation.PENDING,
        null,
        months,
        required,
        sufficient ? null : "INSUFFICIENT_STATEMENT_MONTHS");
  }

  private static ComponentResult paymentCapacity(
      final Applicability applicability, final Measurement measurement) {
    final CreditOriginationScoreComponent component =
        CreditOriginationScoreComponent.PAYMENT_CAPACITY;
    final Capacity capacity =
        capacity(
            measurement.paymentAmount(),
            measurement.incomeAmount(),
            measurement.commitmentsAmount());
    if (capacity.invalid()) {
      return new ComponentResult(
          component,
          applicability,
          Evaluation.INVALID_EVIDENCE,
          null,
          null,
          null,
          "MEASUREMENT_MISSING");
    }
    if (capacity.paused()) {
      return new ComponentResult(
          component, applicability, Evaluation.PAUSED, null, null, null, PAUSE_REASON);
    }
    return scored(
        component,
        applicability,
        measurement,
        capacity.ratio(),
        capacity.points(),
        capacity.ambiguousPoints());
  }

  private static ComponentResult scored(
      final CreditOriginationScoreComponent component,
      final Applicability applicability,
      final Measurement measurement,
      final BigDecimal measured,
      final Integer computed,
      final Set<Integer> ambiguousPoints) {
    final Integer reported = measurement.reportedPoints();
    if (computed != null) {
      if (reported != null && !reported.equals(computed)) {
        return new ComponentResult(
            component,
            applicability,
            Evaluation.INVALID_EVIDENCE,
            null,
            measured,
            null,
            "REPORTED_POINTS_MISMATCH");
      }
      return new ComponentResult(
          component, applicability, Evaluation.COMPLETED, computed, measured, null, null);
    }
    if (!ambiguousPoints.isEmpty()) {
      return reported != null && ambiguousPoints.contains(reported)
          ? new ComponentResult(
              component,
              applicability,
              Evaluation.COMPLETED,
              reported,
              measured,
              null,
              "RESOLVED_BY_REPORTED_POLICY")
          : new ComponentResult(
              component,
              applicability,
              Evaluation.POLICY_UNRESOLVED,
              null,
              measured,
              null,
              "RATIO_BETWEEN_POLICY_BANDS");
    }
    return new ComponentResult(
        component,
        applicability,
        Evaluation.INVALID_EVIDENCE,
        null,
        measured,
        null,
        "MEASUREMENT_MISSING");
  }

  private static Evaluation notCompleted(final String status) {
    if (status == null) {
      return Evaluation.PENDING;
    }
    return switch (status) {
      case "IN_PROGRESS" -> Evaluation.IN_PROGRESS;
      case "FAILED", "REJECTED" -> Evaluation.FAILED;
      default -> Evaluation.PENDING;
    };
  }

  private static boolean isWholeNumber(final BigDecimal value) {
    return value != null && (value.signum() == 0 || value.stripTrailingZeros().scale() <= 0);
  }

  private static Map<CreditOriginationScoreComponent, ComponentResult> withoutPoints(
      final Map<CreditOriginationScoreComponent, ComponentResult> components) {
    final Map<CreditOriginationScoreComponent, ComponentResult> masked =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    components.forEach((component, result) -> masked.put(component, result.withoutPoints()));
    return Collections.unmodifiableMap(masked);
  }

  enum Evaluation {
    COMPLETED,
    IN_PROGRESS,
    PENDING,
    FAILED,
    PAUSED,
    INVALID_EVIDENCE,
    POLICY_UNRESOLVED,
    NOT_APPLICABLE
  }

  enum State {
    FILTERS_PENDING,
    IN_PROGRESS,
    PAUSED,
    FINALIZED
  }

  /** Score outcome; PRE_APPROVED is not committee approval and never triggers disbursement. */
  enum Outcome {
    REJECTED,
    HUMAN_REVIEW,
    PRE_APPROVED;

    static Outcome of(final int points) {
      if (points >= 80) {
        return PRE_APPROVED;
      }
      return points >= 60 ? HUMAN_REVIEW : REJECTED;
    }
  }

  /** Provider measurement recorded with a component, as the orchestrator reported it. */
  record Measurement(
      BigDecimal measuredValue,
      String resultCode,
      BigDecimal paymentAmount,
      BigDecimal incomeAmount,
      BigDecimal commitmentsAmount,
      Integer reportedPoints) {

    static final Measurement EMPTY = new Measurement(null, null, null, null, null, null);
  }

  record Evidence(String status, Measurement measurement) {}

  record ComponentResult(
      CreditOriginationScoreComponent component,
      Applicability applicability,
      Evaluation evaluation,
      Integer points,
      BigDecimal measuredValue,
      Integer requiredValue,
      String detail) {

    ComponentResult(
        final CreditOriginationScoreComponent component,
        final Applicability applicability,
        final Evaluation evaluation,
        final Integer points,
        final String detail) {
      this(component, applicability, evaluation, points, null, null, detail);
    }

    ComponentResult withoutPoints() {
      return points == null
          ? this
          : new ComponentResult(
              component, applicability, evaluation, null, measuredValue, requiredValue, detail);
    }
  }

  record Capacity(
      boolean paused,
      boolean invalid,
      Integer points,
      Set<Integer> ambiguousPoints,
      BigDecimal ratio) {

    static final Capacity INVALID = new Capacity(false, true, null, Set.of(), null);

    static Capacity points(final int points, final BigDecimal ratio) {
      return new Capacity(false, false, points, Set.of(), ratio);
    }
  }

  record Result(
      State state,
      boolean filtersSatisfied,
      int satisfiedFilters,
      int requiredFilters,
      int evaluatedBlocks,
      Integer accumulatedPoints,
      Integer finalScore,
      Outcome outcome,
      Outcome projectedOutcome,
      boolean paused,
      String pauseReason,
      List<String> pendingRequirements,
      Map<CreditOriginationScoreComponent, ComponentResult> components) {}
}
