/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.StpData.OrderStatus;
import org.apache.fineract.treasury.service.StpData.Source;
import org.apache.fineract.treasury.service.StpIntegrationService.Connection;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryReferences.Scope;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.apache.fineract.treasury.stp.StpError;
import org.apache.fineract.treasury.stp.StpException;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.StpProvider.Submission;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Sends the orders of authorized batches to STP, each at most once, and asks what became of them.
 *
 * <p>An order is claimed, and the claim committed, before STP is called. Whatever interrupts the
 * call leaves an order of unknown outcome: it keeps its tracking reference, it is asked about, and
 * it is never sent again. Only an order that certainly did not leave gets another attempt.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class StpDispatch {
  static final String UNKNOWN_OUTCOME = TreasuryIssues.UNKNOWN_OUTCOME;
  static final String UNREACHABLE = "STP_UNREACHABLE";
  static final String NO_ANSWER = "STP_STATUS_NOT_AVAILABLE";
  static final String HOLD_NOT_RELEASED = "FUNDS_NOT_RELEASED";

  /** Failures in a row after which the rest waits for the next run. */
  private static final int GIVE_UP_AFTER = 3;

  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryDispatch dispatch;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryLimits limits;
  private final TreasuryReferences references;
  private final StpOrders orders;
  private final StpEvents events;
  private final StpFunds funds;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /** What became of one order in this run. */
  private enum Step {
    SENT,
    REFUSED,
    UNKNOWN,
    GIVEN_UP,
    POSTPONED,
    UNREACHABLE,
    /** Another run took it. */
    GONE
  }

  /**
   * Settles what earlier runs left behind, which needs no connection: a call that was cut off has
   * an unknown outcome, and an order whose signatures expired before it was sent never leaves.
   */
  void recover(TreasuryRun run) {
    for (long id : orders.interrupted()) {
      run.retries++;
      var order =
          commit(
              run,
              () -> {
                var interrupted = orders.lock(id);
                if (interrupted.status() != OrderStatus.SUBMITTING) return null;
                finish(interrupted, new Submission(StpProvider.Result.UNKNOWN, null, null));
                return interrupted;
              });
      if (order != null) report(run, order, Result.REVIEW_REQUIRED, UNKNOWN_OUTCOME);
    }
    for (long id : orders.outdated(TreasuryAccess.today(), run.version.version())) {
      var order = giveUp(run, id, "AUTHORIZATION_EXPIRED");
      if (order != null) report(run, order, Result.FAILED, "AUTHORIZATION_EXPIRED");
    }
  }

  void send(TreasuryRun run, Connection stp) {
    var candidates = dispatch.candidates(run, TreasuryChannel.STP);
    run.batchesDiscovered += candidates.size();
    for (var batch : candidates) {
      try {
        commit(
            run,
            () -> {
              begin(batches.get(batch.id(), true));
              return null;
            });
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        // One batch must not stop the others.
        dispatch.refused(run, batch, e, true);
      }
    }
    int left = stp.profile().settings().ordersPerRun();
    for (long batch : orders.batchesToSend()) {
      if (left <= 0) return;
      var ids = orders.toSend(batch, left);
      left -= ids.size();
      if (!send(run, stp, batch, ids)) return;
    }
  }

  /** Everything is checked before the first order leaves, and again before each one. */
  private void begin(TreasuryBatch batch) {
    if (batch.processingStatus() == TreasuryProcessingStatus.TRANSMITTING) return;
    requireSigned(batch);
    if (batch.processingStatus() == TreasuryProcessingStatus.DRAFT)
      batch =
          batches.advance(
              batch.id(),
              batch.version(),
              TreasuryProcessingStatus.READY_FOR_TRANSMISSION,
              null,
              null);
    batch =
        batches.advance(
            batch.id(), batch.version(), TreasuryProcessingStatus.TRANSMITTING, null, null);
    for (var transaction : batches.transactions(batch.id()))
      orders.create(
          batch.id(), transaction.id(), references.next(Scope.STP_ORDER, TreasuryAccess.today()));
  }

  /** Signatures count for exactly this content, day and configuration, and within the limits. */
  private void requireSigned(TreasuryBatch batch) {
    if (batch.authorizationStatus() != TreasuryAuthorizationStatus.AUTHORIZED
        || jdbc.queryForList(
                "SELECT id FROM m_treasury_authorization WHERE batch_id = ? AND status ="
                    + " 'AUTHORIZED' AND content_hash = ?",
                Long.class,
                batch.id(),
                batch.contentHash())
            .isEmpty()
        || limits.recorded(batch.id()).isEmpty())
      throw refused("not.authorized", "The batch does not have all its signatures.");
    batches.requireCurrent(batch);
  }

  /**
   * @return whether STP can be reached
   */
  private boolean send(TreasuryRun run, Connection stp, long batchId, List<Long> ids) {
    int sent = 0;
    int refusals = 0;
    String unknown = null;
    String failed = null;
    String waiting = null;
    boolean reachable = true;
    for (long id : ids) {
      var step = new String[1];
      switch (send(run, stp, id, step)) {
        case SENT -> sent++;
        case REFUSED -> {
          sent++;
          refusals++;
        }
        case UNKNOWN -> unknown = UNKNOWN_OUTCOME;
        case GIVEN_UP -> failed = step[0];
        case POSTPONED -> waiting = step[0];
        case UNREACHABLE -> {
          waiting = UNREACHABLE;
          reachable = false;
        }
        case GONE -> {}
      }
      if (!reachable) break;
    }
    run.transactionsProcessed += sent;
    run.itemsRejected += refusals;
    var result =
        unknown != null
            ? Result.REVIEW_REQUIRED
            : failed != null
                ? Result.FAILED
                : waiting != null ? Result.RETRY_SCHEDULED : Result.SUCCEEDED;
    if (result == Result.SUCCEEDED) run.batchesProcessed++;
    runs.report(
        run,
        Stage.OUTBOUND,
        result,
        new Subject(service(batchId), batchId, null),
        sent,
        unknown != null ? unknown : failed != null ? failed : waiting);
    return reachable;
  }

  private Step send(TreasuryRun run, Connection stp, long id, String[] code) {
    StpProvider.Order order;
    try {
      order = commit(run, () -> claim(stp, id));
    } catch (TreasuryRuns.Displaced e) {
      throw e;
    } catch (AbstractPlatformDomainRuleException | PlatformApiDataValidationException e) {
      // The signatures, the account or its funds do not allow it, and nothing was sent.
      code[0] = TreasuryRuns.code(e);
      giveUp(run, id, code[0]);
      return Step.GIVEN_UP;
    } catch (RuntimeException e) {
      code[0] = TreasuryRuns.code(e);
      if (e instanceof StpException refusal && refusal.error() == StpError.ORDER_NOT_ACCEPTED) {
        giveUp(run, id, code[0]);
        return Step.GIVEN_UP;
      }
      return postpone(run, id, code[0], true);
    }
    if (order == null) return Step.GONE;

    Submission submission;
    try {
      submission = stp.provider().submit(stp.profile(), order);
    } catch (RuntimeException e) {
      log.warn(
          "Treasury run {}: STP order {} has an unknown outcome: {}",
          run.id,
          order.trackingReference(),
          e.getClass().getName());
      submission = null;
    }
    var said =
        submission == null ? new Submission(StpProvider.Result.UNKNOWN, null, null) : submission;
    if (said.result() == StpProvider.Result.NOT_SENT) {
      code[0] = UNREACHABLE;
      return postpone(run, id, UNREACHABLE, false) == Step.GIVEN_UP
          ? Step.GIVEN_UP
          : Step.UNREACHABLE;
    }
    commit(
        run,
        () -> {
          finish(orders.lock(id), said);
          return null;
        });
    return switch (said.result()) {
      case TAKEN -> Step.SENT;
      case REFUSED -> Step.REFUSED;
      default -> Step.UNKNOWN;
    };
  }

  /**
   * Reserves the funds of a customer who pays and claims the order.
   *
   * @return what to send, or null when it is no longer waiting
   */
  private StpProvider.Order claim(Connection stp, long id) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    var order = orders.lock(id);
    if (order.status() != OrderStatus.PENDING) return null;
    requireSigned(batches.get(order.batchId(), true));
    var instruction = order.toProvider();
    stp.provider().check(instruction);
    Long hold = order.holdId();
    if (order.savingsId() != null && hold == null) {
      hold =
          funds.hold(
              order.savingsId(),
              order.clientId(),
              order.currencyCode(),
              order.amount(),
              order.trackingReference());
      audit.record(entry(order, Type.FUNDS_HELD, hold));
    }
    orders.claim(order, hold);
    return instruction;
  }

  /** Records the outcome of a call together with the line of the batch. */
  private void finish(StpOrders.Row order, Submission said) {
    if (order.status() != OrderStatus.SUBMITTING)
      throw new TreasuryErrors.Conflict("The order is no longer being sent.");
    String reference = StpData.text(said.providerReference(), 100);
    String status = StpData.text(said.providerStatus(), 100);
    if (said.result() == StpProvider.Result.UNKNOWN) {
      orders.move(order, OrderStatus.UNKNOWN, reference, status, UNKNOWN_OUTCOME);
      line(order, TreasuryProcessingStatus.UNCERTAIN, reference, "STP may or may not have it.");
      return;
    }
    orders.move(order, OrderStatus.SUBMITTED, reference, status, null);
    line(order, TreasuryProcessingStatus.TRANSMITTED, reference, null);
    if (said.result() == StpProvider.Result.REFUSED)
      batches.recordItemResult(
          order.batchId(),
          order.transactionId(),
          new ItemResult(
              TreasuryProcessingStatus.REJECTED,
              reference,
              StpTransactionStatusService.code(status),
              "STP refused the order."));
  }

  private void line(
      StpOrders.Row order, TreasuryProcessingStatus next, String reference, String reason) {
    batches.recordOrder(
        order.batchId(), order.transactionId(), new ItemResult(next, reference, null, reason));
  }

  private Step postpone(TreasuryRun run, long id, String code, boolean counts) {
    boolean again =
        commit(
            run,
            () -> {
              var order = orders.lock(id);
              int attempts = order.attempts() + (counts ? 1 : 0);
              if (attempts >= settings.maximumAttempts()) return false;
              Duration delay = settings.delayAfter(Math.max(attempts, 1));
              orders.postpone(order, delay, code, counts);
              return true;
            });
    if (again) return Step.POSTPONED;
    giveUp(run, id, code);
    return Step.GIVEN_UP;
  }

  /**
   * An order that certainly was not sent ends here. Its movement can be corrected and signed again.
   *
   * @return null when it was sent, or given up, before
   */
  private StpOrders.Row giveUp(TreasuryRun run, long id, String code) {
    return commit(
        run,
        () -> {
          var order = orders.lock(id);
          // SUBMITTING only when the call itself reported that nothing left.
          if (order.status() != OrderStatus.PENDING && order.status() != OrderStatus.SUBMITTING)
            return null;
          orders.move(order, OrderStatus.NOT_SENT, null, null, code);
          line(
              order,
              TreasuryProcessingStatus.FAILED,
              null,
              "The order was not sent: " + code + ".");
          return order;
        });
  }

  /** Settles an unknown outcome with what STP confirmed to a person. */
  void settle(long orderId, boolean stpHasIt, String reason) {
    var order = orders.lock(orderId);
    if (order.status() != OrderStatus.UNKNOWN || order.line() != TreasuryProcessingStatus.UNCERTAIN)
      throw new TreasuryErrors.Conflict("The outcome of this order is already known.");
    orders.move(order, stpHasIt ? OrderStatus.SUBMITTED : OrderStatus.NOT_SENT, null, null, null);
    line(
        order,
        stpHasIt ? TreasuryProcessingStatus.TRANSMITTED : TreasuryProcessingStatus.FAILED,
        null,
        reason);
  }

  /** Asks about orders without a final answer. What STP says is kept first and applied later. */
  void ask(TreasuryRun run, Connection stp) {
    var profile = stp.profile().settings();
    var before = run.job == Job.STP_STATUS ? steps.now() : steps.now().minus(profile.statusAfter());
    int answers = 0;
    int failures = 0;
    boolean incomplete = false;
    for (var order : orders.toAsk(before, profile.ordersPerRun())) {
      StpProvider.Answer answer = null;
      try {
        answer = stp.provider().status(stp.profile(), order.toProvider());
      } catch (RuntimeException e) {
        log.warn(
            "Treasury run {}: STP gave no status of order {}: {}",
            run.id,
            order.trackingReference(),
            e.getClass().getName());
      }
      var said = answer;
      // It is noted in any case, so that one order cannot keep the others waiting for ever.
      boolean kept =
          commit(
              run,
              () -> {
                orders.checked(order.id());
                return said != null && keep(stp, order, said);
              });
      if (kept) {
        answers++;
        failures = 0;
      } else {
        incomplete = true;
        if (++failures == GIVE_UP_AFTER) break;
      }
    }
    if (answers > 0 || incomplete)
      runs.report(
          run,
          Stage.INBOUND,
          incomplete ? Result.RETRY_SCHEDULED : Result.SUCCEEDED,
          Subject.NONE,
          answers,
          incomplete ? NO_ANSWER : null);
  }

  private boolean keep(Connection stp, StpOrders.Row order, StpProvider.Answer answer) {
    if (!StpNotificationHandler.isReadable(answer)) return false;
    events.store(
        Source.QUERY,
        new StpProvider.Event(
            StpProvider.Kind.ORDER_STATUS,
            StpEvents.queryKey(order.id(), answer),
            order.trackingReference(),
            answer,
            null,
            null,
            null),
        stp.provider().contract(),
        null,
        access.actor());
    return true;
  }

  /** Ends the holds of payments that certainly do not take place. */
  void releaseFunds(TreasuryRun run) {
    String problem = null;
    for (long id : orders.toRelease()) {
      try {
        commit(
            run,
            () -> {
              var order = orders.lock(id);
              funds.release(order.savingsId(), order.holdId());
              orders.released(id);
              audit.record(entry(order, Type.FUNDS_RELEASED, order.holdId()));
              return null;
            });
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        problem = TreasuryRuns.code(e);
        log.warn("Treasury run {}: the funds of STP order {} stay held: {}", run.id, id, problem);
      }
    }
    if (problem != null)
      runs.report(run, Stage.RESPONSES, Result.RETRY_SCHEDULED, Subject.NONE, 0, HOLD_NOT_RELEASED);
  }

  private <T> T commit(TreasuryRun run, Supplier<T> work) {
    return steps.commit(
        () -> {
          runs.beat(run);
          return work.get();
        });
  }

  private void report(TreasuryRun run, StpOrders.Row order, Result result, String code) {
    runs.report(
        run,
        Stage.OUTBOUND,
        result,
        new Subject(service(order.batchId()), order.batchId(), null),
        1,
        code);
  }

  private String service(long batchId) {
    return jdbc.queryForObject(
        "SELECT service_code FROM m_treasury_batch WHERE id = ?", String.class, batchId);
  }

  private static Entry entry(StpOrders.Row order, Type type, long holdId) {
    return Entry.builder()
        .type(type)
        .resource(Resource.TRANSACTION)
        .resourceId(order.transactionId())
        .reference(order.movementReference())
        .officeId(order.officeId())
        .details(Map.of("trackingReference", order.trackingReference(), "holdId", holdId))
        .build();
  }
}
