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
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.data.EnrollmentAgingData;
import org.apache.fineract.onboarding.data.EnrollmentCaseData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Data;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.DecisionData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.RetentionData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.RetentionStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.SourceStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.StageData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.TimelineEventData;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.C0441;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.ClientScope;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.HumanDecision;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Retention;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.TimelineEvent;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class EnrollmentDashboardService {

  private static final Duration MAX_PROJECTION_AGE = Duration.ofMinutes(1);

  /**
   * A 128-bit digest in hexadecimal. Eight visible characters of anything shorter could identify
   * the client, for example if the source sent an unhashed CURP (18 characters).
   */
  private static final int MIN_MASKABLE_ID_HASH_LENGTH = 32;

  static final String TIMELINE_SOURCE = "TWENTY_CRM_TIMELINE";
  static final EnrollmentAgingData UNKNOWN_AGING = new EnrollmentAgingData(null, "UNKNOWN", null);

  private final ObjectProvider<EnrollmentProjectionReader> readers;

  EnrollmentDashboardData retrieve(EnrollmentCaseData client) {
    final var scope = scope(client.clientId());
    final Snapshot snapshot;
    try {
      snapshot = find(scope);
    } catch (EnrollmentProjectionReader.UnavailableException e) {
      return withoutProjection(client, SourceStatus.UNAVAILABLE, null);
    }

    return assemble(client, scope, snapshot, Instant.now());
  }

  /** The snapshot that the dashboard would show as AVAILABLE, if there is one. */
  Optional<Snapshot> currentSnapshot(Long clientId) {
    final var scope = scope(clientId);
    try {
      return Optional.ofNullable(find(scope))
          .filter(
              snapshot ->
                  assess(clientId, scope, snapshot, Instant.now()) == SourceStatus.AVAILABLE);
    } catch (EnrollmentProjectionReader.UnavailableException e) {
      return Optional.empty();
    }
  }

  private static ClientScope scope(Long clientId) {
    final var tenant = ThreadLocalContextUtil.getTenant();
    return new ClientScope(tenant == null ? null : tenant.getTenantIdentifier(), clientId);
  }

  private Snapshot find(ClientScope scope) {
    final var reader = readers.getIfAvailable();
    if (reader == null || StringUtils.isBlank(scope.tenantIdentifier())) {
      throw new EnrollmentProjectionReader.UnavailableException();
    }
    return reader.find(scope).orElse(null);
  }

  private static SourceStatus assess(
      Long clientId, ClientScope scope, Snapshot snapshot, Instant now) {
    if (snapshot == null
        || !scope.equals(snapshot.client())
        || !clientId.equals(scope.clientId())
        || StringUtils.isAnyBlank(snapshot.applicationId(), snapshot.idHash())
        || (snapshot.linkedMifosClientId() != null
            && !clientId.equals(snapshot.linkedMifosClientId()))) {
      return SourceStatus.MISSING;
    }
    final Instant observedAt = snapshot.observedAt();
    if (observedAt == null || observedAt.isAfter(now)) {
      return SourceStatus.UNAVAILABLE;
    }
    return stale(observedAt, now) ? SourceStatus.STALE : SourceStatus.AVAILABLE;
  }

  static boolean stale(Instant observedAt, Instant now) {
    return Duration.between(observedAt, now).compareTo(MAX_PROJECTION_AGE) > 0;
  }

  static EnrollmentDashboardData assemble(
      EnrollmentCaseData client, ClientScope scope, Snapshot snapshot, Instant now) {
    final SourceStatus sourceStatus = assess(client.clientId(), scope, snapshot, now);
    if (sourceStatus != SourceStatus.AVAILABLE) {
      return withoutProjection(
          client, sourceStatus, sourceStatus == SourceStatus.STALE ? snapshot.observedAt() : null);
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
        timestamp(snapshot.observedAt()),
        status,
        currentStage,
        state.name(),
        client.clientId(),
        active(client),
        Arrays.stream(Stage.values())
            .map(stage -> stageData(stage, state, status, snapshot, now))
            .toList(),
        decisions(snapshot.humanDecisions()),
        snapshot.applicationId(),
        maskIdHash(snapshot.idHash()),
        timeline(snapshot.timeline()),
        EnrollmentFileIndexAssembler.summary(snapshot),
        retention(snapshot.retention()),
        c0441(snapshot.c0441()));
  }

  static String maskIdHash(String idHash) {
    final String value = StringUtils.trimToEmpty(idHash);
    return value.length() < MIN_MASKABLE_ID_HASH_LENGTH
        ? null
        : value.substring(0, 4) + "…" + value.substring(value.length() - 4);
  }

  private static List<TimelineEventData> timeline(List<TimelineEvent> events) {
    if (events == null) {
      return null;
    }
    return events.stream()
        .filter(event -> event.occurredAt() != null)
        .sorted(Comparator.comparing(TimelineEvent::occurredAt).reversed())
        .map(
            event ->
                new TimelineEventData(
                    timestamp(event.occurredAt()),
                    event.stage(),
                    event.title(),
                    event.actor(),
                    event.humanDecision(),
                    event.source()))
        .toList();
  }

  /** The orchestrator calculates retainUntil; nothing is derived from the other dates here. */
  private static RetentionData retention(Retention retention) {
    if (retention == null) {
      return null;
    }
    if (Boolean.FALSE.equals(retention.applicable())) {
      return new RetentionData(RetentionStatus.NOT_APPLICABLE, null, null, null);
    }
    final RetentionStatus status;
    if (retention.applicable() == null) {
      status = RetentionStatus.UNKNOWN;
    } else if (retention.obligationsCeasedOn() == null) {
      status = RetentionStatus.NOT_STARTED;
    } else if (retention.retainUntil() == null) {
      status = RetentionStatus.UNKNOWN;
    } else {
      status = RetentionStatus.ACTIVE;
    }
    return new RetentionData(
        status,
        status == RetentionStatus.ACTIVE ? retention.retainUntil().toString() : null,
        retention.extended(),
        Boolean.TRUE.equals(retention.extended()) ? retention.extensionReason() : null);
  }

  private static C0441Data c0441(C0441 c0441) {
    if (c0441 == null) {
      return null;
    }
    final C0441Status status;
    if (Boolean.FALSE.equals(c0441.applicable())) {
      status = C0441Status.NOT_APPLICABLE;
    } else if (c0441.applicable() == null || c0441.dataComplete() == null) {
      status = C0441Status.UNKNOWN;
    } else {
      status = c0441.dataComplete() ? C0441Status.COMPLETE : C0441Status.INCOMPLETE;
    }
    return new C0441Data(status);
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
    return new EnrollmentAgingData(days, trafficLight(days), TIMELINE_SOURCE);
  }

  static String trafficLight(int days) {
    if (days == 0) {
      return "NONE";
    }
    if (days <= 5) {
      return "YELLOW";
    }
    return days <= 10 ? "ORANGE" : "RED";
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
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static boolean active(EnrollmentCaseData client) {
    return ClientStatus.ACTIVE.getCode().equals(client.clientLifecycleStatus());
  }

  private static String timestamp(Instant instant) {
    return instant == null ? null : instant.toString();
  }
}
