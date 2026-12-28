/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.TreasuryMatching.Decision;
import org.apache.fineract.treasury.service.TreasuryReconciliation.Grounds;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordResolution;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decisions of a person about what the runs could not match, always with a reason.
 *
 * <p>Nobody can confirm a match that the evidence contradicts: another amount, currency, direction,
 * account or group of money. Neither does a confirmation settle anything. That takes the approved
 * accounting rule, in the next run.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class TreasuryReconciliationService {
  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryStatements statements;
  private final TreasuryReconciliation reconciliation;
  private final TreasurySettlement settlements;
  private final JdbcTreasuryTransactionStore movements;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /**
   * Confirms that an open entry belongs to a movement, also when somebody rejected the pair before.
   */
  public void confirm(long recordId, long expectedVersion, long transactionId, String reason) {
    authorize(reason);
    var configuration = configurations.requireEnabled().configuration();
    var entry = lock(recordId, expectedVersion);
    requireOpen(entry);
    var candidate = statements.candidate(entry, transactionId);
    requireIndependent(candidate.movement());
    var findings = TreasuryMatching.compare(entry, candidate, configuration);
    if (!TreasuryMatching.isConfirmable(findings))
      throw refused(
          "match.contradicted", "The entry cannot belong to this movement: " + findings + ".");
    reconciliation.apply(
        entry,
        new Decision(RecordStatus.MATCHED, null, candidate),
        entry.earlierRecordId(),
        new Grounds(null, reason, findings));
  }

  /**
   * States that an entry does not belong to a movement. No run proposes the pair again, and the
   * next one looks at the entry once more. A match can be undone until the movement is settled.
   */
  public void reject(long recordId, long expectedVersion, long transactionId, String reason) {
    authorize(reason);
    var entry = lock(recordId, expectedVersion);
    if (entry.status() != RecordStatus.MATCHED) requireOpen(entry);
    var movement = movements.recorded(transactionId);
    if (entry.status() == RecordStatus.MATCHED) {
      if (entry.transactionId() != transactionId)
        throw refused("match.not.found", "The entry is matched with another movement.");
      requireNotClosed(movement);
    }
    requireIndependent(movement);
    if (!statements.candidate(entry, transactionId).rejected())
      statements.refuse(entry, transactionId);
    reopen(entry, reason);
  }

  /** Marks an entry as contradicting what treasury knows, for whatever the runs cannot see. */
  public void dispute(long recordId, long expectedVersion, Finding code, String reason) {
    authorize(reason);
    TreasuryInput.required("code", code);
    var entry = lock(recordId, expectedVersion);
    requireOpen(entry);
    var movement =
        entry.transactionId() == null ? null : statements.candidate(entry, entry.transactionId());
    if (movement != null) requireIndependent(movement.movement());
    reconciliation.apply(
        entry,
        new Decision(RecordStatus.DISCREPANCY, code, movement),
        entry.earlierRecordId(),
        new Grounds(null, reason, List.of(code)));
  }

  /** Ends the work on an open entry without a match, or starts it again. */
  public void resolve(
      long recordId, long expectedVersion, RecordResolution resolution, String reason) {
    authorize(reason);
    TreasuryInput.required("resolution", resolution);
    var entry = lock(recordId, expectedVersion);
    if (resolution == RecordResolution.REEVALUATE) {
      if (entry.status() != RecordStatus.EXPLAINED) requireOpen(entry);
      if (entry.transactionId() != null)
        requireIndependent(movements.recorded(entry.transactionId()));
      reopen(entry, reason);
      return;
    }
    requireOpen(entry);
    var movement = entry.transactionId() == null ? null : movements.recorded(entry.transactionId());
    if (movement != null) requireIndependent(movement);
    statements.decide(
        entry,
        RecordStatus.EXPLAINED,
        entry.reasonCode(),
        entry.transactionId(),
        entry.earlierRecordId(),
        null);
    audit.record(
        reconciliation
            .event(entry, RecordStatus.EXPLAINED, movement, new Grounds(null, reason, List.of()))
            .build());
    if (movement != null) reconciliation.withdraw(entry, movement, reason);
  }

  /** Marks a movement that needs somebody's attention, such as one the bank never booked. */
  public void disputeMovement(long id, long expectedVersion, String reason) {
    authorize(reason);
    requireIndependent(movements.recorded(id));
    movements.reconcile(id, expectedVersion, TreasuryReconciliationStatus.DISCREPANCY, reason);
  }

  /**
   * Ends the discrepancy of a movement once its cause is explained. The runs then match and settle
   * it like any other.
   */
  public void resolveMovement(long id, long expectedVersion, String reason) {
    authorize(reason);
    var movement = movements.recorded(id);
    requireIndependent(movement);
    if (movement.reconciliationStatus() != TreasuryReconciliationStatus.DISCREPANCY)
      throw refused("discrepancy.not.open", "The movement has no open discrepancy.");
    if (statements.concerns(id, 0, RecordStatus.DISCREPANCY))
      throw refused(
          "records.open", "First decide about the statement entries that contradict the movement.");
    movements.reconcile(id, expectedVersion, TreasuryReconciliationStatus.SUGGESTED, reason);
  }

  private void authorize(String reason) {
    access.authorizeInstitution(TreasuryAccess.RECONCILE_TRANSACTION);
    configurations.requireEnabled();
    TreasuryInput.reason(reason);
  }

  private StatementRecord lock(long id, long expectedVersion) {
    var entry = statements.lock(id);
    TreasuryJdbc.requireVersion(entry.version(), expectedVersion);
    return entry;
  }

  private static void requireOpen(StatementRecord entry) {
    switch (entry.status()) {
      case UNMATCHED, SUGGESTED, DISCREPANCY -> {}
      case RECEIVED ->
          throw refused("record.not.evaluated", "The next run of the agent looks at it first.");
      case MATCHED, DUPLICATE, EXPLAINED ->
          throw refused("record.closed", "The entry was decided already: " + entry.status() + ".");
    }
  }

  private void requireNotClosed(TreasuryTransaction movement) {
    if (movement.reconciliationStatus() == TreasuryReconciliationStatus.RECONCILED
        || settlements.find(movement.id()) != null)
      throw refused("match.settled", "The movement was settled with this match.");
  }

  private void reopen(StatementRecord entry, String reason) {
    var movement = entry.transactionId() == null ? null : movements.recorded(entry.transactionId());
    statements.reopen(entry);
    audit.record(
        reconciliation
            .event(entry, RecordStatus.RECEIVED, movement, new Grounds(null, reason, List.of()))
            .build());
    if (movement != null) reconciliation.withdraw(entry, movement, reason);
  }

  /**
   * Whoever recorded or classified a movement, or prepared or submitted its batch, cannot also be
   * the one who says that the bank confirms it.
   */
  private void requireIndependent(TreasuryTransaction movement) {
    long actor = access.actor();
    var batch =
        jdbc.queryForList(
            "SELECT batch_id FROM m_treasury_batch_item WHERE active_transaction_id = ?",
            Long.class,
            movement.id());
    boolean involved =
        !jdbc.queryForList(
                    "SELECT id FROM m_treasury_audit_event WHERE resource_type = 'TRANSACTION' AND"
                        + " resource_id = ? AND event_type IN ('TRANSACTION_RECORDED',"
                        + " 'TRANSACTION_CLASSIFIED') AND actor_id = ? LIMIT 1",
                    Long.class,
                    movement.id(),
                    actor)
                .isEmpty()
            || !batches.preparedBy(actor, batch).isEmpty()
            || !batch.isEmpty()
                && !jdbc.queryForList(
                        "SELECT id FROM m_treasury_authorization WHERE batch_id = ? AND maker_id ="
                            + " ?",
                        Long.class,
                        batch.getFirst(),
                        actor)
                    .isEmpty();
    if (!involved) return;
    audit.recordBlockedAttempt(
        JdbcTreasuryTransactionStore.entry(movement, Type.ATTEMPT_BLOCKED)
            .reason("A user who took part in the movement tried to reconcile it.")
            .build());
    throw refused(
        "self.approval", "The movement must be reconciled by a user who took no part in it.");
  }
}
