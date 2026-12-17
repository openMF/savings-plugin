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
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.LEGAL_DOCUMENTATION;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.PAYMENT_CAPACITY;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.RPC;
import static org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.RUG;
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
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.Applicability;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Capacity;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evaluation;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evidence;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Outcome;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Result;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class CreditParametricScoreEvaluatorTest {

  private static final CreditCustomerProfile PERSON = CreditCustomerProfile.NATURAL_PERSON;

  // --- Acceptance criteria -------------------------------------------------------------------

  @Test
  void acceptance1BureauOneCapacity37Syntage10PositiveSatScores100PreApproved() {
    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, complete());

    assertEquals(State.FINALIZED, result.state());
    assertEquals(Integer.valueOf(100), result.finalScore());
    assertEquals(Integer.valueOf(100), result.accumulatedPoints());
    assertEquals(Outcome.PRE_APPROVED, result.outcome());
    assertEquals(4, result.evaluatedBlocks());
    assertEquals(List.of(), result.pendingRequirements());
    assertEquals(
        new BigDecimal("37"),
        result.components().get(PAYMENT_CAPACITY).measuredValue().stripTrailingZeros());
    assertEquals(Integer.valueOf(40), result.components().get(PAYMENT_CAPACITY).points());
  }

  @Test
  void acceptance2TwoMonthsOfStatementsForANaturalPersonWithholdTheScore() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(BANK_STATEMENTS, completed(months(2)));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.FILTERS_PENDING, result.state());
    assertFalse(result.filtersSatisfied());
    assertNull(result.accumulatedPoints());
    assertNull(result.finalScore());
    assertNull(result.outcome());
    assertNull(result.projectedOutcome());
    assertEquals(Evaluation.PENDING, result.components().get(BANK_STATEMENTS).evaluation());
    assertEquals(
        "INSUFFICIENT_STATEMENT_MONTHS", result.components().get(BANK_STATEMENTS).detail());
    assertEquals(Integer.valueOf(3), result.components().get(BANK_STATEMENTS).requiredValue());
    // Block points are withheld too while a mandatory filter is unsatisfied.
    assertTrue(result.components().values().stream().allMatch(c -> c.points() == null));
    assertEquals(List.of("BANK_STATEMENTS"), result.pendingRequirements());
  }

  @Test
  void acceptance3SyntageExactlyEightAwardsTenPoints() {
    assertEquals(Integer.valueOf(10), CreditParametricScoreEvaluator.syntagePoints(decimal("8")));
    assertEquals(
        Integer.valueOf(10), CreditParametricScoreEvaluator.syntagePoints(decimal("8.000")));
  }

  @Test
  void acceptance4CommitmentsEqualToThirtyPercentOfIncomePauseProgression() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(PAYMENT_CAPACITY, completed(capacity("37", "1000", "300")));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.PAUSED, result.state());
    assertTrue(result.paused());
    assertEquals(CreditParametricScoreEvaluator.PAUSE_REASON, result.pauseReason());
    assertNull(result.finalScore());
    assertNull(result.outcome());
    assertNull(result.projectedOutcome());
    assertEquals(Evaluation.PAUSED, result.components().get(PAYMENT_CAPACITY).evaluation());
    assertNull(result.components().get(PAYMENT_CAPACITY).measuredValue());
    assertEquals(List.of("PAYMENT_CAPACITY"), result.pendingRequirements());
  }

  @Test
  void acceptance5PendingRugDoesNotBlockCompletion() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(RUG, new Evidence("PENDING", Measurement.EMPTY));
    evidence.remove(RPC);

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.FINALIZED, result.state());
    assertEquals(Evaluation.PENDING, result.components().get(RUG).evaluation());
    assertEquals(Applicability.OPTIONAL, result.components().get(RUG).applicability());
    assertNull(result.components().get(RUG).points());
  }

  // --- Block boundaries ----------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({"1, 40", "2, 30", "3, 10", "4, 0", "9, 0", "2.000, 30"})
  void bureauPointsFollowTheWorstDelinquencyCategory(final String category, final int points) {
    assertEquals(
        Integer.valueOf(points), CreditParametricScoreEvaluator.bureauPoints(decimal(category)));
  }

  @ParameterizedTest
  @CsvSource({"0", "-1", "1.5"})
  void invalidBureauCategoriesAreNeverScored(final String category) {
    assertNull(CreditParametricScoreEvaluator.bureauPoints(decimal(category)));
  }

  @ParameterizedTest
  @CsvSource({
    "10, 15",
    "9.99, 10",
    "8, 10",
    "7.99, 5",
    "7, 5",
    "6.99, 0",
    "0, 0",
  })
  void syntageBoundaries(final String score, final int points) {
    assertEquals(
        Integer.valueOf(points), CreditParametricScoreEvaluator.syntagePoints(decimal(score)));
  }

  @ParameterizedTest
  @CsvSource({"10.01", "-0.01"})
  void syntageOutOfRangeIsNeverScored(final String score) {
    assertNull(CreditParametricScoreEvaluator.syntagePoints(decimal(score)));
  }

  @Test
  void satOpinionScoresFiveOrZero() {
    assertEquals(Integer.valueOf(5), CreditParametricScoreEvaluator.satPoints("positive"));
    assertEquals(Integer.valueOf(0), CreditParametricScoreEvaluator.satPoints("NEGATIVE"));
    assertNull(CreditParametricScoreEvaluator.satPoints("PENDING"));
    assertNull(CreditParametricScoreEvaluator.satPoints(null));
  }

  /** Income 1000 and commitments 200 leave 100 available, so payment equals the ratio. */
  @ParameterizedTest
  @CsvSource({
    "49.99, 40",
    "50, 30",
    "69, 30",
    "70, 15",
    "89, 15",
    "90, 0",
    "150, 0",
  })
  void paymentCapacityBandsCompareExactly(final String payment, final int points) {
    final Capacity capacity =
        CreditParametricScoreEvaluator.capacity(decimal(payment), decimal("1000"), decimal("200"));

    assertEquals(Integer.valueOf(points), capacity.points());
    assertFalse(capacity.paused());
  }

  @ParameterizedTest
  @CsvSource({"69.5, 30, 15", "69.000001, 30, 15", "89.5, 15, 0"})
  void ratiosBetweenWrittenBandsAreLeftToTheAuthoritativePolicy(
      final String payment, final int upper, final int lower) {
    final Capacity capacity =
        CreditParametricScoreEvaluator.capacity(decimal(payment), decimal("1000"), decimal("200"));

    assertNull(capacity.points());
    assertEquals(java.util.Set.of(upper, lower), capacity.ambiguousPoints());

    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(PAYMENT_CAPACITY, completed(capacity(payment, "1000", "200")));
    final Result unresolved = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);
    assertEquals(
        Evaluation.POLICY_UNRESOLVED, unresolved.components().get(PAYMENT_CAPACITY).evaluation());
    assertEquals(State.IN_PROGRESS, unresolved.state());
    assertNull(unresolved.finalScore());

    evidence.put(PAYMENT_CAPACITY, completed(withPoints(capacity(payment, "1000", "200"), lower)));
    final Result resolved = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);
    assertEquals(Integer.valueOf(lower), resolved.components().get(PAYMENT_CAPACITY).points());
    assertEquals(
        "RESOLVED_BY_REPORTED_POLICY", resolved.components().get(PAYMENT_CAPACITY).detail());
    assertEquals(State.FINALIZED, resolved.state());

    evidence.put(PAYMENT_CAPACITY, completed(withPoints(capacity(payment, "1000", "200"), 40)));
    assertEquals(
        Evaluation.POLICY_UNRESOLVED,
        CreditParametricScoreEvaluator.evaluate(PERSON, evidence)
            .components()
            .get(PAYMENT_CAPACITY)
            .evaluation());
  }

  @ParameterizedTest
  @CsvSource({
    "1000, 300", // exactly 30%: denominator zero
    "1000, 450", // above 30%: negative denominator
    "0, 0", // no income
  })
  void commitmentsOfAtLeastThirtyPercentPauseWithoutDividing(
      final String income, final String commitments) {
    final Capacity capacity =
        CreditParametricScoreEvaluator.capacity(
            decimal("10"), decimal(income), decimal(commitments));

    assertTrue(capacity.paused());
    assertNull(capacity.points());
    assertNull(capacity.ratio());
  }

  @ParameterizedTest
  @CsvSource({"0, 1000, 0", "-1, 1000, 0", "10, -1, 0", "10, 1000, -1"})
  void invalidCapacityInputsAreNotEvidence(
      final String payment, final String income, final String commitments) {
    assertTrue(
        CreditParametricScoreEvaluator.capacity(
                decimal(payment), decimal(income), decimal(commitments))
            .invalid());
    assertTrue(CreditParametricScoreEvaluator.capacity(null, decimal(income), null).invalid());
  }

  // --- Outcomes and completion rules --------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
    "0, REJECTED",
    "59, REJECTED",
    "60, HUMAN_REVIEW",
    "79, HUMAN_REVIEW",
    "80, PRE_APPROVED",
    "100, PRE_APPROVED"
  })
  void outcomeBands(final int points, final Outcome outcome) {
    assertEquals(outcome, Outcome.of(points));
  }

  @Test
  void finalizedLowerScoresMapToReviewAndRejection() {
    final Map<CreditOriginationScoreComponent, Evidence> review = complete();
    // Bureau 2 = 30, capacity 37% = 40, Syntage 7.5 = 5, negative SAT = 0.
    review.put(CREDIT_BUREAU, completed(value("2")));
    review.put(SYNTAGE, completed(value("7.5")));
    review.put(SAT, completed(opinion("NEGATIVE")));
    final Result humanReview = CreditParametricScoreEvaluator.evaluate(PERSON, review);
    assertEquals(Integer.valueOf(75), humanReview.finalScore());
    assertEquals(Outcome.HUMAN_REVIEW, humanReview.outcome());

    // Capacity 95% = 0.
    review.put(PAYMENT_CAPACITY, completed(capacity("95", "1000", "200")));
    final Result rejected = CreditParametricScoreEvaluator.evaluate(PERSON, review);
    assertEquals(Integer.valueOf(35), rejected.finalScore());
    assertEquals(Outcome.REJECTED, rejected.outcome());
  }

  @ParameterizedTest
  @EnumSource(
      value = CreditOriginationScoreComponent.class,
      names = {"CREDIT_BUREAU", "PAYMENT_CAPACITY", "SYNTAGE", "SAT"})
  void everyBlockMustBeEvaluatedAndMissingEvidenceIsNeverZero(
      final CreditOriginationScoreComponent missing) {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.remove(missing);

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(State.IN_PROGRESS, result.state());
    assertEquals(3, result.evaluatedBlocks());
    assertNull(result.finalScore());
    assertNull(result.components().get(missing).points());
    assertEquals("NO_EVIDENCE", result.components().get(missing).detail());
    assertEquals(List.of(missing.name()), result.pendingRequirements());
    assertEquals(Integer.valueOf(100 - missing.getMaxPoints()), result.accumulatedPoints());
  }

  @Test
  void accumulatedPointsProjectAnOutcomeOnlyWhenRemainingBlocksCannotChangeIt() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.remove(SYNTAGE);
    evidence.remove(SAT);
    final Result preApproved = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);
    assertEquals(Integer.valueOf(80), preApproved.accumulatedPoints());
    assertEquals(Outcome.PRE_APPROVED, preApproved.projectedOutcome());
    assertNull(preApproved.outcome());

    // Bureau 3 = 10 plus capacity 40 = 50, and up to 70 once Syntage and SAT are evaluated.
    evidence.put(CREDIT_BUREAU, completed(value("3")));
    final Result open = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);
    assertEquals(Integer.valueOf(50), open.accumulatedPoints());
    assertNull(open.projectedOutcome());
  }

  @Test
  void completedBlocksWithoutTheirMeasurementAreInvalidNotZero() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(CREDIT_BUREAU, completed(Measurement.EMPTY));
    evidence.put(SAT, completed(opinion("MAYBE")));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(Evaluation.INVALID_EVIDENCE, result.components().get(CREDIT_BUREAU).evaluation());
    assertEquals("MEASUREMENT_MISSING", result.components().get(CREDIT_BUREAU).detail());
    assertEquals(Evaluation.INVALID_EVIDENCE, result.components().get(SAT).evaluation());
    assertEquals(2, result.evaluatedBlocks());
    assertNull(result.finalScore());
  }

  @Test
  void reportedPointsMustAgreeWithThePolicy() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(CREDIT_BUREAU, completed(withPoints(value("1"), 40)));
    assertEquals(
        State.FINALIZED, CreditParametricScoreEvaluator.evaluate(PERSON, evidence).state());

    evidence.put(CREDIT_BUREAU, completed(withPoints(value("1"), 30)));
    final Result mismatch = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);
    assertEquals(
        Evaluation.INVALID_EVIDENCE, mismatch.components().get(CREDIT_BUREAU).evaluation());
    assertEquals("REPORTED_POINTS_MISMATCH", mismatch.components().get(CREDIT_BUREAU).detail());
    assertNull(mismatch.finalScore());
  }

  @Test
  void nonCompletedStatusesMapToTheirEvaluation() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();
    evidence.put(SYNTAGE, new Evidence("in_progress", Measurement.EMPTY));
    evidence.put(SAT, new Evidence("REJECTED", Measurement.EMPTY));
    evidence.put(IDENTITY, new Evidence("FAILED", Measurement.EMPTY));

    final Result result = CreditParametricScoreEvaluator.evaluate(PERSON, evidence);

    assertEquals(Evaluation.IN_PROGRESS, result.components().get(SYNTAGE).evaluation());
    assertEquals(Evaluation.FAILED, result.components().get(SAT).evaluation());
    assertEquals(Evaluation.FAILED, result.components().get(IDENTITY).evaluation());
    assertEquals(State.FILTERS_PENDING, result.state());
    assertEquals(List.of("IDENTITY", "SYNTAGE", "SAT"), result.pendingRequirements());
  }

  // --- Profile-dependent requirements -------------------------------------------------------

  @Test
  void soleProprietorshipSharesNaturalPersonRequirements() {
    final Result result =
        CreditParametricScoreEvaluator.evaluate(
            CreditCustomerProfile.SOLE_PROPRIETORSHIP, complete());

    assertEquals(State.FINALIZED, result.state());
    assertEquals(2, result.requiredFilters());
    assertEquals(
        Evaluation.NOT_APPLICABLE, result.components().get(LEGAL_DOCUMENTATION).evaluation());
    assertEquals(Applicability.OPTIONAL, result.components().get(RPC).applicability());
  }

  @Test
  void legalEntitiesNeedSixMonthsAndTheLegalDocumentationFilter() {
    final CreditCustomerProfile entity = CreditCustomerProfile.LEGAL_ENTITY;
    final Map<CreditOriginationScoreComponent, Evidence> evidence = complete();

    Result result = CreditParametricScoreEvaluator.evaluate(entity, evidence);
    assertEquals(State.FILTERS_PENDING, result.state());
    assertEquals(3, result.requiredFilters());
    assertEquals(List.of("BANK_STATEMENTS", "LEGAL_DOCUMENTATION"), result.pendingRequirements());
    assertEquals(Integer.valueOf(6), result.components().get(BANK_STATEMENTS).requiredValue());
    // RPC is part of the legal filter for legal entities, not a separate informational query.
    assertEquals(Applicability.NOT_APPLICABLE, result.components().get(RPC).applicability());

    evidence.put(BANK_STATEMENTS, completed(months(6)));
    evidence.put(LEGAL_DOCUMENTATION, completed(Measurement.EMPTY));
    result = CreditParametricScoreEvaluator.evaluate(entity, evidence);
    assertEquals(State.FINALIZED, result.state());
    assertEquals(Integer.valueOf(100), result.finalScore());
  }

  @Test
  void anUnresolvedProfileNeverSatisfiesTheFilters() {
    final Result result = CreditParametricScoreEvaluator.evaluate(null, complete());

    assertEquals(State.FILTERS_PENDING, result.state());
    assertEquals(
        List.of("CUSTOMER_PROFILE", "BANK_STATEMENTS", "LEGAL_DOCUMENTATION"),
        result.pendingRequirements());
    assertEquals("CUSTOMER_PROFILE_UNRESOLVED", result.components().get(BANK_STATEMENTS).detail());
    assertNull(result.accumulatedPoints());
  }

  @Test
  void profileResolutionPrefersCrmAndNeverGuessesASoleProprietorship() {
    assertEquals(
        CreditCustomerProfile.SOLE_PROPRIETORSHIP,
        CreditCustomerProfile.resolve(CreditCustomerProfile.SOLE_PROPRIETORSHIP, 2));
    assertEquals(CreditCustomerProfile.LEGAL_ENTITY, CreditCustomerProfile.resolve(null, 2));
    assertNull(CreditCustomerProfile.resolve(null, 1));
    assertEquals(PERSON, CreditCustomerProfile.scoringProfile(null, 1));
    assertNull(CreditCustomerProfile.scoringProfile(null, null));
    assertNull(CreditCustomerProfile.parse(" "));
    assertEquals(CreditCustomerProfile.LEGAL_ENTITY, CreditCustomerProfile.parse(" legal_entity "));
  }

  @Test
  void bankStatementMonthsMustBeWholeNonNegativeNumbers() {
    assertEquals(
        Evaluation.INVALID_EVIDENCE,
        CreditParametricScoreEvaluator.evaluate(BANK_STATEMENTS, PERSON, completed(months(-1)))
            .evaluation());
    assertEquals(
        Evaluation.INVALID_EVIDENCE,
        CreditParametricScoreEvaluator.evaluate(BANK_STATEMENTS, PERSON, completed(value("2.5")))
            .evaluation());
    assertEquals(
        Evaluation.COMPLETED,
        CreditParametricScoreEvaluator.evaluate(BANK_STATEMENTS, PERSON, completed(months(12)))
            .evaluation());
  }

  // --- Fixtures ------------------------------------------------------------------------------

  /** Natural person: identity, three months, bureau 1, capacity 37%, Syntage 10, SAT positive. */
  static Map<CreditOriginationScoreComponent, Evidence> complete() {
    final Map<CreditOriginationScoreComponent, Evidence> evidence =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    evidence.put(IDENTITY, completed(Measurement.EMPTY));
    evidence.put(BANK_STATEMENTS, completed(months(3)));
    evidence.put(CREDIT_BUREAU, completed(value("1")));
    evidence.put(PAYMENT_CAPACITY, completed(capacity("37", "1000", "200")));
    evidence.put(SYNTAGE, completed(value("10")));
    evidence.put(SAT, completed(opinion("POSITIVE")));
    evidence.put(RPC, completed(Measurement.EMPTY));
    return evidence;
  }

  private static Evidence completed(final Measurement measurement) {
    return new Evidence("COMPLETED", measurement);
  }

  private static Measurement months(final int months) {
    return value(String.valueOf(months));
  }

  private static Measurement value(final String value) {
    return new Measurement(decimal(value), null, null, null, null, null);
  }

  private static Measurement opinion(final String opinion) {
    return new Measurement(null, opinion, null, null, null, null);
  }

  private static Measurement capacity(
      final String payment, final String income, final String commitments) {
    return new Measurement(
        null, null, decimal(payment), decimal(income), decimal(commitments), null);
  }

  private static Measurement withPoints(final Measurement measurement, final int points) {
    return new Measurement(
        measurement.measuredValue(),
        measurement.resultCode(),
        measurement.paymentAmount(),
        measurement.incomeAmount(),
        measurement.commitmentsAmount(),
        points);
  }

  private static BigDecimal decimal(final String value) {
    return new BigDecimal(value);
  }
}
