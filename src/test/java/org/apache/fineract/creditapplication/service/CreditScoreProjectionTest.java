/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.BANK_STATEMENTS;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.CREDIT_BUREAU;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.IDENTITY;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.PAYMENT_CAPACITY;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.SAT;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.SYNTAGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.BureauRequirement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evaluation;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evidence;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Outcome;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Projection;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Result;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Scenario;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the score can still become, and the updated bureau query of a renewal (v1.4). */
class CreditScoreProjectionTest {

  private static final CreditCustomerProfile PERSON = CreditCustomerProfile.NATURAL_PERSON;
  private static final BureauRequirement OUTDATED = new BureauRequirement(true, false, false);

  @Test
  void bureauAndCapacityAt40EachGuaranteePreApprovalWithoutAFinalScore() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.remove(SYNTAGE);
    evidence.remove(SAT);

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.IN_PROGRESS, result.state());
    assertNull(result.finalScore());
    assertNull(result.outcome());
    assertEquals(80, result.accumulatedPoints());
    assertNull(result.provisionalPoints());
    final Projection projection = result.projection();
    assertEquals(80, projection.minimum());
    assertEquals(100, projection.maximum());
    assertFalse(projection.provisional());
    assertEquals(List.of(Outcome.PRE_APPROVED), projection.possibleOutcomes());
    assertEquals(Outcome.PRE_APPROVED, projection.guaranteedOutcome());
    assertEquals(List.of(SYNTAGE, SAT), projection.pendingBlocks());
    assertEquals(List.of(100, 80), points(projection));
    assertEquals(Map.of(SYNTAGE, 15, SAT, 5), projection.scenarios().getFirst().blocks());
  }

  @Test
  void aRenewalAwaitingItsBureauQueryListsEveryResultOfThatBlockAsProvisional() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(SYNTAGE, measured("9"));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence, OUTDATED);

    assertEquals(State.FILTERS_PENDING, result.state());
    assertEquals(3, result.requiredFilters());
    assertEquals(2, result.satisfiedFilters());
    assertEquals(List.of("UPDATED_BUREAU", "CREDIT_BUREAU"), result.pendingRequirements());
    assertNull(result.accumulatedPoints());
    assertNull(result.finalScore());
    assertNull(result.projectedOutcome());
    assertEquals(55, result.provisionalPoints());
    assertEquals(Map.of(PAYMENT_CAPACITY, 40, SYNTAGE, 10, SAT, 5), result.provisionalBlocks());
    assertEquals(Evaluation.PENDING, result.components().get(CREDIT_BUREAU).evaluation());
    assertEquals("UPDATED_BUREAU_REQUIRED", result.components().get(CREDIT_BUREAU).detail());
    assertNull(result.components().get(CREDIT_BUREAU).measuredValue());
    final Projection projection = result.projection();
    assertTrue(projection.provisional());
    assertEquals(List.of(95, 85, 65, 55), points(projection));
    assertEquals(
        List.of(Outcome.PRE_APPROVED, Outcome.HUMAN_REVIEW, Outcome.REJECTED),
        projection.possibleOutcomes());
    assertNull(projection.guaranteedOutcome());
  }

  @Test
  void anUpdatedQueryCountsAsOneMoreSatisfiedFilterAndFinalizesTheScore() {
    final Result result =
        CreditParametricScoreEvaluator.evaluate(
            PERSON, complete(), new BureauRequirement(true, true, true));

    assertEquals(State.FINALIZED, result.state());
    assertEquals(3, result.requiredFilters());
    assertEquals(3, result.satisfiedFilters());
    assertEquals(100, result.finalScore());
    assertNull(result.projection());
    assertNull(result.provisionalPoints());
  }

  @Test
  void anUpdatedQueryDoesNotScoreEvidenceOfAnEarlierOne() {
    final Result result =
        CreditParametricScoreEvaluator.evaluate(
            PERSON, complete(), new BureauRequirement(true, true, false));

    assertEquals(State.IN_PROGRESS, result.state());
    assertEquals(List.of("CREDIT_BUREAU"), result.pendingRequirements());
    assertEquals(60, result.accumulatedPoints());
    assertEquals(List.of(100, 90, 70, 60), points(result.projection()));
  }

  @Test
  void aMissingFilterMakesEvenACompleteSetOfBlocksProvisional() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(BANK_STATEMENTS, measured("2"));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.FILTERS_PENDING, result.state());
    assertNull(result.accumulatedPoints());
    assertNull(result.finalScore());
    assertNull(result.projectedOutcome());
    assertEquals(100, result.provisionalPoints());
    assertTrue(result.projection().provisional());
    assertEquals(List.of(100), points(result.projection()));
    assertTrue(
        result.components().values().stream().allMatch(component -> component.points() == null));
  }

  @Test
  void nothingEvaluatedHasNoProvisionalPointsInsteadOfZero() {
    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, Map.of());

    assertNull(result.provisionalPoints());
    assertEquals(0, result.projection().minimum());
    assertEquals(100, result.projection().maximum());
    // The highest and lowest score of each of the three outcomes.
    assertEquals(List.of(100, 80, 75, 60, 55, 0), points(result.projection()));
  }

  @Test
  void anUnresolvedCapacityRatioOnlyProjectsItsTwoAdjacentBands() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(PAYMENT_CAPACITY, capacity("69.5", "1000", "200"));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(
        Evaluation.POLICY_UNRESOLVED, result.components().get(PAYMENT_CAPACITY).evaluation());
    assertNull(result.finalScore());
    assertEquals(List.of(90, 75), points(result.projection()));
  }

  @Test
  void aPausedApplicationHasNoProjection() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(PAYMENT_CAPACITY, capacity("37", "1000", "300"));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.PAUSED, result.state());
    assertNull(result.projection());
    assertNull(result.provisionalPoints());
  }

  @ParameterizedTest
  @CsvSource({
    "59, REJECTED",
    "60, HUMAN_REVIEW",
    "79, HUMAN_REVIEW",
    "80, PRE_APPROVED",
    "0, REJECTED",
    "100, PRE_APPROVED"
  })
  void outcomeBoundaries(final int points, final Outcome outcome) {
    assertEquals(outcome, Outcome.of(points));
  }

  private static List<Integer> points(final Projection projection) {
    return projection.scenarios().stream().map(Scenario::points).toList();
  }

  private static Map<CreditOriginationScoreComponent, Evidence> complete() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    evidence.put(IDENTITY, new Evidence("COMPLETED", Measurement.EMPTY));
    evidence.put(BANK_STATEMENTS, measured("3"));
    evidence.put(CREDIT_BUREAU, measured("1"));
    evidence.put(PAYMENT_CAPACITY, capacity("37", "1000", "200"));
    evidence.put(SYNTAGE, measured("10"));
    evidence.put(
        SAT, new Evidence("COMPLETED", new Measurement(null, "POSITIVE", null, null, null, null)));
    return evidence;
  }

  private static Evidence measured(final String value) {
    return new Evidence(
        "COMPLETED", new Measurement(new BigDecimal(value), null, null, null, null, null));
  }

  private static Evidence capacity(
      final String payment, final String income, final String commitments) {
    return new Evidence(
        "COMPLETED",
        new Measurement(
            null,
            null,
            new BigDecimal(payment),
            new BigDecimal(income),
            new BigDecimal(commitments),
            null));
  }
}
