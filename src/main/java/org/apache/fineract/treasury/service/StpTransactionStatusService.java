/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpData.OrderStatus;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryProcessingData.IssueKind;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryResponses.Decision;
import org.apache.fineract.treasury.service.TreasuryResponses.Effect;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Carries what STP said to the movements it belongs to, each event once and together with its
 * outcome. It follows the rules for the bank's answers: only a defined answer about an order of
 * ours is applied, older news changes nothing, and a contradiction waits for a person. Nothing here
 * settles a payment.
 */
@Component
@RequiredArgsConstructor
class StpTransactionStatusService {
  static final String NOT_ACCEPTED = "ANSWER_NOT_ACCEPTED";

  /** Failures in a row after which the rest waits for the next run. */
  private static final int GIVE_UP_AFTER = 3;

  private static final Pattern CODE = Pattern.compile("[A-Za-z0-9._-]{1,20}");

  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryIssues issues;
  private final StpEvents events;
  private final StpOrders orders;
  private final StpInboundTransactionService deposits;
  private final JdbcTreasuryBatchStore batches;

  private record Conclusion(
      EventStatus status, String code, Long orderId, Long batchId, Long transactionId) {}

  void process(TreasuryRun run) {
    int applied = 0;
    int doubtful = 0;
    int failures = 0;
    String problem = null;
    var due = events.due(settings.answersPerRun());
    for (long id : due) {
      try {
        var conclusion = process(run, id);
        failures = 0;
        if (conclusion.status() == EventStatus.REVIEW) doubtful++;
        if (conclusion.status() == EventStatus.APPLIED) applied++;
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        // The event stays as it was, and the next run takes it again.
        problem = TreasuryRuns.code(e);
        if (++failures == GIVE_UP_AFTER) break;
      }
    }
    if (due.isEmpty()) return;
    run.transactionsProcessed += applied;
    runs.report(
        run,
        Stage.RESPONSES,
        problem != null
            ? Result.RETRY_SCHEDULED
            : doubtful > 0 ? Result.REVIEW_REQUIRED : Result.SUCCEEDED,
        Subject.NONE,
        applied,
        problem != null ? problem : doubtful > 0 ? "ANSWERS_NEED_REVIEW" : null);
  }

  private Conclusion process(TreasuryRun run, long id) {
    try {
      return steps.commit(
          () -> {
            runs.beat(run);
            var event = events.lock(id);
            return conclude(run, event, apply(run, event));
          });
    } catch (GeneralPlatformDomainRuleException
        | PlatformApiDataValidationException
        | AbstractPlatformResourceNotFoundException e) {
      // The domain refuses this event, today and tomorrow. It must not block the ones after it.
      return steps.commit(
          () -> {
            runs.beat(run);
            var event = events.lock(id);
            return conclude(
                run,
                event,
                new Conclusion(
                    EventStatus.REVIEW,
                    NOT_ACCEPTED,
                    event.orderId(),
                    null,
                    event.transactionId()));
          });
    }
  }

  private Conclusion conclude(TreasuryRun run, StpEvents.Row event, Conclusion conclusion) {
    events.conclude(
        event,
        conclusion.status(),
        conclusion.code(),
        conclusion.orderId(),
        conclusion.transactionId(),
        run.id);
    if (conclusion.status() == EventStatus.REVIEW)
      issues.raise(
          run,
          IssueKind.STP_EVENT,
          event.id(),
          conclusion.batchId(),
          null,
          conclusion.code(),
          false);
    return conclusion;
  }

  private Conclusion apply(TreasuryRun run, StpEvents.Row event) {
    // The entry was kept with the notice, and reconciliation looks at it. It answers no order.
    if (event.kind() == Kind.STATEMENT)
      return new Conclusion(EventStatus.UNCHANGED, null, null, null, null);
    if (event.kind() == Kind.DEPOSIT) {
      var outcome = deposits.apply(event, false);
      return new Conclusion(outcome.status(), outcome.code(), null, null, outcome.transactionId());
    }
    var order = orders.byTrackingReference(event.trackingReference()).orElse(null);
    var decision = decide(order, event);
    if (decision.effect() == Effect.APPLIED) {
      record(order, event, decision.next(), null);
      if (decision.next() == TreasuryProcessingStatus.REJECTED) run.itemsRejected++;
    }
    return new Conclusion(
        switch (decision.effect()) {
          case APPLIED -> EventStatus.APPLIED;
          case SUPERSEDED -> EventStatus.SUPERSEDED;
          case REVIEW -> EventStatus.REVIEW;
          case UNCHANGED, DUPLICATE, RECONCILIATION -> EventStatus.UNCHANGED;
        },
        decision.code(),
        order == null ? null : order.id(),
        order == null ? null : order.batchId(),
        order == null ? null : order.transactionId());
  }

  static Decision decide(StpOrders.Row order, StpEvents.Row event) {
    if (order == null) return Decision.review("REFERENCE_UNMATCHED");
    // STP cannot know an order that never left, whatever it says about it.
    if (order.status() != OrderStatus.SUBMITTED && order.status() != OrderStatus.UNKNOWN)
      return Decision.review("ORDER_NOT_SENT");
    String mismatch = mismatch(order, event);
    if (mismatch != null) return Decision.review(mismatch);
    var next = next(event.meaning());
    if (next != null) return TreasuryResponses.decide(order.line(), event.providerStatus(), next);
    return Decision.review(
        switch (event.meaning()) {
          // What becomes of the customer's money then is not documented.
          case CANCELLED -> "CANCELLED_BY_STP";
          case RETURNED -> "RETURNED_BY_STP";
          case NOT_FOUND -> "ORDER_NOT_FOUND";
          default -> "RESULT_CODE_UNKNOWN";
        });
  }

  /**
   * Whether the event names another payment than this order, or null when nothing speaks for it.
   */
  private static String mismatch(StpOrders.Row order, StpEvents.Row event) {
    if (event.providerReference() != null
        && order.providerReference() != null
        && !event.providerReference().equals(order.providerReference()))
      return "REFERENCE_MISMATCH";
    return (event.amount() != null && event.amount().compareTo(order.amount()) != 0)
            || (event.currencyCode() != null && !event.currencyCode().equals(order.currencyCode()))
        ? "AMOUNT_MISMATCH"
        : null;
  }

  private static TreasuryProcessingStatus next(Meaning meaning) {
    return switch (meaning) {
      case IN_PROCESS -> TreasuryProcessingStatus.ACKNOWLEDGED;
      case APPLIED -> TreasuryProcessingStatus.ACCEPTED;
      case REJECTED -> TreasuryProcessingStatus.REJECTED;
      case CANCELLED, RETURNED, NOT_FOUND, UNRECOGNIZED -> null;
    };
  }

  private void record(
      StpOrders.Row order, StpEvents.Row event, TreasuryProcessingStatus next, String reason) {
    orders.move(
        order, OrderStatus.SUBMITTED, event.providerReference(), event.providerStatus(), null);
    batches.recordItemResult(
        order.batchId(),
        order.transactionId(),
        new ItemResult(
            next,
            event.providerReference(),
            code(event.providerStatus()),
            reason == null && next == TreasuryProcessingStatus.REJECTED
                ? "STP rejected the order."
                : reason));
  }

  /** Lines keep short codes only. The order keeps what STP sent. */
  static String code(String providerStatus) {
    return providerStatus != null && CODE.matcher(providerStatus).matches()
        ? providerStatus
        : "SEE_ORDER";
  }

  /** Applies an event that a person confirmed. The lifecycle of the movement still decides. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void applyReviewed(long eventId, String reason) {
    var event = events.lock(eventId);
    if (event.status() != EventStatus.REVIEW)
      throw new TreasuryErrors.Conflict("The event was decided already.");
    if (event.kind() == Kind.DEPOSIT) {
      // Another cause must be corrected first, and then the event is looked at again.
      var outcome =
          StpInboundTransactionService.TWIN.equals(event.reasonCode())
              ? deposits.apply(event, true)
              : null;
      if (outcome == null || outcome.transactionId() == null) throw notApplicable();
      // When its customer is not certain either, the next run raises that as an issue of its own.
      events.conclude(
          event,
          outcome.status(),
          outcome.code(),
          null,
          outcome.transactionId(),
          event.executionId());
      return;
    }
    var order = orders.byTrackingReference(event.trackingReference()).orElse(null);
    var next = next(event.meaning());
    if (next == null
        || order == null
        || (order.status() != OrderStatus.SUBMITTED && order.status() != OrderStatus.UNKNOWN)
        || mismatch(order, event) != null) throw notApplicable();
    record(order, event, next, reason);
    events.conclude(
        event,
        EventStatus.APPLIED,
        event.reasonCode(),
        order.id(),
        order.transactionId(),
        event.executionId());
  }

  private static RuntimeException notApplicable() {
    return refused(
        "answer.not.applicable",
        "Only a defined answer about an order that was sent, or a deposit held back as a possible"
            + " duplicate, can be applied.");
  }
}
