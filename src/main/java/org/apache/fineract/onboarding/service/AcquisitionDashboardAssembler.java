/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.AccountData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DepositType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.EventType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.JourneyStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.OperationsData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.RequirementData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.RequirementStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.RetentionData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.Source;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.StageData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.StageStatus;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TimelineEventData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TransactionData;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.EnrollmentAgingData;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.DocumentEvidence;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.AcquisitionProjectionService.Projection;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transaction;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transactions;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;

/**
 * Builds the v1.3 journey. Twenty CRM alone decides the first three stages, both systems decide the
 * activation, and the posted transactions of the account decide the last two.
 */
final class AcquisitionDashboardAssembler {

  private static final String MIFOS_SOURCE = "MIFOS_X";
  private static final StageEvidence NO_EVIDENCE =
      new StageEvidence(null, null, null, null, null, null, null);

  /** Mifos X records these events itself, so the copy of the CRM is left out of the timeline. */
  private static final Set<EventType> NATIVE_EVENTS =
      Set.of(EventType.ACCOUNT_ACTIVATED, EventType.FIRST_DEPOSIT, EventType.WITHDRAWAL);

  private final Projection projection;
  private final Snapshot snapshot;
  private final PipelineState state;
  private final Account account;
  private final Transactions transactions;
  private final ZoneId zone;
  private final Instant now;
  private final List<RequirementData> requirements;
  private final boolean documentsValidated;
  private final AcquisitionStageCode currentStage;

  private AcquisitionDashboardAssembler(
      final Projection projection,
      final Account account,
      final Transactions transactions,
      final ZoneId zone,
      final Instant now) {
    this.projection = projection;
    this.snapshot = projection.snapshot();
    this.state =
        snapshot == null || snapshot.state() == null ? PipelineState.UNKNOWN : snapshot.state();
    this.account = account;
    this.transactions = transactions;
    this.zone = zone;
    this.now = now;
    this.requirements = requirements();
    this.documentsValidated =
        requirements.stream()
            .filter(requirement -> !Boolean.FALSE.equals(requirement.required()))
            .allMatch(requirement -> requirement.status() == RequirementStatus.VALIDATED);
    this.currentStage = currentStage();
  }

  static AcquisitionDashboardData assemble(
      final Projection projection,
      final Account account,
      final Transactions transactions,
      final ZoneId zone,
      final Instant now) {
    return new AcquisitionDashboardAssembler(projection, account, transactions, zone, now).build();
  }

  private AcquisitionDashboardData build() {
    final List<StageData> stages =
        Arrays.stream(AcquisitionStageCode.values()).map(this::stage).toList();
    return new AcquisitionDashboardData(
        projection.sourceStatus(),
        text(projection.observedAt()),
        snapshot == null ? null : state.name(),
        journeyStatus(stages),
        currentStage,
        snapshot == null ? null : snapshot.applicationId(),
        snapshot == null ? null : EnrollmentDashboardService.maskIdHash(snapshot.idHash()),
        snapshot == null ? null : snapshot.originatingCreditApplicationId(),
        account.data(),
        stages,
        requirements,
        timeline(),
        operations(),
        snapshot == null
            ? null
            : AcquisitionFileIndexAssembler.summary(snapshot, account.data().legalForm()),
        snapshot == null || snapshot.retention() == null
            ? new RetentionData(null, null)
            : new RetentionData(
                snapshot.retention().periodYears(), snapshot.retention().policyReference()));
  }

  private JourneyStatus journeyStatus(final List<StageData> stages) {
    if (state == PipelineState.LOST) {
      return JourneyStatus.LOST;
    }
    if (state == PipelineState.UNKNOWN) {
      return JourneyStatus.UNKNOWN;
    }
    return stages.stream().allMatch(stage -> stage.status() == StageStatus.COMPLETED)
        ? JourneyStatus.COMPLETED
        : JourneyStatus.IN_PROGRESS;
  }

  /** The first stage that still waits for something, as the CRM state and the account show it. */
  private AcquisitionStageCode currentStage() {
    if (state == PipelineState.VERIFIED && documentsValidated) {
      return AcquisitionStageCode.APPROVAL;
    }
    if (state != PipelineState.WON) {
      return state.stage();
    }
    if (!account.activated()) {
      return AcquisitionStageCode.ACTIVATION;
    }
    if (transactions.firstDeposit() == null) {
      return AcquisitionStageCode.DEPOSIT;
    }
    return transactions.firstWithdrawal() == null ? AcquisitionStageCode.WITHDRAWAL : null;
  }

  private StageStatus status(final AcquisitionStageCode stage) {
    if (completed(stage)) {
      return StageStatus.COMPLETED;
    }
    if (account.ended()
        && (transactionStage(stage)
            || (stage == AcquisitionStageCode.ACTIVATION && !account.activated()))) {
      return StageStatus.BLOCKED;
    }
    if (state == PipelineState.LOST) {
      return StageStatus.CANCELLED;
    }
    if (stage == currentStage) {
      return state == PipelineState.ACTION_REQUIRED
          ? StageStatus.ACTION_REQUIRED
          : StageStatus.CURRENT;
    }
    if (transactionStage(stage)) {
      return StageStatus.PENDING;
    }
    // Without a CRM state, or once the CRM has left the stage without evidence of its completion.
    return currentStage == null || stage.compareTo(currentStage) < 0
        ? StageStatus.UNAVAILABLE
        : StageStatus.PENDING;
  }

  private boolean completed(final AcquisitionStageCode stage) {
    return switch (stage) {
      case DEPOSIT -> transactions.firstDeposit() != null;
      case WITHDRAWAL -> transactions.firstWithdrawal() != null;
      case ACTIVATION -> state == PipelineState.WON && account.activated();
      case COMPLIANCE ->
          documentsValidated && (state == PipelineState.VERIFIED || completedInCrm(stage));
      case ONBOARDING, APPROVAL -> completedInCrm(stage);
    };
  }

  /** A completion recorded before the CRM returned to the stage or to an earlier one is void. */
  private boolean completedInCrm(final AcquisitionStageCode stage) {
    return snapshot != null
        && evidence(stage).completedAt() != null
        && (state.stage() == null || state.stage().compareTo(stage) > 0);
  }

  private StageEvidence evidence(final AcquisitionStageCode stage) {
    return snapshot == null || transactionStage(stage)
        ? NO_EVIDENCE
        : snapshot.stages().getOrDefault(stage, NO_EVIDENCE);
  }

  /** Decided by the transactions of the account alone. */
  private static boolean transactionStage(final AcquisitionStageCode stage) {
    return stage.compareTo(AcquisitionStageCode.ACTIVATION) > 0;
  }

  private StageData stage(final AcquisitionStageCode stage) {
    final StageStatus status = status(stage);
    final StageEvidence evidence = evidence(stage);
    final Moment entered;
    final Moment completed;
    switch (stage) {
      case ACTIVATION -> {
        entered = Moment.of(evidence.enteredAt());
        completed = Moment.of(account.activatedOn());
      }
      case DEPOSIT -> {
        entered = Moment.of(account.activatedOn());
        completed = moment(transactions.firstDeposit());
      }
      case WITHDRAWAL -> {
        entered = moment(transactions.firstDeposit());
        completed = moment(transactions.firstWithdrawal());
      }
      default -> {
        entered = Moment.of(evidence.enteredAt());
        completed = Moment.of(evidence.completedAt());
      }
    }
    final boolean done = status == StageStatus.COMPLETED;
    final Moment lastAction = lastAction(stage, status);
    return new StageData(
        stage,
        status,
        source(stage),
        text(entered),
        done ? text(completed) : null,
        done ? minutes(entered, completed) : null,
        done ? days(entered, completed) : null,
        text(lastAction),
        PersonalIdentifiers.mask(evidence.lastAction()),
        aging(stage, status, lastAction),
        officer(stage, evidence),
        evidence.responsibleRole(),
        evidence.pendingRequirements() == null
            ? null
            : evidence.pendingRequirements().stream().map(PersonalIdentifiers::mask).toList(),
        status == StageStatus.ACTION_REQUIRED
            ? PersonalIdentifiers.mask(snapshot.actionRequiredReason())
            : null,
        reference(stage));
  }

  private static Source source(final AcquisitionStageCode stage) {
    return switch (stage) {
      case ONBOARDING, COMPLIANCE, APPROVAL -> Source.TWENTY_CRM;
      case ACTIVATION -> Source.TWENTY_CRM_AND_MIFOS_X;
      case DEPOSIT, WITHDRAWAL -> Source.MIFOS_X;
    };
  }

  private String officer(final AcquisitionStageCode stage, final StageEvidence evidence) {
    return switch (stage) {
      case DEPOSIT -> cashier(transactions.firstDeposit());
      case WITHDRAWAL -> cashier(transactions.firstWithdrawal());
      default -> evidence.responsibleOfficer();
    };
  }

  private static String cashier(final Transaction transaction) {
    return transaction == null ? null : transaction.cashier();
  }

  private String reference(final AcquisitionStageCode stage) {
    return switch (stage) {
      case ONBOARDING, COMPLIANCE, APPROVAL -> snapshot == null ? null : snapshot.applicationId();
      case ACTIVATION -> account.data().accountNumber();
      case DEPOSIT -> id(transactions.firstDeposit());
      case WITHDRAWAL -> id(transactions.firstWithdrawal());
    };
  }

  private static String id(final Transaction transaction) {
    return transaction == null ? null : String.valueOf(transaction.id());
  }

  /**
   * The last action recorded on the stage. While the CRM reports nothing about the current stage
   * yet, it is the last one of the earlier stages; a report without a last action leaves it
   * unknown, since the date on which the stage started does not tell when somebody last acted.
   */
  private Moment lastAction(final AcquisitionStageCode stage, final StageStatus status) {
    if (transactionStage(stage)) {
      final Transaction own =
          stage == AcquisitionStageCode.DEPOSIT
              ? transactions.firstDeposit()
              : transactions.firstWithdrawal();
      if (own != null) {
        return moment(own);
      }
      if (stage != currentStage) {
        return null;
      }
      return stage == AcquisitionStageCode.DEPOSIT
          ? Moment.of(account.activatedOn())
          : moment(transactions.firstDeposit());
    }
    if (stage == AcquisitionStageCode.ACTIVATION && status == StageStatus.COMPLETED) {
      return Moment.of(account.activatedOn());
    }
    if (stage != currentStage || snapshot.stages().containsKey(stage)) {
      return Moment.of(evidence(stage).lastActionAt());
    }
    return snapshot.stages().entrySet().stream()
        .filter(entry -> entry.getKey().compareTo(stage) < 0)
        .map(Map.Entry::getValue)
        .flatMap(earlier -> Stream.of(earlier.completedAt(), earlier.lastActionAt()))
        .filter(Objects::nonNull)
        .max(Comparator.naturalOrder())
        .map(Moment::of)
        .orElse(null);
  }

  /**
   * Calendar days without action, only while a prospect waits. A customer whose account already
   * holds money is not a prospect, so an account without withdrawals is never overdue.
   */
  private EnrollmentAgingData aging(
      final AcquisitionStageCode stage, final StageStatus status, final Moment lastAction) {
    if ((status != StageStatus.CURRENT && status != StageStatus.ACTION_REQUIRED)
        || stage == AcquisitionStageCode.WITHDRAWAL) {
      return null;
    }
    final LocalDate today = LocalDate.ofInstant(now, zone);
    if (lastAction == null
        || (lastAction.instant() != null && lastAction.instant().isAfter(now))
        || date(lastAction).isAfter(today)) {
      return EnrollmentDashboardService.UNKNOWN_AGING;
    }
    final int days = Math.toIntExact(ChronoUnit.DAYS.between(date(lastAction), today));
    return new EnrollmentAgingData(
        days,
        EnrollmentDashboardService.trafficLight(days),
        stage == AcquisitionStageCode.DEPOSIT
            ? MIFOS_SOURCE
            : EnrollmentDashboardService.TIMELINE_SOURCE);
  }

  private List<RequirementData> requirements() {
    return Arrays.stream(DocumentType.values())
        .filter(document -> document.stage() == AcquisitionStageCode.COMPLIANCE)
        .map(this::requirement)
        .toList();
  }

  private RequirementData requirement(final DocumentType document) {
    final Boolean required = document.requiredFor(account.data().legalForm());
    if (snapshot == null || snapshot.documents() == null) {
      return new RequirementData(document, required, RequirementStatus.UNAVAILABLE, null, null);
    }
    final List<DocumentEvidence> supplied =
        snapshot.documents().stream().filter(evidence -> document == evidence.document()).toList();
    // Several results for one document contradict each other, so none of them is trusted.
    if (supplied.size() > 1) {
      return new RequirementData(document, required, RequirementStatus.UNAVAILABLE, null, null);
    }
    if (!supplied.isEmpty() && supplied.getFirst().status() != null) {
      final DocumentEvidence evidence = supplied.getFirst();
      final var status = RequirementStatus.valueOf(evidence.status().name());
      return new RequirementData(
          document,
          required,
          status,
          status == RequirementStatus.VALIDATED ? text(evidence.validatedAt()) : null,
          PersonalIdentifiers.mask(evidence.reason()));
    }
    final RequirementStatus status;
    if (required == null || state.stage() == null) {
      status = RequirementStatus.UNAVAILABLE;
    } else if (!required) {
      status = RequirementStatus.OPTIONAL;
    } else {
      status =
          state.stage() == AcquisitionStageCode.ONBOARDING
              ? RequirementStatus.NOT_YET_REQUIRED
              : RequirementStatus.PENDING_VALIDATION;
    }
    return new RequirementData(document, required, status, null, null);
  }

  private OperationsData operations() {
    final Transaction firstDeposit = transactions.firstDeposit();
    final Integer days =
        days(
            Moment.of(evidence(AcquisitionStageCode.ONBOARDING).enteredAt()),
            firstDeposit == null ? null : Moment.of(firstDeposit.date()));
    return new OperationsData(
        account.data().currencyCode(),
        transactions.deposits().count(),
        transactions.withdrawals().count(),
        exact(transactions.deposits().amount()),
        exact(transactions.withdrawals().amount()),
        transaction(firstDeposit),
        transaction(transactions.firstWithdrawal()),
        transactions.recent().stream().map(this::transaction).toList(),
        days);
  }

  private TransactionData transaction(final Transaction transaction) {
    return transaction == null
        ? null
        : new TransactionData(
            transaction.id(),
            transaction.type(),
            transaction.date().toString(),
            text(transaction.recordedAt()),
            text(moment(transaction)),
            exact(transaction.amount()),
            exact(transaction.runningBalance()),
            transaction.channel(),
            transaction.paymentType(),
            transaction.teller(),
            transaction.cashier(),
            transaction.branch());
  }

  private List<TimelineEventData> timeline() {
    final List<Event> events = new ArrayList<>();
    if (snapshot != null) {
      snapshot.timeline().stream()
          .filter(event -> event.type() != null && !NATIVE_EVENTS.contains(event.type()))
          .distinct()
          .map(
              event ->
                  new Event(
                      Moment.of(event.occurredAt()),
                      new TimelineEventData(
                          text(event.occurredAt()),
                          event.stage(),
                          event.type(),
                          event.document(),
                          event.actor(),
                          event.department(),
                          event.humanDecision(),
                          PersonalIdentifiers.mask(event.reason()),
                          Source.TWENTY_CRM,
                          null,
                          null)))
          .forEach(events::add);
    }
    if (account.activatedOn() != null) {
      events.add(
          new Event(
              Moment.of(account.activatedOn()),
              nativeEvent(
                  account.activatedOn().toString(),
                  AcquisitionStageCode.ACTIVATION,
                  EventType.ACCOUNT_ACTIVATED,
                  account.data().activatedBy(),
                  null)));
    }
    if (transactions.firstDeposit() != null) {
      events.add(
          event(
              transactions.firstDeposit(), AcquisitionStageCode.DEPOSIT, EventType.FIRST_DEPOSIT));
    }
    withdrawals()
        .forEach(
            withdrawal ->
                events.add(
                    event(withdrawal, AcquisitionStageCode.WITHDRAWAL, EventType.WITHDRAWAL)));
    return events.stream()
        .sorted(
            Comparator.comparing(
                    (Event event) -> position(event, events), Comparator.reverseOrder())
                .thenComparing(AcquisitionDashboardAssembler::rank, Comparator.reverseOrder())
                .thenComparing(event -> event.moment() != null && event.moment().instant() != null))
        .map(Event::data)
        .toList();
  }

  /** The first withdrawal and the recent ones, once each. */
  private List<Transaction> withdrawals() {
    final Map<Long, Transaction> withdrawals = new LinkedHashMap<>();
    if (transactions.firstWithdrawal() != null) {
      withdrawals.put(transactions.firstWithdrawal().id(), transactions.firstWithdrawal());
    }
    transactions.recent().stream()
        .filter(t -> t.type() == AcquisitionDashboardData.TransactionType.WITHDRAWAL)
        .forEach(t -> withdrawals.putIfAbsent(t.id(), t));
    return List.copyOf(withdrawals.values());
  }

  private Event event(
      final Transaction transaction, final AcquisitionStageCode stage, final EventType type) {
    final Moment moment = moment(transaction);
    return new Event(
        moment, nativeEvent(text(moment), stage, type, transaction.cashier(), transaction));
  }

  private static TimelineEventData nativeEvent(
      final String occurredAt,
      final AcquisitionStageCode stage,
      final EventType type,
      final String actor,
      final Transaction transaction) {
    return new TimelineEventData(
        occurredAt,
        stage,
        type,
        null,
        actor,
        null,
        false,
        null,
        Source.MIFOS_X,
        transaction == null ? null : transaction.id(),
        transaction == null ? null : exact(transaction.amount()));
  }

  /**
   * Where an event stands in the timeline. One with only a date follows the last event of its own
   * or an earlier stage on that day; one without any date goes to the end.
   */
  private Instant position(final Event event, final List<Event> events) {
    if (event.moment() == null) {
      return Instant.MIN;
    }
    if (event.moment().instant() != null) {
      return event.moment().instant();
    }
    final LocalDate day = event.moment().date();
    return events.stream()
        .filter(other -> other.moment() != null && other.moment().instant() != null)
        .filter(other -> rank(other) <= rank(event) && day.equals(date(other.moment())))
        .map(other -> other.moment().instant())
        .max(Comparator.naturalOrder())
        .orElseGet(() -> day.atStartOfDay(zone).toInstant());
  }

  private static int rank(final Event event) {
    return event.data().stage() == null ? -1 : event.data().stage().ordinal();
  }

  /** A transaction posted for an earlier day happened on that date, not when it was recorded. */
  private Moment moment(final Transaction transaction) {
    if (transaction == null) {
      return null;
    }
    final Moment recorded = Moment.of(transaction.recordedAt());
    return recorded != null && transaction.date().equals(date(recorded))
        ? recorded
        : Moment.of(transaction.date());
  }

  private LocalDate date(final Moment moment) {
    return moment.instant() == null ? moment.date() : LocalDate.ofInstant(moment.instant(), zone);
  }

  private static Long minutes(final Moment from, final Moment to) {
    if (from == null || to == null || from.instant() == null || to.instant() == null) {
      return null;
    }
    final long minutes = Duration.between(from.instant(), to.instant()).toMinutes();
    return minutes < 0 ? null : minutes;
  }

  private Integer days(final Moment from, final Moment to) {
    if (from == null || to == null || minutes(from, to) != null) {
      return null;
    }
    final long days = ChronoUnit.DAYS.between(date(from), date(to));
    return days < 0 ? null : Math.toIntExact(days);
  }

  private static String text(final Moment moment) {
    if (moment == null) {
      return null;
    }
    return moment.instant() == null ? moment.date().toString() : moment.instant().toString();
  }

  private static String text(final Instant instant) {
    return instant == null ? null : instant.toString();
  }

  private static String exact(final BigDecimal amount) {
    return amount == null ? null : amount.toPlainString();
  }

  /** A time as precise as its source: an instant, or only a calendar date. */
  private record Moment(Instant instant, LocalDate date) {
    static Moment of(final Instant instant) {
      return instant == null ? null : new Moment(instant, null);
    }

    static Moment of(final LocalDate date) {
      return date == null ? null : new Moment(null, date);
    }
  }

  private record Event(Moment moment, TimelineEventData data) {}

  /** The native account, with the dates that decide its stages. */
  record Account(AccountData data, SavingsAccountStatusType status, LocalDate activatedOn) {

    /** Stays true after the account closes: the milestone was reached. */
    boolean activated() {
      return activatedOn != null
          || AcquisitionBoardReadPlatformServiceImpl.isAtLeastActivated(status);
    }

    /** Rejected, withdrawn or closed: nothing more can happen on the account. */
    boolean ended() {
      return status.isClosed() || status.isPreMatureClosure();
    }

    static DepositType depositType(final int depositTypeEnum) {
      return switch (depositTypeEnum) {
        case 100 -> DepositType.SAVINGS;
        case 200 -> DepositType.FIXED_DEPOSIT;
        case 300 -> DepositType.RECURRING_DEPOSIT;
        case 400 -> DepositType.CURRENT_DEPOSIT;
        default -> null;
      };
    }

    static LegalForm legalForm(final int legalFormEnum) {
      return switch (legalFormEnum) {
        case 1 -> LegalForm.PERSON;
        case 2 -> LegalForm.ENTITY;
        default -> null;
      };
    }
  }
}
