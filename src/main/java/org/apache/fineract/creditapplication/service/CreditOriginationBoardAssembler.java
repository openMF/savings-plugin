/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationAgingData;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDecisionData;
import org.apache.fineract.creditapplication.data.CreditOriginationOfferEventData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureau;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent.Applicability;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageDetailsData;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.data.CreditParametricScoreData;
import org.apache.fineract.creditapplication.data.CreditScoreProjectionData;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Check;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Consultation;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.BureauRequirement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.ComponentResult;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evidence;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Projection;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Result;
import org.apache.fineract.onboarding.service.PersonalIdentifiers;

/** Pure board assembly shared by the individual board and the global dashboard. */
final class CreditOriginationBoardAssembler {

  static final String COMPLETED = "COMPLETED";
  static final String PAUSED = "PAUSED";

  /** Stalled means more than five days since the last recorded action (orange or red). */
  static final int STALLED_THRESHOLD_DAYS = 5;

  /** No prospect may go more than ten days without attention (red). */
  static final int INACTIVE_THRESHOLD_DAYS = 10;

  static final String AGING_UNIT = "CALENDAR_DAYS";
  static final String AGING_STALLED = "STALLED";
  static final String AGING_ON_TIME = "ON_TIME";
  static final String AGING_UNKNOWN = "UNKNOWN";
  static final String AGING_NOT_APPLICABLE = "NOT_APPLICABLE";
  static final String LIGHT_NONE = "NONE";
  static final String LIGHT_YELLOW = "YELLOW";
  static final String LIGHT_ORANGE = "ORANGE";
  static final String LIGHT_RED = "RED";

  /** Final outcomes that remove an application from the active origination population. */
  static final Set<String> INACTIVE_STATUSES =
      Set.of("CANCELLED", "LOST", "REJECTED", "WITHDRAWN", "WRITTEN_OFF");

  private static final Set<String> TERMINAL_STATUSES =
      Set.of("BLOCKED", "CANCELLED", "FAILED", "LOST", "REJECTED", "WITHDRAWN", "WRITTEN_OFF");
  private static final String UNAVAILABLE = "UNAVAILABLE";
  private static final String EVENT_SOURCE = "m_credit_origination_stage_event";
  private static final String SUBMITTED_SOURCE = "m_loan.submittedon_date";

  /** Without evidence the score depends on nothing else, and most historical credits have none. */
  private static final Map<WithoutEvidence, Result> SCORE_WITHOUT_EVIDENCE =
      new ConcurrentHashMap<>();

  private CreditOriginationBoardAssembler() {}

  static CreditOriginationBoardData assemble(
      final ApplicationContext application,
      final Map<CreditOriginationStageCode, StageEvidence> suppliedEvidence,
      final EventHistory history,
      final LocalDate businessDate) {
    return assemble(application, suppliedEvidence, history, null, null, businessDate);
  }

  /**
   * Folds Fineract evidence, published stage events and an optional verified CRM projection into
   * the board. The caller has already overlaid CRM stage evidence (see {@link #withCrmStages}).
   */
  static CreditOriginationBoardData assemble(
      final ApplicationContext application,
      final Map<CreditOriginationStageCode, StageEvidence> suppliedEvidence,
      final EventHistory history,
      final CrmProjection crm,
      final CreditOriginationSyncData sync,
      final LocalDate businessDate) {
    final Map<CreditOriginationStageCode, StageEvidence> evidence =
        new EnumMap<>(CreditOriginationStageCode.class);
    evidence.putAll(suppliedEvidence);

    final Map<CreditOriginationScoreComponent, ComponentEvidence> components =
        componentEvidence(history, crm);
    final Check bureau =
        CreditBureauFreshness.check(
            application.origin().type(),
            application.origin().submittedOn(),
            consultations(history, crm));
    final Result score = evaluate(application.scoringProfile(), components, bureau);

    CreditOriginationStageCode current = null;
    for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
      if (!evidence(evidence, code).completed()) {
        current = code;
        break;
      }
    }

    final List<CreditOriginationStageData> stages = new ArrayList<>();
    Entry currentEntry = Entry.UNKNOWN;
    String currentStatus = null;
    for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
      final StageEvidence item = evidence(evidence, code);
      final boolean scoring = code == CreditOriginationStageCode.PARAMETRIC_SCORE;
      final String status = status(code, current, item, scoring && score.paused());
      final Entry entry = entry(code, evidence, history, application);
      if (code == current) {
        currentEntry = entry;
        currentStatus = status;
      }
      stages.add(
          new CreditOriginationStageData(
              code.name(),
              code.getDisplayName(),
              status,
              item.completed() ? item.completedOn() : null,
              item.details(),
              entry.on(),
              item.lastUpdatedOn(),
              scoring ? (item.completed() ? List.of() : score.pendingRequirements()) : null,
              scoring ? scoreComponents(application.scoringProfile(), components, score) : null));
    }
    final Activity lastAction = lastAction(evidence, history, application, crm);
    final String responsibleParty =
        application.responsibleStaffName() != null
            ? application.responsibleStaffName()
            : crm == null ? null : crm.snapshot().responsibleOfficer();
    return new CreditOriginationBoardData(
        application.loanId(),
        application.clientId(),
        application.loanId(),
        application.prospectId(),
        current == null ? null : current.name(),
        List.copyOf(stages),
        application.officeId(),
        application.productId(),
        application.responsibleStaffId(),
        application.responsibleStaffName(),
        aging(current, currentStatus, currentEntry, lastAction, businessDate),
        application.applicationId(),
        application.customerName(),
        application.customerProfile() == null ? null : application.customerProfile().name(),
        responsibleParty,
        scoreData(application, score, offer(history, crm)),
        crm == null ? null : crm.decisions(),
        sync,
        new CreditOriginationApplicationData(
            application.origin().type() == null ? null : application.origin().type().name(),
            application.origin().typeSource(),
            application.origin().submittedOn(),
            crm == null ? null : PersonalIdentifiers.maskIdHash(crm.snapshot().idHash()),
            null,
            null,
            null),
        new CreditOriginationRegulatoryData(
            updatedBureau(
                application, bureau, responsibleParty, holdsProposal(current, currentStatus)),
            null,
            null,
            null),
        null);
  }

  /** Bureau queries of this application in Fineract, and the latest one the CRM knows. */
  private static List<Consultation> consultations(
      final EventHistory history, final CrmProjection crm) {
    final ComponentEvidence published =
        history.component(CreditOriginationScoreComponent.CREDIT_BUREAU);
    final Consultation recorded =
        published == null || !COMPLETED.equals(published.status())
            ? null
            : new Consultation(
                published.occurredOn(),
                true,
                published.sourceReference(),
                published.authorization() == null ? null : published.authorization().by(),
                published.authorization() == null ? null : published.authorization().on());
    return Stream.of(recorded, crm == null ? null : crm.consultation())
        .filter(Objects::nonNull)
        .toList();
  }

  /** The proposal is only held back while the application has not reached it. */
  private static boolean holdsProposal(
      final CreditOriginationStageCode current, final String currentStatus) {
    return current != null
        && current.ordinal() < CreditOriginationStageCode.LEGAL_INSTRUMENTATION.ordinal()
        && !INACTIVE_STATUSES.contains(currentStatus);
  }

  private static UpdatedBureau updatedBureau(
      final ApplicationContext application,
      final Check check,
      final String responsibleParty,
      final boolean holdsProposal) {
    final Consultation consultation = check.consultation();
    return new UpdatedBureau(
        check.status(),
        check.reason(),
        application.origin().submittedOn(),
        consultation == null ? null : consultation.consultedOn(),
        consultation == null ? null : consultation.reference(),
        consultation == null ? null : consultation.authorizedBy(),
        consultation == null ? null : consultation.authorizedOn(),
        responsibleParty,
        !check.satisfied() && holdsProposal
            ? CreditOriginationRegulatoryData.BLOCKS_PROPOSAL
            : null);
  }

  /**
   * Overlays CRM stage evidence on Fineract evidence. Twenty CRM is authoritative up to legal
   * instrumentation; Fineract stays authoritative for disbursement and recovery, and a CRM WON only
   * shows disbursement as awaiting Fineract while Fineract has not confirmed it.
   */
  static Map<CreditOriginationStageCode, StageEvidence> withCrmStages(
      final Map<CreditOriginationStageCode, StageEvidence> fineract, final CrmProjection crm) {
    final Map<CreditOriginationStageCode, StageEvidence> merged =
        new EnumMap<>(CreditOriginationStageCode.class);
    merged.putAll(fineract);
    if (crm == null) {
      return merged;
    }
    crm.stages()
        .forEach(
            (code, item) -> {
              if (code != CreditOriginationStageCode.DISBURSEMENT
                  || !evidence(merged, code).completed()) {
                merged.put(code, item);
              }
            });
    return merged;
  }

  static String normalize(final String value) {
    return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
  }

  private static Result evaluate(
      final CreditCustomerProfile profile,
      final Map<CreditOriginationScoreComponent, ComponentEvidence> components,
      final Check bureau) {
    final Map<CreditOriginationScoreComponent, Evidence> evidence =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    components.forEach(
        (component, item) ->
            evidence.put(component, new Evidence(item.status(), item.measurement())));
    final ComponentEvidence bureauEvidence =
        components.get(CreditOriginationScoreComponent.CREDIT_BUREAU);
    final BureauRequirement requirement =
        new BureauRequirement(
            bureau.required(),
            bureau.satisfied(),
            bureau.covers(bureauEvidence == null ? null : bureauEvidence.occurredOn()));
    return evidence.isEmpty()
        ? SCORE_WITHOUT_EVIDENCE.computeIfAbsent(
            new WithoutEvidence(profile, requirement),
            key -> CreditParametricScoreEvaluator.evaluate(profile, evidence, requirement))
        : CreditParametricScoreEvaluator.evaluate(profile, evidence, requirement);
  }

  private record WithoutEvidence(CreditCustomerProfile profile, BureauRequirement bureau) {}

  /** Latest evidence per component across published events and the CRM projection. */
  private static Map<CreditOriginationScoreComponent, ComponentEvidence> componentEvidence(
      final EventHistory history, final CrmProjection crm) {
    final Map<CreditOriginationScoreComponent, ComponentEvidence> components =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    for (CreditOriginationScoreComponent component : CreditOriginationScoreComponent.values()) {
      final ComponentEvidence published = history.component(component);
      final ComponentEvidence projected = crm == null ? null : crm.components().get(component);
      final ComponentEvidence latest =
          projected != null
                  && (published == null || projected.occurredOn().isAfter(published.occurredOn()))
              ? projected
              : published;
      if (latest != null) {
        components.put(component, latest);
      }
    }
    return components;
  }

  private static OfferEvidence offer(final EventHistory history, final CrmProjection crm) {
    final OfferEvidence published = history.offer();
    final OfferEvidence projected = crm == null ? null : crm.offer();
    if (projected == null) {
      return published;
    }
    return published == null || projected.occurredOn().isAfter(published.occurredOn())
        ? projected
        : published;
  }

  private static CreditParametricScoreData scoreData(
      final ApplicationContext application, final Result score, final OfferEvidence offer) {
    return new CreditParametricScoreData(
        score.state().name(),
        application.customerProfile() == null ? null : application.customerProfile().name(),
        application.scoringProfile() == null ? null : application.scoringProfile().name(),
        score.filtersSatisfied(),
        score.satisfiedFilters(),
        score.requiredFilters(),
        score.evaluatedBlocks(),
        CreditParametricScoreEvaluator.BLOCKS,
        score.accumulatedPoints(),
        CreditParametricScoreEvaluator.TOTAL_POINTS,
        score.finalScore(),
        score.outcome() == null ? null : score.outcome().name(),
        score.projectedOutcome() == null ? null : score.projectedOutcome().name(),
        score.paused(),
        score.pauseReason(),
        offer == null
            ? null
            : new CreditOriginationOfferEventData(
                offer.occurredOn(),
                offer.source(),
                offer.sourceReference(),
                offer.offerType(),
                offer.actorId(),
                offer.actorName()),
        score.pendingRequirements(),
        score.provisionalPoints(),
        projectionData(score.projection()));
  }

  private static CreditScoreProjectionData projectionData(final Projection projection) {
    return projection == null
        ? null
        : new CreditScoreProjectionData(
            projection.minimum(),
            projection.maximum(),
            projection.provisional(),
            projection.possibleOutcomes().stream().map(Enum::name).toList(),
            projection.guaranteedOutcome() == null ? null : projection.guaranteedOutcome().name(),
            projection.pendingBlocks().stream().map(Enum::name).toList(),
            projection.scenarios().stream()
                .map(
                    scenario ->
                        new CreditScoreProjectionData.Scenario(
                            scenario.points(),
                            CreditParametricScoreEvaluator.Outcome.of(scenario.points()).name(),
                            scenario.blocks().entrySet().stream()
                                .map(
                                    block ->
                                        new CreditScoreProjectionData.BlockPoints(
                                            block.getKey().name(), block.getValue()))
                                .toList()))
                .toList());
  }

  private static StageEvidence evidence(
      final Map<CreditOriginationStageCode, StageEvidence> evidence,
      final CreditOriginationStageCode code) {
    return evidence.getOrDefault(code, StageEvidence.missing());
  }

  private static String status(
      final CreditOriginationStageCode code,
      final CreditOriginationStageCode current,
      final StageEvidence evidence,
      final boolean paused) {
    if (evidence.completed()) {
      return COMPLETED;
    }
    final String sourceStatus = normalize(evidence.sourceStatus());
    if (TERMINAL_STATUSES.contains(sourceStatus)) {
      return sourceStatus;
    }
    if (paused) {
      return PAUSED;
    }
    return code == current ? "CURRENT" : "PENDING";
  }

  /**
   * A phase is entered when every earlier phase has completed, i.e. at the latest earlier
   * completion. ONBOARDING is entered at its first event or prospect registration. A phase that was
   * completed and later reopened is re-entered at its first event after that completion. Any
   * missing prerequisite timestamp leaves the entry unknown; no other date is substituted.
   */
  private static Entry entry(
      final CreditOriginationStageCode code,
      final Map<CreditOriginationStageCode, StageEvidence> evidence,
      final EventHistory history,
      final ApplicationContext application) {
    final StageEvidence item = evidence(evidence, code);
    final StageTimeline timeline = history.timeline(code);
    final Entry base =
        code.ordinal() == 0
            ? onboardingEntry(timeline.firstEventOn(), application.prospectCreatedOn())
            : priorCompletionEntry(code, evidence);
    if (!item.completed()
        && timeline.reopenedOn() != null
        && (base.on() == null || timeline.reopenedOn().isAfter(base.on()))) {
      return new Entry(timeline.reopenedOn(), "STAGE_REOPENED");
    }
    if (item.completed()
        && base.on() != null
        && item.completedOn() != null
        && base.on().isAfter(item.completedOn())) {
      // Completed before its prerequisites: the entry moment is not established by evidence.
      return Entry.UNKNOWN;
    }
    return base;
  }

  private static Entry onboardingEntry(
      final OffsetDateTime firstEventOn, final OffsetDateTime prospectCreatedOn) {
    if (firstEventOn != null
        && (prospectCreatedOn == null || !prospectCreatedOn.isBefore(firstEventOn))) {
      return new Entry(firstEventOn, EVENT_SOURCE);
    }
    return prospectCreatedOn == null
        ? Entry.UNKNOWN
        : new Entry(prospectCreatedOn, "m_prospect_registration.created_on_utc");
  }

  private static Entry priorCompletionEntry(
      final CreditOriginationStageCode code,
      final Map<CreditOriginationStageCode, StageEvidence> evidence) {
    OffsetDateTime latest = null;
    for (CreditOriginationStageCode prior : CreditOriginationStageCode.values()) {
      if (prior == code) {
        break;
      }
      final StageEvidence item = evidence(evidence, prior);
      if (!item.completed() || item.completedOn() == null) {
        return Entry.UNKNOWN;
      }
      if (latest == null || item.completedOn().isAfter(latest)) {
        latest = item.completedOn();
      }
    }
    return new Entry(latest, "PRIOR_STAGE_COMPLETION");
  }

  /**
   * The latest recorded action: any stage or component event, any Fineract lifecycle evidence, the
   * loan submission and the CRM timeline. Equal timestamps keep the first source in this order.
   */
  private static Activity lastAction(
      final Map<CreditOriginationStageCode, StageEvidence> evidence,
      final EventHistory history,
      final ApplicationContext application,
      final CrmProjection crm) {
    Activity latest = Activity.NONE;
    latest = latest.or(history.latestOccurredOn(), EVENT_SOURCE);
    for (StageEvidence item : evidence.values()) {
      latest =
          latest.or(item.lastUpdatedOn(), item.details() == null ? null : item.details().source());
      latest =
          latest.or(item.completedOn(), item.details() == null ? null : item.details().source());
    }
    latest = latest.or(application.submittedOn(), SUBMITTED_SOURCE);
    if (crm != null) {
      latest = latest.or(crm.lastActionOn(), CreditOriginationCrmProjectionService.TIMELINE_SOURCE);
    }
    return latest;
  }

  private static CreditOriginationAgingData aging(
      final CreditOriginationStageCode current,
      final String currentStatus,
      final Entry entry,
      final Activity lastAction,
      final LocalDate businessDate) {
    if (current == null) {
      return null;
    }
    final Long daysInStage = TenantDays.between(entry.on(), businessDate);
    final Long idle = TenantDays.between(lastAction.on(), businessDate);
    final String status;
    final String light;
    if (current == CreditOriginationStageCode.RECOVERY
        || INACTIVE_STATUSES.contains(currentStatus)) {
      status = AGING_NOT_APPLICABLE;
      light = AGING_NOT_APPLICABLE;
    } else if (idle == null) {
      status = AGING_UNKNOWN;
      light = AGING_UNKNOWN;
    } else {
      status = idle > STALLED_THRESHOLD_DAYS ? AGING_STALLED : AGING_ON_TIME;
      light = trafficLight(idle);
    }
    return new CreditOriginationAgingData(
        current.name(),
        entry.on(),
        entry.source(),
        businessDate,
        daysInStage,
        status,
        STALLED_THRESHOLD_DAYS,
        AGING_UNIT,
        lastAction.on(),
        lastAction.source(),
        idle,
        light,
        INACTIVE_THRESHOLD_DAYS);
  }

  /** 0 days NONE, 1-5 YELLOW, 6-10 ORANGE, more than 10 RED. */
  static String trafficLight(final long days) {
    if (days == 0) {
      return LIGHT_NONE;
    }
    if (days <= STALLED_THRESHOLD_DAYS) {
      return LIGHT_YELLOW;
    }
    return days <= INACTIVE_THRESHOLD_DAYS ? LIGHT_ORANGE : LIGHT_RED;
  }

  private static List<CreditOriginationScoreComponentData> scoreComponents(
      final CreditCustomerProfile profile,
      final Map<CreditOriginationScoreComponent, ComponentEvidence> components,
      final Result score) {
    final List<CreditOriginationScoreComponentData> data = new ArrayList<>();
    for (CreditOriginationScoreComponent component : CreditOriginationScoreComponent.values()) {
      final ComponentEvidence item = components.get(component);
      final ComponentResult result = score.components().get(component);
      final Applicability applicability = component.applicability(profile);
      data.add(
          new CreditOriginationScoreComponentData(
              component.name(),
              component.getDisplayName(),
              applicability == Applicability.REQUIRED,
              item == null ? UNAVAILABLE : item.status(),
              item == null ? null : item.source(),
              item == null ? null : item.sourceReference(),
              item == null ? null : item.occurredOn(),
              item == null ? null : item.recordedOn(),
              item == null ? null : item.reason(),
              component.getKind().name(),
              applicability.name(),
              result.evaluation().name(),
              result.detail(),
              result.points(),
              component.getMaxPoints(),
              result.measuredValue(),
              result.requiredValue(),
              item == null || item.measurement() == null ? null : item.measurement().resultCode(),
              score.provisionalBlocks().get(component)));
    }
    return List.copyOf(data);
  }

  private static <E extends Enum<E>> E parse(final Class<E> type, final String value) {
    try {
      return Enum.valueOf(type, normalize(value));
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  record StageEvidence(
      boolean completed,
      OffsetDateTime completedOn,
      String sourceStatus,
      CreditOriginationStageDetailsData details,
      OffsetDateTime lastUpdatedOn) {

    StageEvidence(
        final boolean completed,
        final OffsetDateTime completedOn,
        final String sourceStatus,
        final CreditOriginationStageDetailsData details) {
      this(completed, completedOn, sourceStatus, details, completedOn);
    }

    static StageEvidence missing() {
      return new StageEvidence(false, null, null, null, null);
    }
  }

  /**
   * Identity, scope and ownership of one credit application. loanId is null for a CRM prospect
   * without a Fineract loan; applicationId is the CRM Application ID. customerProfile is the
   * resolved display profile; scoringProfile is the profile whose requirements apply. submittedOn
   * is the Fineract loan submission, a recorded action; origin is what the application asks for.
   */
  record ApplicationContext(
      Long loanId,
      Long clientId,
      Long prospectId,
      OffsetDateTime prospectCreatedOn,
      Long officeId,
      Long productId,
      Long responsibleStaffId,
      String responsibleStaffName,
      String applicationId,
      String customerName,
      CreditCustomerProfile customerProfile,
      CreditCustomerProfile scoringProfile,
      OffsetDateTime submittedOn,
      Origin origin) {

    /** A Fineract application without CRM or profile evidence. */
    ApplicationContext(
        final Long loanId,
        final Long clientId,
        final Long prospectId,
        final OffsetDateTime prospectCreatedOn,
        final Long officeId,
        final Long productId,
        final Long responsibleStaffId,
        final String responsibleStaffName) {
      this(
          loanId,
          clientId,
          prospectId,
          prospectCreatedOn,
          officeId,
          productId,
          responsibleStaffId,
          responsibleStaffName,
          null,
          null,
          null,
          null,
          null,
          Origin.UNKNOWN);
    }
  }

  /** The type of the application, the record it comes from and when it was submitted. */
  record Origin(CreditApplicationType type, String typeSource, OffsetDateTime submittedOn) {
    static final Origin UNKNOWN = new Origin(null, null, null);
  }

  /** Who authorized a Credit Bureau query, and when. */
  record Authorization(String by, OffsetDateTime on) {}

  /** One row of m_credit_origination_stage_event, stage-level when componentCode is null. */
  record EventRow(
      String stageCode,
      String componentCode,
      String status,
      OffsetDateTime occurredOn,
      OffsetDateTime recordedOn,
      Long actorId,
      String actorName,
      String source,
      String sourceReference,
      String reason,
      Measurement measurement,
      Authorization authorization) {

    EventRow(
        final String stageCode,
        final String componentCode,
        final String status,
        final OffsetDateTime occurredOn,
        final OffsetDateTime recordedOn,
        final Long actorId,
        final String actorName,
        final String source,
        final String sourceReference,
        final String reason) {
      this(
          stageCode,
          componentCode,
          status,
          occurredOn,
          recordedOn,
          actorId,
          actorName,
          source,
          sourceReference,
          reason,
          Measurement.EMPTY,
          null);
    }
  }

  record ComponentEvidence(
      String status,
      OffsetDateTime occurredOn,
      OffsetDateTime recordedOn,
      String source,
      String sourceReference,
      String reason,
      Measurement measurement,
      Authorization authorization) {}

  /** The recorded deposit/investment offer of a paused application. */
  record OfferEvidence(
      OffsetDateTime occurredOn,
      String source,
      String sourceReference,
      String offerType,
      Long actorId,
      String actorName) {}

  /** A verified, fresh CRM snapshot translated into board evidence. */
  record CrmProjection(
      Snapshot snapshot,
      Map<CreditOriginationStageCode, StageEvidence> stages,
      Map<CreditOriginationScoreComponent, ComponentEvidence> components,
      OfferEvidence offer,
      List<CreditOriginationDecisionData> decisions,
      OffsetDateTime lastActionOn,
      Consultation consultation) {}

  record StageTimeline(OffsetDateTime firstEventOn, OffsetDateTime reopenedOn) {
    static final StageTimeline EMPTY = new StageTimeline(null, null);
  }

  private record Entry(OffsetDateTime on, String source) {
    static final Entry UNKNOWN = new Entry(null, null);
  }

  private record Activity(OffsetDateTime on, String source) {
    static final Activity NONE = new Activity(null, null);

    Activity or(final OffsetDateTime candidate, final String candidateSource) {
      return candidate != null && (on == null || candidate.isAfter(on))
          ? new Activity(candidate, candidateSource)
          : this;
    }
  }

  /**
   * Deterministic fold over one application's stage events. Rows must arrive newest first
   * (occurred_on_utc DESC, id DESC): the first row per stage or component is the latest evidence,
   * and repeated events inside a phase never move its entry timestamp.
   */
  static final class EventHistory {

    private final Map<CreditOriginationStageCode, StageEvidence> latest =
        new EnumMap<>(CreditOriginationStageCode.class);
    private final Map<CreditOriginationStageCode, TimelineFold> timelines =
        new EnumMap<>(CreditOriginationStageCode.class);
    private final Map<CreditOriginationScoreComponent, ComponentEvidence> components =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    private OffsetDateTime latestOccurredOn;
    private OfferEvidence offer;

    void accept(final EventRow row) {
      final CreditOriginationStageCode stage =
          parse(CreditOriginationStageCode.class, row.stageCode());
      if (stage == null || row.occurredOn() == null) {
        return;
      }
      if (latestOccurredOn == null || row.occurredOn().isAfter(latestOccurredOn)) {
        latestOccurredOn = row.occurredOn();
      }
      final String status = normalize(row.status());
      if (row.componentCode() != null) {
        final CreditOriginationScoreComponent component =
            parse(CreditOriginationScoreComponent.class, row.componentCode());
        if (component != null && stage == CreditOriginationStageCode.PARAMETRIC_SCORE) {
          components.putIfAbsent(
              component,
              new ComponentEvidence(
                  status,
                  row.occurredOn(),
                  row.recordedOn(),
                  row.source(),
                  row.sourceReference(),
                  row.reason(),
                  row.measurement() == null ? Measurement.EMPTY : row.measurement(),
                  row.authorization()));
        }
        return;
      }
      if (stage == CreditOriginationStageCode.PARAMETRIC_SCORE
          && PAUSED.equals(status)
          && offer == null) {
        offer =
            new OfferEvidence(
                row.occurredOn(),
                row.source(),
                row.sourceReference(),
                null,
                row.actorId(),
                row.actorName());
      }
      final boolean completed = COMPLETED.equals(status);
      latest.putIfAbsent(
          stage,
          new StageEvidence(
              completed,
              completed ? row.occurredOn() : null,
              status,
              new CreditOriginationStageDetailsData(
                  row.source(),
                  status,
                  row.actorId(),
                  row.actorName(),
                  row.sourceReference(),
                  row.reason(),
                  null,
                  null,
                  null,
                  null),
              row.occurredOn()));
      timelines
          .computeIfAbsent(stage, ignored -> new TimelineFold())
          .accept(completed, row.occurredOn());
    }

    StageEvidence latest(final CreditOriginationStageCode stage) {
      return latest.get(stage);
    }

    StageTimeline timeline(final CreditOriginationStageCode stage) {
      final TimelineFold fold = timelines.get(stage);
      return fold == null ? StageTimeline.EMPTY : fold.toTimeline();
    }

    ComponentEvidence component(final CreditOriginationScoreComponent component) {
      return components.get(component);
    }

    OffsetDateTime latestOccurredOn() {
      return latestOccurredOn;
    }

    OfferEvidence offer() {
      return offer;
    }
  }

  private static final class TimelineFold {

    private OffsetDateTime firstEventOn;
    private OffsetDateTime lastCompletedOn;
    private OffsetDateTime reopenedOn;
    private OffsetDateTime openSince;

    void accept(final boolean completed, final OffsetDateTime occurredOn) {
      firstEventOn = occurredOn;
      if (lastCompletedOn != null) {
        return;
      }
      if (completed) {
        lastCompletedOn = occurredOn;
        reopenedOn = openSince;
      } else {
        openSince = occurredOn;
      }
    }

    StageTimeline toTimeline() {
      return new StageTimeline(firstEventOn, reopenedOn);
    }
  }
}
