/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.data.EnrollmentAgingData;
import org.apache.fineract.onboarding.data.EnrollmentCaseData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.DecisionData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.SourceStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.StageData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Status;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.ClientScope;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.HumanDecision;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class EnrollmentDashboardService {

  private static final Duration MAX_PROJECTION_AGE = Duration.ofMinutes(1);
  private static final String TIMELINE_SOURCE = "TWENTY_CRM_TIMELINE";
  private static final EnrollmentAgingData UNKNOWN_AGING =
      new EnrollmentAgingData(null, "UNKNOWN", null);

  private final ObjectProvider<EnrollmentProjectionReader> readers;

  EnrollmentDashboardData retrieve(EnrollmentCaseData client) {
    final var reader = readers.getIfAvailable();
    final var tenant = ThreadLocalContextUtil.getTenant();
    if (reader == null || tenant == null || StringUtils.isBlank(tenant.getTenantIdentifier())) {
      return withoutProjection(client, SourceStatus.UNAVAILABLE, null);
    }

    final var scope = new ClientScope(tenant.getTenantIdentifier(), client.clientId());
    final Snapshot snapshot;
    try {
      snapshot = reader.find(scope).orElse(null);
    } catch (EnrollmentProjectionReader.UnavailableException e) {
      return withoutProjection(client, SourceStatus.UNAVAILABLE, null);
    }

    return assemble(client, scope, snapshot, Instant.now());
  }

  static EnrollmentDashboardData assemble(
      EnrollmentCaseData client, ClientScope scope, Snapshot snapshot, Instant now) {
    if (snapshot == null
        || !scope.equals(snapshot.client())
        || !client.clientId().equals(scope.clientId())
        || StringUtils.isAnyBlank(snapshot.applicationId(), snapshot.idHash())
        || (snapshot.linkedMifosClientId() != null
            && !client.clientId().equals(snapshot.linkedMifosClientId()))) {
      return withoutProjection(client, SourceStatus.MISSING, null);
    }
    final Instant observedAt = snapshot.observedAt();
    if (observedAt == null || observedAt.isAfter(now)) {
      return withoutProjection(client, SourceStatus.UNAVAILABLE, null);
    }
    if (Duration.between(observedAt, now).compareTo(MAX_PROJECTION_AGE) > 0) {
      return withoutProjection(client, SourceStatus.STALE, observedAt);
    }

    final var state = snapshot.state() == null ? PipelineState.UNKNOWN : snapshot.state();
    final Stage currentStage = state.stage();
    final Status status =
        switch (state) {
          case LOST -> Status.LOST;
          case UNKNOWN -> Status.UNKNOWN;
          case WON -> {
            if (snapshot.linkedMifosClientId() == null) {
              yield Status.UNKNOWN;
            }
            yield active(client) ? Status.COMPLETED : Status.IN_PROGRESS;
          }
          default -> Status.IN_PROGRESS;
        };
    return new EnrollmentDashboardData(
        SourceStatus.AVAILABLE,
        timestamp(observedAt),
        status,
        currentStage,
        state.name(),
        client.clientId(),
        active(client),
        Arrays.stream(Stage.values())
            .map(stage -> stageData(stage, state, status, snapshot, now))
            .toList(),
        decisions(snapshot.humanDecisions()));
  }

  private static StageData stageData(
      Stage stage, PipelineState state, Status status, Snapshot snapshot, Instant now) {
    final StageEvidence evidence = snapshot.stages().get(stage);
    final Status stageStatus;
    if (stage == state.stage()) {
      stageStatus = status;
    } else if (stage != Stage.ACTIVATION && evidence != null && evidence.completedAt() != null) {
      stageStatus = Status.COMPLETED;
    } else {
      stageStatus = Status.UNKNOWN;
    }
    final String completedAt =
        stageStatus == Status.COMPLETED && evidence != null
            ? timestamp(evidence.completedAt())
            : null;
    final Integer kycLevel = snapshot.kycLevel();
    return new StageData(
        stage,
        stageStatus,
        evidence == null ? null : timestamp(evidence.enteredAt()),
        completedAt,
        evidence == null ? null : timestamp(evidence.lastActionAt()),
        evidence == null ? null : evidence.lastAction(),
        evidence == null ? null : evidence.responsibleOfficer(),
        evidence == null ? null : evidence.responsibleRole(),
        evidence == null ? null : evidence.pendingRequirements(),
        stage == Stage.BIOMETRICS_KYC && state == PipelineState.ACTION_REQUIRED
            ? snapshot.actionRequiredReason()
            : null,
        stage == Stage.BIOMETRICS_KYC && kycLevel != null && kycLevel >= 1 && kycLevel <= 3
            ? kycLevel
            : null,
        aging(evidence == null ? null : evidence.lastActionAt(), now));
  }

  private static List<DecisionData> decisions(List<HumanDecision> history) {
    if (history == null) {
      return null;
    }
    return history.stream()
        .filter(
            decision ->
                decision.type() != null
                    && decision.decidedAt() != null
                    && StringUtils.isNotBlank(decision.responsibleUser()))
        .sorted(Comparator.comparing(HumanDecision::decidedAt).reversed())
        .map(
            decision ->
                new DecisionData(
                    decision.type(),
                    decision.decision(),
                    decision.responsibleUser(),
                    timestamp(decision.decidedAt())))
        .toList();
  }

  static EnrollmentAgingData aging(Instant lastActionAt, Instant now) {
    if (lastActionAt == null || lastActionAt.isAfter(now)) {
      return UNKNOWN_AGING;
    }
    final int days = Math.toIntExact(Duration.between(lastActionAt, now).toDays());
    final String trafficLight;
    if (days == 0) {
      trafficLight = "NONE";
    } else if (days <= 5) {
      trafficLight = "YELLOW";
    } else if (days <= 10) {
      trafficLight = "ORANGE";
    } else {
      trafficLight = "RED";
    }
    return new EnrollmentAgingData(days, trafficLight, TIMELINE_SOURCE);
  }

  private static EnrollmentDashboardData withoutProjection(
      EnrollmentCaseData client, SourceStatus sourceStatus, Instant observedAt) {
    return new EnrollmentDashboardData(
        sourceStatus,
        timestamp(observedAt),
        Status.UNKNOWN,
        null,
        null,
        client.clientId(),
        active(client),
        Arrays.stream(Stage.values())
            .map(
                stage ->
                    new StageData(
                        stage,
                        Status.UNKNOWN,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        UNKNOWN_AGING))
            .toList(),
        null);
  }

  private static boolean active(EnrollmentCaseData client) {
    return ClientStatus.ACTIVE.getCode().equals(client.clientLifecycleStatus());
  }

  private static String timestamp(Instant instant) {
    return instant == null ? null : instant.toString();
  }
}
