/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentEventCommand;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageEventCommand;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class CreditOriginationStageEventServiceImplTest {

  private NamedParameterJdbcTemplate jdbcTemplate;
  private CreditOriginationStageEventService service;

  @BeforeEach
  void setUp() {
    jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final Office office = mock(Office.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".1.");
    service = new CreditOriginationStageEventServiceImpl(jdbcTemplate, context);
  }

  @Test
  void rejectsInvalidStatusBeforeRelationshipLookup() {
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> service.recordStageEvent(command("MADE_UP")));

    verify(jdbcTemplate, never()).queryForObject(anyString(), anyMap(), eq(Long.class));
  }

  @Test
  void rejectsMismatchedClientAndLoan() {
    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(0L);

    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () -> service.recordStageEvent(command("COMPLETED")));

    verify(jdbcTemplate, never())
        .update(
            anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
  }

  @Test
  void duplicateSourceEventIsAnIdempotentNoOp() {
    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(1L, 1L);

    assertFalse(service.recordStageEvent(command("COMPLETED")));

    verify(jdbcTemplate, never())
        .update(
            anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
  }

  @Test
  void componentEvidenceRejectsUnsupportedStatusBeforeRelationshipLookup() {
    final CreditOriginationScoreComponentEventCommand invalid =
        new CreditOriginationScoreComponentEventCommand(
            1L,
            2L,
            CreditOriginationScoreComponent.SAT,
            "BLOCKED",
            OffsetDateTime.parse("2026-01-01T00:00:00Z"),
            null,
            "SAT_INTEGRATION",
            "sat-1",
            "sat-event-1",
            null);

    assertThrows(
        GeneralPlatformDomainRuleException.class, () -> service.recordScoreComponentEvent(invalid));
    assertThrows(
        GeneralPlatformDomainRuleException.class, () -> service.recordScoreComponentEvent(null));

    verify(jdbcTemplate, never()).queryForObject(anyString(), anyMap(), eq(Long.class));
  }

  @Test
  void measurementsOutsideTheirColumnsOrPolicyRangeAreRejectedBeforeAnyLookup() {
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            service.recordScoreComponentEvent(
                measured(
                    CreditOriginationScoreComponent.SYNTAGE, new BigDecimal("1.0000001"), null)));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            service.recordScoreComponentEvent(
                measured(CreditOriginationScoreComponent.SYNTAGE, new BigDecimal("1E13"), null)));
    // Reported points are only meaningful for point-bearing blocks, within their maximum.
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            service.recordScoreComponentEvent(
                measured(CreditOriginationScoreComponent.SAT, null, 6)));
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            service.recordScoreComponentEvent(
                measured(CreditOriginationScoreComponent.RUG, null, 0)));

    verify(jdbcTemplate, never()).queryForObject(anyString(), anyMap(), eq(Long.class));
  }

  @Test
  void completedComponentsWithoutTheirMeasurementOrWithMismatchedPointsAreNotStored() {
    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(1L, 0L);

    final GeneralPlatformDomainRuleException missing =
        assertThrows(
            GeneralPlatformDomainRuleException.class,
            () ->
                service.recordScoreComponentEvent(
                    measured(CreditOriginationScoreComponent.CREDIT_BUREAU, null, null)));
    assertEquals(
        "error.msg.credit.origination.score.component.measurement.invalid",
        missing.getGlobalisationMessageCode());

    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(1L, 0L);
    assertThrows(
        GeneralPlatformDomainRuleException.class,
        () ->
            service.recordScoreComponentEvent(
                measured(CreditOriginationScoreComponent.CREDIT_BUREAU, BigDecimal.ONE, 30)));

    verify(jdbcTemplate, never())
        .update(
            anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
  }

  @Test
  void pauseIsOnlyAcceptedForTheScoreWithAnOfferReference() {
    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(1L, 0L);
    final CreditOriginationStageEventCommand wrongStage =
        new CreditOriginationStageEventCommand(
            1L,
            2L,
            CreditOriginationStageCode.CREDIT_ANALYSIS,
            "PAUSED",
            OffsetDateTime.parse("2026-01-01T00:00:00Z"),
            null,
            "ORCHESTRATOR",
            "offer-1",
            "pause-1",
            null);
    final GeneralPlatformDomainRuleException error =
        assertThrows(
            GeneralPlatformDomainRuleException.class, () -> service.recordStageEvent(wrongStage));
    assertEquals(
        "error.msg.credit.origination.parametric.score.pause.invalid",
        error.getGlobalisationMessageCode());

    when(jdbcTemplate.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(1L, 0L);
    final CreditOriginationStageEventCommand withoutEvidence =
        new CreditOriginationStageEventCommand(
            1L,
            2L,
            CreditOriginationStageCode.PARAMETRIC_SCORE,
            "PAUSED",
            OffsetDateTime.parse("2026-01-01T00:00:00Z"),
            null,
            "ORCHESTRATOR",
            "offer-1",
            "pause-2",
            null);
    assertEquals(
        "error.msg.credit.origination.parametric.score.pause.not.supported",
        assertThrows(
                GeneralPlatformDomainRuleException.class,
                () -> service.recordStageEvent(withoutEvidence))
            .getGlobalisationMessageCode());
  }

  private static CreditOriginationScoreComponentEventCommand measured(
      final CreditOriginationScoreComponent component,
      final BigDecimal value,
      final Integer reportedPoints) {
    return new CreditOriginationScoreComponentEventCommand(
        1L,
        2L,
        component,
        "COMPLETED",
        OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        null,
        "ORCHESTRATOR",
        "ref-1",
        "measured-" + component.name(),
        null,
        value,
        null,
        null,
        null,
        null,
        reportedPoints);
  }

  private CreditOriginationStageEventCommand command(final String status) {
    return new CreditOriginationStageEventCommand(
        1L,
        2L,
        CreditOriginationStageCode.PARAMETRIC_SCORE,
        status,
        OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        null,
        "SCORING_ENGINE",
        "score-1",
        "event-1",
        null);
  }
}
