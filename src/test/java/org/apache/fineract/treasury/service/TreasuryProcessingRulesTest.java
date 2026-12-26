/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.file.ResponseRecord.Outcome;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.Meaning;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.BatchTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayFigures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.MovementTotal;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Attempt;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Skipped;
import org.apache.fineract.treasury.service.TreasuryResponses.Answer;
import org.apache.fineract.treasury.service.TreasuryResponses.Effect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;

class TreasuryProcessingRulesTest {
  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "ACKNOWLEDGED, TRANSMITTED, 01, APPLIED, ACKNOWLEDGED, -",
        "ACKNOWLEDGED, UNCERTAIN, 01, APPLIED, ACKNOWLEDGED, -",
        "ACKNOWLEDGED, ACKNOWLEDGED, 01, UNCHANGED, -, -",
        "ACKNOWLEDGED, ACCEPTED, 01, SUPERSEDED, -, -",
        "ACKNOWLEDGED, REJECTED, 01, SUPERSEDED, -, -",
        "APPLIED, TRANSMITTED, 01, APPLIED, ACCEPTED, -",
        "APPLIED, ACKNOWLEDGED, 01, APPLIED, ACCEPTED, -",
        "APPLIED, SETTLED, 01, SUPERSEDED, -, -",
        "APPLIED, REJECTED, 01, REVIEW, -, ANSWER_CONTRADICTS_STATUS",
        "APPLIED, FAILED, 01, REVIEW, -, ANSWER_CONTRADICTS_STATUS",
        "APPLIED, TRANSMITTED, -, REVIEW, -, RESULT_CODE_MISSING",
        "APPLIED, -, 01, REVIEW, -, REFERENCE_UNMATCHED",
        "REJECTED, TRANSMITTED, 01, APPLIED, REJECTED, -",
        "REJECTED, ACKNOWLEDGED, 01, APPLIED, REJECTED, -",
        "REJECTED, ACCEPTED, 01, REVIEW, -, ANSWER_CONTRADICTS_STATUS",
        "REJECTED, SETTLED, 01, REVIEW, -, ANSWER_CONTRADICTS_STATUS",
        "IN_PROCESS, TRANSMITTED, 01, UNCHANGED, -, -",
        "CANCELLED, TRANSMITTED, 01, REVIEW, -, CANCELLED_BY_BANK",
        "UNRECOGNIZED, TRANSMITTED, 01, REVIEW, -, RESULT_CODE_UNKNOWN"
      })
  void anAnswerChangesOnlyWhatItProves(
      Meaning meaning,
      TreasuryProcessingStatus current,
      String code,
      Effect effect,
      TreasuryProcessingStatus next,
      String problem) {
    var decision =
        TreasuryResponses.decide(
            answer(ResponseFamily.RES, meaning, Outcome.MATCHED, code, current));
    assertEquals(new TreasuryResponses.Decision(effect, next, problem), decision);
  }

  @ParameterizedTest
  @EnumSource(ResponseFamily.class)
  void onlyStatementsMayMentionUnknownMovements(ResponseFamily family) {
    var effect =
        TreasuryResponses.decide(answer(family, Meaning.APPLIED, Outcome.UNMATCHED, "01", null))
            .effect();
    assertEquals(
        switch (family) {
          case SYM, MT942, CEP -> Effect.RECONCILIATION;
          default -> Effect.REVIEW;
        },
        effect);
  }

  @ParameterizedTest
  @EnumSource(Meaning.class)
  void noAnswerSettlesAPayment(Meaning meaning) {
    for (var outcome : Outcome.values())
      for (var current : TreasuryProcessingStatus.values()) {
        var decision =
            TreasuryResponses.decide(answer(ResponseFamily.RES, meaning, outcome, "01", current));
        assertNotEquals(TreasuryProcessingStatus.SETTLED, decision.next());
        assertEquals(decision.effect() == Effect.APPLIED, decision.next() != null);
        assertEquals(decision.effect() == Effect.REVIEW, decision.code() != null);
      }
  }

  private static Answer answer(
      ResponseFamily family,
      Meaning meaning,
      Outcome outcome,
      String code,
      TreasuryProcessingStatus current) {
    return new Answer(1, 1, 1, family, 1L, 1L, "BNK-1", code, meaning, outcome, current);
  }

  @Test
  void aDayHasEveryConditionThatAppliesAndTheMostUrgentFirst() {
    assertEquals(List.of(DayStatus.COMPLETED), TreasuryDayClose.conditions(day(0, 0, 0), false));
    assertEquals(
        List.of(DayStatus.FAILED_PROCESSING), TreasuryDayClose.conditions(day(0, 0, 0), true));
    assertEquals(
        List.of(DayStatus.COMPLETED_WITH_EXCEPTIONS, DayStatus.RECONCILIATION_REQUIRED),
        TreasuryDayClose.conditions(
            day(
                1,
                0,
                1,
                total(TreasuryProcessingStatus.ACCEPTED, TreasuryAuthorizationStatus.AUTHORIZED)),
            false));
    assertEquals(
        List.of(
            DayStatus.FAILED_PROCESSING,
            DayStatus.PENDING_AUTHORIZATION,
            DayStatus.PENDING_BANK_RESPONSE,
            DayStatus.COMPLETED_WITH_EXCEPTIONS,
            DayStatus.RECONCILIATION_REQUIRED),
        TreasuryDayClose.conditions(
            day(
                0,
                2,
                3,
                total(TreasuryProcessingStatus.UNCERTAIN, TreasuryAuthorizationStatus.AUTHORIZED),
                total(
                    TreasuryProcessingStatus.DRAFT, TreasuryAuthorizationStatus.PENDING_EXCEPTION),
                total(TreasuryProcessingStatus.DRAFT, TreasuryAuthorizationStatus.AUTHORIZED)),
            false));
  }

  @Test
  void aMovementThatNobodyConfirmedKeepsTheDayOpen() {
    for (var status : List.of(TreasuryProcessingStatus.DRAFT, TreasuryProcessingStatus.REJECTED)) {
      var deposit =
          new MovementTotal(
              TreasuryChannel.STP,
              TreasuryClassification.CUSTOMER,
              "STP_INCOMING",
              "MXN",
              status,
              1,
              BigDecimal.ONE);
      assertEquals(
          status == TreasuryProcessingStatus.DRAFT
              ? List.of(DayStatus.RECONCILIATION_REQUIRED)
              : List.of(DayStatus.COMPLETED),
          TreasuryDayClose.conditions(
              new DayFigures(List.of(), List.of(deposit), 0, 0, 0, 0, 0, 0), false));
    }
  }

  private static DayFigures day(int rejected, int issues, int reconcile, BatchTotal... batches) {
    return new DayFigures(List.of(batches), List.of(), 0, 0, rejected, issues, 0, reconcile);
  }

  private static BatchTotal total(
      TreasuryProcessingStatus processing, TreasuryAuthorizationStatus authorization) {
    return new BatchTotal(
        "S",
        TreasuryClassification.CUSTOMER,
        TreasuryChannel.BANORTE,
        "MXN",
        processing,
        authorization,
        1,
        1,
        BigDecimal.ONE);
  }

  @Test
  void retriesSlowDownAndHaveAnEnd() {
    var defaults = new TreasuryProcessingProperties(null, null, null, null, null);
    assertEquals(Duration.ofMinutes(5), defaults.delayAfter(1));
    assertEquals(Duration.ofMinutes(20), defaults.delayAfter(3));
    assertEquals(Duration.ofHours(1), defaults.delayAfter(30));
    assertEquals(5, defaults.maximumAttempts());
    for (var wrong : List.of(0, -1))
      assertThrows(
          IllegalArgumentException.class,
          () -> new TreasuryProcessingProperties(null, null, wrong, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new TreasuryProcessingProperties(null, null, null, Duration.ZERO, null));
  }

  @ParameterizedTest
  @EnumSource(H2hError.class)
  void onlyPassingCausesAreRetriedWithoutAPerson(H2hError error) {
    assertEquals(
        switch (error) {
          case TREASURY_UNAVAILABLE, KEY_UNAVAILABLE, STORAGE_FAILED -> true;
          default -> false;
        },
        TreasuryIssues.isTransient(error));
    assertTrue(TreasuryIssues.isRetryable(IssueKind.BATCH, 1L, error.name()));
    assertFalse(
        TreasuryIssues.isRetryable(IssueKind.FILE, 1L, error.name()),
        "a payment file is never repeated");
    assertEquals(
        error.isRecoverable(), TreasuryIssues.isRetryable(IssueKind.FILE, null, error.name()));
    assertFalse(TreasuryIssues.isRetryable(IssueKind.RECORD, 1L, error.name()));
  }

  @Test
  void failuresAreStoredAsCodesWithoutTheirMessages() {
    assertEquals(
        "SIGNATURE_INVALID",
        TreasuryRuns.code(new H2hException(H2hError.SIGNATURE_INVALID, "secret")));
    assertEquals(
        "BATCH_CONTENT_CHANGED",
        TreasuryRuns.code(TreasuryErrors.refused("batch.content.changed", "secret")));
    assertEquals("INVALID_DATA", TreasuryRuns.code(TreasuryErrors.invalid("field", "secret")));
    assertEquals("CONCURRENT_CHANGE", TreasuryRuns.code(new CannotAcquireLockException("secret")));
    assertEquals(
        "DATABASE_ERROR", TreasuryRuns.code(new DataAccessResourceFailureException("secret")));
    assertEquals("PERMISSION_MISSING", TreasuryRuns.code(new NoAuthorizationException("secret")));
    assertEquals("UNEXPECTED_ERROR", TreasuryRuns.code(new IllegalStateException("secret")));
  }

  @Test
  void aJobThatCouldNotWorkIsShownAsFailed() {
    var processing = mock(TreasuryProcessingService.class);
    var jobs = new TreasuryProcessingJobConfig(processing);
    when(processing.runScheduled(any())).thenReturn(new Attempt(null, Skipped.NOT_ENABLED, null));
    assertDoesNotThrow(jobs::agent);
    assertDoesNotThrow(jobs::endOfDay);
    when(processing.runScheduled(any()))
        .thenReturn(new Attempt(null, Skipped.MISCONFIGURED, "EXCHANGE_NOT_INSTALLED"));
    assertTrue(
        assertThrows(IllegalStateException.class, jobs::agent)
            .getMessage()
            .contains("EXCHANGE_NOT_INSTALLED"));
    when(processing.runScheduled(any())).thenReturn(new Attempt(run(RunStatus.FAILED), null, null));
    assertThrows(IllegalStateException.class, jobs::agent);
    when(processing.runScheduled(any()))
        .thenReturn(new Attempt(run(RunStatus.COMPLETED_WITH_EXCEPTIONS), null, null));
    assertDoesNotThrow(jobs::agent);
  }

  @Test
  void theEndOfDayWaitsForTheAgent() {
    var processing = mock(TreasuryProcessingService.class);
    var jobs = new TreasuryProcessingJobConfig(processing);
    jobs.pause = Duration.ZERO;
    var busy = new Attempt(null, Skipped.ANOTHER_RUN_IN_PROGRESS, null);
    when(processing.runScheduled(Job.END_OF_DAY))
        .thenReturn(busy, busy, new Attempt(run(RunStatus.COMPLETED), null, null));
    assertDoesNotThrow(jobs::endOfDay);
    verify(processing, times(3)).runScheduled(Job.END_OF_DAY);
    when(processing.runScheduled(Job.END_OF_DAY)).thenReturn(busy);
    assertThrows(IllegalStateException.class, jobs::endOfDay);
    when(processing.runScheduled(Job.AGENT_CYCLE)).thenReturn(busy);
    assertDoesNotThrow(jobs::agent, "the next cycle continues");
  }

  private static Run run(RunStatus status) {
    return new Run(
        1, Job.AGENT_CYCLE, null, null, 1, status, 1, null, null, 0, 0, 0, 0, 0, 0, 0, 0, "CODE");
  }
}
