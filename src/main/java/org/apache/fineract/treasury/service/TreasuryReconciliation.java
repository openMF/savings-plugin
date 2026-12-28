/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryMatching.Decision;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.stereotype.Component;

/**
 * Compares the entries of bank statements with the movements, one entry per commit. A match only
 * says that both are the same operation. What it settles, and how that is booked, is decided by
 * {@link TreasurySettlement}.
 */
@Component
@RequiredArgsConstructor
class TreasuryReconciliation {
  static final String REVIEW = "STATEMENTS_NEED_REVIEW";
  static final String PERMISSION_MISSING = "PERMISSION_MISSING";

  /** Failures in a row after which the rest waits for the next run. */
  static final int GIVE_UP_AFTER = 3;

  /** Entries of one file taken per commit. */
  private static final int PAGE = 200;

  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryStatements statements;
  private final JdbcTreasuryTransactionStore movements;
  private final TreasuryAuditTrail audit;

  /** What a decision is based on, for the history of the entry. */
  record Grounds(Long runId, String reason, List<Finding> findings) {}

  void reconcile(TreasuryRun run) {
    take(run);
    match(run);
  }

  /** Collects the entries of statements that arrived, including those of earlier versions. */
  private void take(TreasuryRun run) {
    int left = settings.answersPerRun();
    for (long file : statements.filesToTake()) {
      if (left <= 0) return;
      int taken = 0;
      String problem = null;
      try {
        while (taken < left) {
          int limit = Math.min(PAGE, left - taken);
          int count = commit(run, () -> statements.take(file, limit));
          if (count == 0) break;
          taken += count;
        }
      } catch (TreasuryRuns.Displaced e) {
        throw e;
      } catch (RuntimeException e) {
        // The next run continues with the entry that failed.
        problem = TreasuryRuns.code(e);
      }
      left -= taken;
      if (problem != null)
        runs.report(
            run,
            Stage.RECONCILIATION,
            Result.RETRY_SCHEDULED,
            new Subject(null, null, file),
            0,
            problem);
    }
  }

  private void match(TreasuryRun run) {
    var due = statements.due(settings.answersPerRun());
    if (due.isEmpty()) return;
    if (!access.can(TreasuryAccess.RECONCILE_TRANSACTION)) {
      runs.report(
          run, Stage.RECONCILIATION, Result.RETRY_SCHEDULED, Subject.NONE, 0, PERMISSION_MISSING);
      return;
    }
    var tally = new Tally();
    // Certain matches come first, so that the order of the lines in a file decides nothing: a
    // wrong entry cannot spoil the right one that follows it.
    var rest = new ArrayList<Long>();
    for (long id : due) if (!decide(run, id, true, tally)) rest.add(id);
    for (long id : rest) decide(run, id, false, tally);
    runs.report(
        run,
        Stage.RECONCILIATION,
        tally.problem != null
            ? Result.RETRY_SCHEDULED
            : tally.doubtful > 0 ? Result.REVIEW_REQUIRED : Result.SUCCEEDED,
        Subject.NONE,
        tally.matched,
        tally.problem != null ? tally.problem : tally.doubtful > 0 ? REVIEW : null);
  }

  private static final class Tally {
    int matched;
    int doubtful;
    int failures;
    String problem;
  }

  /**
   * @param certain whether to leave everything that is no certain match for later
   * @return whether the entry is done in this run
   */
  private boolean decide(TreasuryRun run, long id, boolean certain, Tally tally) {
    if (tally.failures >= GIVE_UP_AFTER) return true;
    try {
      var status = commit(run, () -> decide(run, id, certain));
      tally.failures = 0;
      if (status == null) return false;
      switch (status) {
        case MATCHED -> tally.matched++;
        case UNMATCHED, SUGGESTED, DISCREPANCY -> tally.doubtful++;
        default -> {}
      }
    } catch (TreasuryRuns.Displaced e) {
      throw e;
    } catch (RuntimeException e) {
      // The entry stays as it was, and the next run takes it again.
      tally.problem = TreasuryRuns.code(e);
      tally.failures++;
    }
    return true;
  }

  private RecordStatus decide(TreasuryRun run, long id, boolean certain) {
    var entry = statements.lock(id);
    if (!isOpen(entry)) return entry.status();
    var earlier = statements.earlier(entry).orElse(null);
    var decision =
        earlier != null
            ? TreasuryMatching.repetition(entry, earlier)
            : TreasuryMatching.decide(entry, statements.referenced(entry), run.configuration());
    if (certain
        && decision.status() != RecordStatus.MATCHED
        && decision.status() != RecordStatus.DUPLICATE) return null;
    apply(entry, decision, earlier == null ? null : earlier.id(), grounds(run, decision));
    return decision.status();
  }

  private static boolean isOpen(StatementRecord entry) {
    return switch (entry.status()) {
      case RECEIVED, UNMATCHED, SUGGESTED -> true;
      case DISCREPANCY, MATCHED, DUPLICATE, EXPLAINED -> false;
    };
  }

  private static Grounds grounds(TreasuryRun run, Decision decision) {
    return new Grounds(
        run.id, null, decision.reason() == null ? List.of() : List.of(decision.reason()));
  }

  /** Records a decision about a locked entry, and what follows for its movement. */
  void apply(StatementRecord entry, Decision decision, Long earlierId, Grounds grounds) {
    var movement =
        decision.movement() == null
            ? null
            : movements.recorded(decision.movement().movement().id());
    statements.decide(
        entry,
        decision.status(),
        decision.reason(),
        movement == null ? null : movement.id(),
        earlierId,
        grounds.runId());
    audit.record(event(entry, decision.status(), movement, grounds).build());
    if (movement == null) return;
    String reason =
        "Statement record "
            + entry.id()
            + ": "
            + (decision.reason() == null ? decision.status() : decision.reason())
            + "."
            + (grounds.reason() == null ? "" : " " + grounds.reason());
    switch (decision.status()) {
      case MATCHED, SUGGESTED -> propose(movement, decision.status(), reason);
      case DISCREPANCY -> dispute(entry, movement, reason);
      default -> {}
    }
  }

  private void propose(TreasuryTransaction movement, RecordStatus status, String reason) {
    var current = movement.reconciliationStatus();
    if (current == TreasuryReconciliationStatus.PENDING
        // Only a person can match a movement in this state, which decides the discrepancy too.
        || (current == TreasuryReconciliationStatus.DISCREPANCY && status == RecordStatus.MATCHED))
      move(movement, TreasuryReconciliationStatus.SUGGESTED, reason);
  }

  /**
   * An entry that contradicts a movement never undoes a match that was confirmed. While it is open,
   * however, the movement is not settled.
   */
  private void dispute(StatementRecord entry, TreasuryTransaction movement, String reason) {
    var current = movement.reconciliationStatus();
    if (current == TreasuryReconciliationStatus.DISCREPANCY
        || current == TreasuryReconciliationStatus.RECONCILED
        || statements.concerns(movement.id(), entry.id(), RecordStatus.MATCHED)) return;
    move(movement, TreasuryReconciliationStatus.DISCREPANCY, reason);
  }

  /** Leaves a movement as if an entry had never been proposed for it, unless another one is. */
  void withdraw(StatementRecord entry, TreasuryTransaction movement, String reason) {
    if (movement.reconciliationStatus() == TreasuryReconciliationStatus.SUGGESTED
        && !statements.concerns(
            movement.id(), entry.id(), RecordStatus.MATCHED, RecordStatus.SUGGESTED))
      move(movement, TreasuryReconciliationStatus.PENDING, reason);
  }

  private void move(
      TreasuryTransaction movement, TreasuryReconciliationStatus next, String reason) {
    movements.reconcile(movement.id(), movement.version(), next, shortened(reason));
  }

  /** A person's reason has up to 1000 characters, and the history of the entry has all of them. */
  private static String shortened(String reason) {
    return reason.length() <= 1000 ? reason : reason.substring(0, 1000);
  }

  /** Accounts, customers and amounts are in the entry itself, not in its history. */
  Entry.EntryBuilder event(
      StatementRecord entry, RecordStatus next, TreasuryTransaction movement, Grounds grounds) {
    Map<String, Object> details = new HashMap<>();
    details.put("source", entry.source());
    if (entry.fileId() != null) details.put("fileId", entry.fileId());
    if (entry.line() != null) details.put("line", entry.line());
    if (entry.stpEventId() != null) details.put("stpEventId", entry.stpEventId());
    if (movement != null) details.put("movement", movement.internalReference());
    if (grounds.runId() != null) details.put("runId", grounds.runId());
    if (!grounds.findings().isEmpty()) details.put("findings", grounds.findings());
    return Entry.builder()
        .type(Type.STATEMENT_DECIDED)
        .resource(Resource.STATEMENT_RECORD)
        .resourceId(entry.id())
        .reference(entry.source() + "-" + entry.id())
        .officeId(movement == null ? null : movement.officeId())
        .dimension(Dimension.RECONCILIATION)
        .from(entry.status())
        .to(next)
        .reason(grounds.reason())
        .details(details);
  }

  private <T> T commit(TreasuryRun run, Supplier<T> work) {
    return steps.commit(
        () -> {
          runs.beat(run);
          return work.get();
        });
  }
}
