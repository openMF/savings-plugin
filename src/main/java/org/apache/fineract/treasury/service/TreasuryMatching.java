/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Weight;

/**
 * Which movement an entry of a statement belongs to. The same entry and the same movements always
 * give the same answer. Without a common reference there is none: equal amounts on equal days are a
 * coincidence until a person says otherwise.
 */
final class TreasuryMatching {
  private TreasuryMatching() {}

  /**
   * A movement next to an entry.
   *
   * @param due day on which it was to be paid, which for a payment is that of its batch
   * @param ours whether the entry states our reference of it
   * @param theirs whether the entry states the bank's reference of it
   * @param outdated whether the entry names an order of it that was given up or rejected
   * @param matched whether an entry of the same kind of statement confirms it already
   */
  record Candidate(
      TreasuryTransaction movement,
      LocalDate due,
      boolean ours,
      boolean theirs,
      boolean outdated,
      boolean matched,
      boolean rejected) {
    boolean isReferenced() {
      return ours || theirs;
    }
  }

  /**
   * @param movement what the entry belongs to or contradicts, or null when that is not one movement
   */
  record Decision(RecordStatus status, Finding reason, Candidate movement) {}

  static boolean isComplete(StatementRecord entry) {
    return entry.accountReference() != null
        && entry.direction() != null
        && entry.currencyCode() != null
        && entry.amount() != null
        && entry.operationDate() != null;
  }

  static Decision decide(
      StatementRecord entry, List<Candidate> all, TreasuryConfiguration configuration) {
    if (!isComplete(entry))
      return new Decision(RecordStatus.UNMATCHED, Finding.EVIDENCE_INCOMPLETE, null);
    if (entry.internalReference() == null && entry.externalReference() == null)
      return new Decision(RecordStatus.UNMATCHED, Finding.REFERENCE_MISSING, null);
    var candidates = all.stream().filter(c -> c.isReferenced() && !c.rejected()).toList();
    if (candidates.isEmpty())
      return new Decision(RecordStatus.UNMATCHED, Finding.MOVEMENT_NOT_FOUND, null);
    var agreeing =
        candidates.stream()
            .filter(c -> !weighs(compare(entry, c, configuration), Weight.CONTRADICTION))
            .toList();
    if (agreeing.size() > 1)
      return new Decision(RecordStatus.SUGGESTED, Finding.MULTIPLE_CANDIDATES, null);
    if (agreeing.isEmpty()) {
      if (candidates.size() > 1)
        return new Decision(RecordStatus.DISCREPANCY, Finding.NO_CANDIDATE_AGREES, null);
      var only = candidates.getFirst();
      return new Decision(
          RecordStatus.DISCREPANCY, compare(entry, only, configuration).getFirst(), only);
    }
    var match = agreeing.getFirst();
    var findings = compare(entry, match, configuration);
    return findings.isEmpty()
        ? new Decision(RecordStatus.MATCHED, null, match)
        : new Decision(RecordStatus.SUGGESTED, findings.getFirst(), match);
  }

  static boolean isConfirmable(List<Finding> findings) {
    return !weighs(findings, Weight.CONTRADICTION) && !weighs(findings, Weight.OBSTACLE);
  }

  private static boolean weighs(List<Finding> findings, Weight weight) {
    return findings.stream().anyMatch(finding -> finding.weight() == weight);
  }

  /** Everything that speaks against a pair, the most serious first. */
  static List<Finding> compare(
      StatementRecord entry, Candidate candidate, TreasuryConfiguration tenant) {
    if (!isComplete(entry)) return List.of(Finding.EVIDENCE_INCOMPLETE);
    Set<Finding> found = EnumSet.noneOf(Finding.class);
    var movement = candidate.movement();
    if (!entry.isApplied()) found.add(Finding.ENTRY_NOT_APPLIED);
    if (movement.channel() != entry.channel()) found.add(Finding.CHANNEL_MISMATCH);
    if (movement.direction() != entry.direction()) found.add(Finding.DIRECTION_MISMATCH);
    account(entry, movement, tenant, found);
    if (!movement.currencyCode().equals(entry.currencyCode())) found.add(Finding.CURRENCY_MISMATCH);
    int amount = entry.amount().compareTo(movement.amount());
    if (amount != 0) found.add(amount < 0 ? Finding.AMOUNT_PARTIAL : Finding.AMOUNT_MISMATCH);
    if (candidate.matched()) found.add(Finding.MOVEMENT_ALREADY_MATCHED);
    if (candidate.outdated()) found.add(Finding.MOVEMENT_NOT_PAID);
    progress(movement, found);
    date(entry, candidate, tenant, found);
    reference(entry, candidate, found);
    if (movement.reconciliationStatus() == TreasuryReconciliationStatus.DISCREPANCY)
      found.add(Finding.MOVEMENT_IN_DISCREPANCY);
    return new ArrayList<>(found);
  }

  /** The institution's own account has to be the same, and has to hold this group of money. */
  private static void account(
      StatementRecord entry,
      TreasuryTransaction movement,
      TreasuryConfiguration tenant,
      Set<Finding> found) {
    var account = tenant.account(entry.accountReference());
    if (account == null) {
      found.add(Finding.ACCOUNT_UNKNOWN);
      return;
    }
    if (!entry.currencyCode().equals(account.currencyCode())) found.add(Finding.CURRENCY_MISMATCH);
    if (movement.classification() == TreasuryClassification.UNCLASSIFIED)
      found.add(Finding.CLASSIFICATION_REQUIRED);
    else if (account.classifications() == null
        || !account.classifications().contains(movement.classification()))
      found.add(Finding.FUNDS_GROUP_MISMATCH);
    String own =
        movement.direction() == TreasuryDirection.OUTGOING
            ? movement.sourceAccountReference()
            : movement.destinationAccountReference();
    if (own != null && tenant.account(own) != null) {
      if (!own.equals(entry.accountReference())) found.add(Finding.ACCOUNT_MISMATCH);
    } else if (movement.channel() != TreasuryChannel.STP) {
      // A deposit through STP names the customer's account. STP itself reported it, and the group
      // of money says which account of the institution received it.
      found.add(Finding.ACCOUNT_NOT_RECORDED);
    }
  }

  private static void progress(TreasuryTransaction movement, Set<Finding> found) {
    boolean external = movement.executionMode() == TreasuryExecutionMode.EXTERNAL;
    switch (movement.processingStatus()) {
      case ACCEPTED, SETTLED -> {}
      case TRANSMITTING, TRANSMITTED, ACKNOWLEDGED, UNCERTAIN ->
          found.add(Finding.MOVEMENT_NOT_ANSWERED);
      // Nobody else reports what was executed elsewhere, so the statement is the bank's answer.
      case DRAFT -> {
        if (!external) found.add(Finding.MOVEMENT_NOT_PAID);
      }
      case READY_FOR_TRANSMISSION, REJECTED, FAILED, CANCELLED ->
          found.add(Finding.MOVEMENT_NOT_PAID);
    }
  }

  private static void date(
      StatementRecord entry,
      Candidate candidate,
      TreasuryConfiguration tenant,
      Set<Finding> found) {
    var day = entry.operationDate();
    if (day.isBefore(candidate.due()))
      // A deposit can be recorded days after the bank received it. A payment cannot.
      found.add(
          candidate.movement().direction() == TreasuryDirection.OUTGOING
              ? Finding.DATE_BEFORE_MOVEMENT
              : Finding.DATE_DIFFERS);
    else if (day.isAfter(candidate.due().plusDays(tenant.reconciliation().maximumDaysLater())))
      found.add(Finding.DATE_DIFFERS);
  }

  private static void reference(StatementRecord entry, Candidate candidate, Set<Finding> found) {
    if (!candidate.isReferenced()) {
      // Whatever the entry does name is something else.
      found.add(
          entry.internalReference() == null && entry.externalReference() == null
              ? Finding.REFERENCE_MISSING
              : Finding.REFERENCE_DIFFERS);
      return;
    }
    boolean oursDiffers = entry.internalReference() != null && !candidate.ours();
    boolean theirsDiffers =
        entry.externalReference() != null
            && candidate.movement().externalReference() != null
            && !candidate.theirs();
    if (oursDiffers || theirsDiffers) found.add(Finding.REFERENCE_DIFFERS);
  }

  /**
   * An entry of the same kind of statement that came before.
   *
   * @param same whether it says the same, and not only has the same number
   */
  record Earlier(long id, Long fileId, boolean same) {}

  /** What an entry is when an earlier one has its number or its content. */
  static Decision repetition(StatementRecord entry, Earlier earlier) {
    if (entry.entryReference() != null)
      return earlier.same()
          ? new Decision(RecordStatus.DUPLICATE, Finding.ENTRY_REPEATED, null)
          : new Decision(RecordStatus.DISCREPANCY, Finding.ENTRY_CONTRADICTED, null);
    // Without a number, a reference in two files is one operation that was reported twice. Within
    // one file, or without a reference, the bank may well have booked it twice.
    boolean referenced = entry.internalReference() != null || entry.externalReference() != null;
    boolean otherFile = entry.fileId() != null && !entry.fileId().equals(earlier.fileId());
    return referenced && otherFile
        ? new Decision(RecordStatus.DUPLICATE, Finding.ENTRY_REPEATED, null)
        : new Decision(RecordStatus.DISCREPANCY, Finding.POSSIBLE_DUPLICATE, null);
  }
}
