/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationDecisionData;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageDetailsData;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Consultation;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.ComponentEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.OfferEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.BureauConsultation;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.TenantScope;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.onboarding.service.PersonalIdentifiers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Reads the optional Twenty CRM projection and keeps only verified, fresh credit snapshots: same
 * tenant, an Application ID and idHash correlation, observed within the one-minute SLA and for a
 * credit product (deposits and investments are never scored). Snapshots become the same stage and
 * component evidence the board derives from Fineract, so both sources fold identically.
 */
@Component
@RequiredArgsConstructor
class CreditOriginationCrmProjectionService {

  static final Duration MAX_PROJECTION_AGE = Duration.ofMinutes(1);
  static final String SOURCE = "TWENTY_CRM";
  static final String TIMELINE_SOURCE = "TWENTY_CRM_TIMELINE";
  static final String AVAILABLE = "AVAILABLE";
  static final String MISSING = "MISSING";
  static final String STALE = "STALE";
  static final String UNAVAILABLE = "UNAVAILABLE";

  private static final Set<ProductKind> CREDIT_ONLY = Set.of(ProductKind.CREDIT);
  private static final Set<ProductKind> NON_CREDIT =
      Set.of(ProductKind.DEPOSIT, ProductKind.INVESTMENT);

  private final ObjectProvider<CreditOriginationProjectionReader> readers;

  /** Replaceable in tests; production always uses the system clock. */
  Clock clock = Clock.systemUTC();

  Lookup forLoan(final Long clientId, final Long loanId) {
    return lookup(
        (reader, tenant) -> reader.findByLoan(tenant, clientId, loanId),
        snapshot ->
            Objects.equals(loanId, snapshot.linkedLoanId())
                && Objects.equals(clientId, snapshot.linkedClientId()));
  }

  Lookup forApplication(final String applicationId) {
    return lookup(
        (reader, tenant) -> reader.findByApplicationId(tenant, applicationId),
        snapshot -> applicationId.equals(snapshot.applicationId()));
  }

  /** One bulk read of the tenant pipeline; never one CRM call per application. */
  Pipeline pipeline() {
    return pipeline(CreditOriginationProjectionReader::findCreditPipeline, CREDIT_ONLY);
  }

  /**
   * One bulk read of the tenant's deposit and investment prospects (WEB-1671), verified exactly
   * like credit snapshots: same tenant, Application ID and idHash, fresh within one minute. Credit
   * snapshots returned by this call are ignored; they belong to {@link #pipeline()}.
   */
  Pipeline prospectPipeline() {
    return pipeline(CreditOriginationProjectionReader::findProspectPipeline, NON_CREDIT);
  }

  /** One bulk read of every credit Opportunity whose file is kept (WEB-1841), verified alike. */
  Pipeline creditFiles() {
    return pipeline(CreditOriginationProjectionReader::findCreditFiles, CREDIT_ONLY);
  }

  /** Whether an adapter is deployed; without one there is no outage, but no evidence either. */
  boolean connected() {
    return readers.getIfAvailable() != null;
  }

  private Pipeline pipeline(final BulkCall call, final Set<ProductKind> kinds) {
    final CreditOriginationProjectionReader reader = readers.getIfAvailable();
    final TenantScope tenant = tenant();
    if (reader == null || tenant == null) {
      return new Pipeline(sync(UNAVAILABLE, null, 0), List.of());
    }
    final List<Snapshot> snapshots;
    try {
      snapshots = call.find(reader, tenant);
    } catch (CreditOriginationProjectionReader.UnavailableException e) {
      return new Pipeline(sync(UNAVAILABLE, null, 0), List.of());
    }
    final Instant now = clock.instant();
    final List<CrmProjection> projections = new ArrayList<>();
    final Set<Long> staleLoanIds = new HashSet<>();
    Instant oldest = null;
    long stale = 0;
    for (Snapshot snapshot : snapshots == null ? List.<Snapshot>of() : snapshots) {
      final String status = assess(snapshot, tenant, now, ignored -> true, kinds);
      if (STALE.equals(status)) {
        stale++;
        if (snapshot.linkedLoanId() != null) {
          staleLoanIds.add(snapshot.linkedLoanId());
        }
      } else if (AVAILABLE.equals(status)) {
        projections.add(translate(snapshot));
        oldest =
            oldest == null || snapshot.observedAt().isBefore(oldest)
                ? snapshot.observedAt()
                : oldest;
      }
    }
    return new Pipeline(
        sync(AVAILABLE, oldest, stale), List.copyOf(projections), Set.copyOf(staleLoanIds));
  }

  /** AVAILABLE, MISSING (not a verified credit correlation) or STALE for one snapshot. */
  static String assess(
      final Snapshot snapshot,
      final TenantScope tenant,
      final Instant now,
      final Predicate<Snapshot> correlation) {
    return assess(snapshot, tenant, now, correlation, CREDIT_ONLY);
  }

  /** As {@link #assess(Snapshot, TenantScope, Instant, Predicate)} for the given product kinds. */
  static String assess(
      final Snapshot snapshot,
      final TenantScope tenant,
      final Instant now,
      final Predicate<Snapshot> correlation,
      final Set<ProductKind> kinds) {
    if (snapshot == null
        || !tenant.equals(snapshot.tenant())
        || StringUtils.isBlank(snapshot.applicationId())
        || StringUtils.isBlank(snapshot.idHash())
        || snapshot.productKind() == null
        || !kinds.contains(snapshot.productKind())
        || !correlation.test(snapshot)) {
      return MISSING;
    }
    final Instant observedAt = snapshot.observedAt();
    if (observedAt == null || observedAt.isAfter(now)) {
      return MISSING;
    }
    return Duration.between(observedAt, now).compareTo(MAX_PROJECTION_AGE) > 0 ? STALE : AVAILABLE;
  }

  /** Translates a verified snapshot into board evidence. */
  static CrmProjection translate(final Snapshot snapshot) {
    final Map<CreditOriginationStageCode, StageEvidence> stages = stages(snapshot);
    final Map<CreditOriginationScoreComponent, ComponentEvidence> components =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    Instant lastAction = null;
    for (var entry : snapshot.scoreComponents().entrySet()) {
      final var item = entry.getValue();
      if (item == null || item.occurredAt() == null || entry.getKey() == null) {
        continue;
      }
      components.put(
          entry.getKey(),
          new ComponentEvidence(
              CreditParametricScoreEvaluator.normalize(item.status()),
              utc(item.occurredAt()),
              utc(snapshot.observedAt()),
              SOURCE,
              text(item.sourceReference()),
              text(item.reason()),
              new Measurement(
                  item.measuredValue(),
                  StringUtils.trimToNull(item.resultCode()),
                  item.paymentAmount(),
                  item.incomeAmount(),
                  item.commitmentsAmount(),
                  item.reportedPoints()),
              null));
      lastAction = latest(lastAction, item.occurredAt());
    }
    for (var stage : snapshot.stages().values()) {
      if (stage != null) {
        // Entering a stage is not an action on the application, so it never hides its inactivity.
        lastAction = latest(lastAction, stage.completedAt());
        lastAction = latest(lastAction, stage.lastActionAt());
      }
    }
    final var offer = snapshot.depositOffer();
    OfferEvidence offerEvidence = null;
    if (offer != null && offer.occurredAt() != null) {
      offerEvidence =
          new OfferEvidence(
              utc(offer.occurredAt()),
              SOURCE,
              text(offer.reference()),
              text(offer.offerType()),
              null,
              StringUtils.trimToNull(offer.responsibleUser()));
      lastAction = latest(lastAction, offer.occurredAt());
    }
    final List<CreditOriginationDecisionData> decisions = new ArrayList<>();
    for (HumanDecision decision : snapshot.humanDecisions()) {
      if (decision == null
          || decision.type() == null
          || decision.decidedAt() == null
          || StringUtils.isBlank(decision.responsibleUser())) {
        continue;
      }
      decisions.add(
          new CreditOriginationDecisionData(
              decision.type().name(),
              text(decision.decision()),
              decision.responsibleUser().trim(),
              utc(decision.decidedAt()),
              SOURCE,
              decision.type().stage().name(),
              text(decision.reason())));
      lastAction = latest(lastAction, decision.decidedAt());
    }
    decisions.sort(
        Comparator.comparing(CreditOriginationDecisionData::decidedAt)
            .reversed()
            .thenComparing(CreditOriginationDecisionData::type));
    return new CrmProjection(
        snapshot,
        stages,
        components,
        offerEvidence,
        List.copyOf(decisions),
        utc(lastAction),
        consultation(snapshot));
  }

  private static Consultation consultation(final Snapshot snapshot) {
    final BureauConsultation item = snapshot.application().bureauConsultation();
    return item == null || item.consultedAt() == null
        ? null
        : new Consultation(
            utc(item.consultedAt()),
            snapshot.applicationId().equals(item.applicationId()),
            text(item.reference()),
            StringUtils.trimToNull(item.authorizedBy()),
            utc(item.authorizedAt()));
  }

  /** Free text of the CRM, which must not hold personal identifiers but is masked anyway. */
  static String text(final String value) {
    return PersonalIdentifiers.mask(StringUtils.trimToNull(value));
  }

  /**
   * CRM is authoritative for the funnel up to legal instrumentation. Stages before the CRM status
   * are completed, the status' own stage is current (or LOST), later ones are pending. Disbursement
   * and recovery stay Fineract evidence; WON only marks disbursement as awaiting Fineract.
   */
  private static Map<CreditOriginationStageCode, StageEvidence> stages(final Snapshot snapshot) {
    final PipelineStatus status =
        snapshot.status() == null ? PipelineStatus.UNKNOWN : snapshot.status();
    final Map<CreditOriginationStageCode, StageEvidence> stages =
        new EnumMap<>(CreditOriginationStageCode.class);
    if (status == PipelineStatus.UNKNOWN) {
      return stages;
    }
    final boolean lost = status == PipelineStatus.LOST;
    final CreditOriginationStageCode current = lost ? lostStage(snapshot) : status.stage();
    for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
      if (code.ordinal() > CreditOriginationStageCode.DISBURSEMENT.ordinal()) {
        break;
      }
      final var item = snapshot.stages().get(code);
      final OffsetDateTime lastActionOn = item == null ? null : utc(item.lastActionAt());
      final boolean completed =
          code.ordinal() < current.ordinal() || code == current && status.completesStage();
      if (code == CreditOriginationStageCode.DISBURSEMENT) {
        if (code == current) {
          stages.put(code, stage(snapshot, item, false, null, status.name(), lastActionOn));
        }
        continue;
      }
      if (completed) {
        final OffsetDateTime completedOn = item == null ? null : utc(item.completedAt());
        stages.put(
            code,
            stage(
                snapshot,
                item,
                true,
                completedOn,
                CreditOriginationBoardAssembler.COMPLETED,
                lastActionOn == null ? completedOn : lastActionOn));
      } else if (code == current) {
        stages.put(
            code, stage(snapshot, item, false, null, lost ? "LOST" : status.name(), lastActionOn));
      } else {
        stages.put(code, StageEvidence.missing());
      }
    }
    return stages;
  }

  private static CreditOriginationStageCode lostStage(final Snapshot snapshot) {
    for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
      final var item = snapshot.stages().get(code);
      if (item == null || item.completedAt() == null) {
        return code.ordinal() > CreditOriginationStageCode.LEGAL_INSTRUMENTATION.ordinal()
            ? CreditOriginationStageCode.LEGAL_INSTRUMENTATION
            : code;
      }
    }
    return CreditOriginationStageCode.LEGAL_INSTRUMENTATION;
  }

  private static StageEvidence stage(
      final Snapshot snapshot,
      final CreditOriginationProjectionReader.StageEvidence item,
      final boolean completed,
      final OffsetDateTime completedOn,
      final String sourceStatus,
      final OffsetDateTime lastActionOn) {
    final String officer =
        item != null && StringUtils.isNotBlank(item.responsibleOfficer())
            ? item.responsibleOfficer().trim()
            : null;
    return new StageEvidence(
        completed,
        completedOn,
        sourceStatus,
        new CreditOriginationStageDetailsData(
            TIMELINE_SOURCE,
            sourceStatus,
            null,
            officer,
            snapshot.applicationId(),
            item == null ? null : text(item.lastAction()),
            null,
            null,
            null,
            null),
        lastActionOn);
  }

  private Lookup lookup(final ReaderCall call, final Predicate<Snapshot> correlation) {
    final CreditOriginationProjectionReader reader = readers.getIfAvailable();
    final TenantScope tenant = tenant();
    if (reader == null || tenant == null) {
      return new Lookup(sync(UNAVAILABLE, null, 0), null);
    }
    final Snapshot snapshot;
    try {
      snapshot = call.find(reader, tenant).orElse(null);
    } catch (CreditOriginationProjectionReader.UnavailableException e) {
      return new Lookup(sync(UNAVAILABLE, null, 0), null);
    }
    final String status = assess(snapshot, tenant, clock.instant(), correlation);
    if (!AVAILABLE.equals(status)) {
      return new Lookup(
          sync(
              status,
              STALE.equals(status) ? snapshot.observedAt() : null,
              STALE.equals(status) ? 1 : 0),
          null);
    }
    return new Lookup(sync(AVAILABLE, snapshot.observedAt(), 0), translate(snapshot));
  }

  private static TenantScope tenant() {
    final var tenant = ThreadLocalContextUtil.getTenant();
    return tenant == null || StringUtils.isBlank(tenant.getTenantIdentifier())
        ? null
        : new TenantScope(tenant.getTenantIdentifier());
  }

  private static CreditOriginationSyncData sync(
      final String status, final Instant observedAt, final long stale) {
    return new CreditOriginationSyncData(
        SOURCE, status, utc(observedAt), Math.toIntExact(MAX_PROJECTION_AGE.toSeconds()), stale);
  }

  private static Instant latest(final Instant current, final Instant candidate) {
    return candidate != null && (current == null || candidate.isAfter(current))
        ? candidate
        : current;
  }

  private static OffsetDateTime utc(final Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }

  @FunctionalInterface
  private interface BulkCall {
    List<Snapshot> find(CreditOriginationProjectionReader reader, TenantScope tenant);
  }

  @FunctionalInterface
  private interface ReaderCall {
    Optional<Snapshot> find(CreditOriginationProjectionReader reader, TenantScope tenant);
  }

  /** sync describes the CRM source; projection is null unless it is AVAILABLE. */
  record Lookup(CreditOriginationSyncData sync, CrmProjection projection) {}

  /** staleLoanIds are the Fineract loans whose verified snapshot was older than one minute. */
  record Pipeline(
      CreditOriginationSyncData sync, List<CrmProjection> projections, Set<Long> staleLoanIds) {

    Pipeline(final CreditOriginationSyncData sync, final List<CrmProjection> projections) {
      this(sync, projections, Set.of());
    }

    /** Both reads as one; an Opportunity that is in both counts once, as last observed. */
    static List<CrmProjection> merge(final Pipeline a, final Pipeline b) {
      final Map<String, CrmProjection> merged = new LinkedHashMap<>();
      for (Pipeline pipeline : List.of(a, b)) {
        for (CrmProjection projection : pipeline.projections()) {
          merged.merge(projection.snapshot().applicationId(), projection, Pipeline::newer);
        }
      }
      return List.copyOf(merged.values());
    }

    /** The newest projection written back with each Fineract loan. */
    Map<Long, CrmProjection> byLoan() {
      final Map<Long, CrmProjection> loans = new HashMap<>();
      for (CrmProjection projection : projections) {
        final Long loanId = projection.snapshot().linkedLoanId();
        if (loanId != null) {
          loans.merge(loanId, projection, Pipeline::newer);
        }
      }
      return loans;
    }

    /**
     * The applications without a loan, once per Application ID. One that another projection already
     * links to a loan is that loan, not a prospect.
     */
    Collection<CrmProjection> prospects() {
      final Map<String, CrmProjection> prospects = new LinkedHashMap<>();
      for (CrmProjection projection : projections) {
        if (projection.snapshot().linkedLoanId() == null) {
          prospects.merge(projection.snapshot().applicationId(), projection, Pipeline::newer);
        }
      }
      for (CrmProjection projection : projections) {
        if (projection.snapshot().linkedLoanId() != null) {
          prospects.remove(projection.snapshot().applicationId());
        }
      }
      return prospects.values();
    }

    static CrmProjection newer(final CrmProjection a, final CrmProjection b) {
      return b.snapshot().observedAt().isAfter(a.snapshot().observedAt()) ? b : a;
    }
  }
}
