/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;

/** Entries of bank statements, the movements they belong to, and what is still in the way. */
public final class TreasuryReconciliationData {
  private TreasuryReconciliationData() {}

  /** Kinds of statement. Each can confirm a movement once. */
  public enum StatementSource {
    SYM,
    MT942,
    CEP,
    STP
  }

  public enum RecordStatus {
    /** Kept as evidence; the next run looks at it. */
    RECEIVED,
    /** Belongs to no movement that treasury knows. */
    UNMATCHED,
    /** Probably belongs to a movement, which a person has to confirm. */
    SUGGESTED,
    /** Contradicts a movement or another entry. Only a person can decide about it. */
    DISCREPANCY,
    /** Belongs to a movement. That alone neither settles nor books anything. */
    MATCHED,
    /**
     * Repeats an entry that was already taken. It is not matched again, and can only confirm that
     * an interim entry was booked.
     */
    DUPLICATE,
    /** A person explained it without a movement, for example as a fee of the bank. */
    EXPLAINED
  }

  public enum Method {
    AUTOMATIC,
    MANUAL
  }

  /** How much a finding weighs against a match. */
  enum Weight {
    /** The two cannot be the same operation. Nobody can confirm it. */
    CONTRADICTION,
    /** Something has to be corrected before anybody can confirm it. */
    OBSTACLE,
    /** Only a person can say. */
    DOUBT
  }

  /** What is wrong or uncertain, the most serious first. */
  public enum Finding {
    /** The bank does not say that the operation took place. */
    ENTRY_NOT_APPLIED(Weight.CONTRADICTION),
    CHANNEL_MISMATCH(Weight.CONTRADICTION),
    /** The approved configuration has no such account. */
    ACCOUNT_UNKNOWN(Weight.CONTRADICTION),
    ACCOUNT_MISMATCH(Weight.CONTRADICTION),
    /** The account does not hold this group of money, such as the institution's own. */
    FUNDS_GROUP_MISMATCH(Weight.CONTRADICTION),
    /** Also how the bank reports a payment that came back. */
    DIRECTION_MISMATCH(Weight.CONTRADICTION),
    CURRENCY_MISMATCH(Weight.CONTRADICTION),
    /** Less than the movement. Parts are never added up. */
    AMOUNT_PARTIAL(Weight.CONTRADICTION),
    AMOUNT_MISMATCH(Weight.CONTRADICTION),
    /** A second entry for a movement that was confirmed already: possibly paid twice. */
    MOVEMENT_ALREADY_MATCHED(Weight.CONTRADICTION),
    /** The bank paid before the movement existed. */
    DATE_BEFORE_MOVEMENT(Weight.CONTRADICTION),
    /** The bank paid what counts here as not sent, or as rejected, failed or cancelled. */
    MOVEMENT_NOT_PAID(Weight.CONTRADICTION),

    /** Whose money it is has to be decided first. */
    CLASSIFICATION_REQUIRED(Weight.OBSTACLE),

    /** The statement came before the bank's answer to the payment. */
    MOVEMENT_NOT_ANSWERED(Weight.DOUBT),
    MOVEMENT_IN_DISCREPANCY(Weight.DOUBT),
    /** One reference agrees, and the other one names something else. */
    REFERENCE_DIFFERS(Weight.DOUBT),
    /** The movement does not say which account of the institution it used. */
    ACCOUNT_NOT_RECORDED(Weight.DOUBT),
    DATE_DIFFERS(Weight.DOUBT),
    /** Without a reference, account, amount and date are a coincidence until a person confirms. */
    REFERENCE_MISSING(Weight.DOUBT),

    // About an entry as a whole.
    /** Account, direction, currency, amount or date is missing, so nothing can be verified. */
    EVIDENCE_INCOMPLETE(Weight.CONTRADICTION),
    MOVEMENT_NOT_FOUND(Weight.DOUBT),
    MULTIPLE_CANDIDATES(Weight.DOUBT),
    /** Several movements have the reference, and the entry contradicts all of them. */
    NO_CANDIDATE_AGREES(Weight.CONTRADICTION),
    ENTRY_REPEATED(Weight.CONTRADICTION),
    /** The bank used the number of an earlier entry for something else. */
    ENTRY_CONTRADICTED(Weight.CONTRADICTION),
    /** Identical to an earlier entry, and nothing proves that it is the same one. */
    POSSIBLE_DUPLICATE(Weight.DOUBT),
    /** For a person whose reason fits none of the above. */
    OTHER(Weight.DOUBT);

    private final Weight weight;

    Finding(Weight weight) {
      this.weight = weight;
    }

    Weight weight() {
      return weight;
    }
  }

  /** Why a movement cannot be settled yet. */
  public enum Blocker {
    MATCH_NOT_CONFIRMED,
    /** Confirmed by interim evidence only, which the bank can still change. */
    EVIDENCE_NOT_BOOKED,
    DISCREPANCY_OPEN,
    CLASSIFICATION_REQUIRED,
    /** The bank has not reported the operation as applied. */
    MOVEMENT_NOT_ACCEPTED,
    /** The institution has not approved how settled movements are booked. */
    SETTLEMENT_RULE_NOT_APPROVED,
    SETTLEMENT_RULE_NOT_INSTALLED,
    /** Outside a test environment the rule has to be certified. */
    SETTLEMENT_RULE_NOT_CERTIFIED,
    /** The approved rule does not say how such a movement is booked. */
    SETTLEMENT_RULE_NOT_APPLICABLE,
    /** Settled without the rule, while the customer's money is still held for it. */
    FUNDS_STILL_HELD
  }

  public enum RecordResolution {
    /** It belongs to no movement, as the reason explains. */
    EXPLAINED,
    /** Its cause was corrected, so the next run looks at it as if it had just arrived. */
    REEVALUATE
  }

  /**
   * An entry as the bank stated it, and what became of it.
   *
   * @param fileId bank file it came in, or null for STP
   * @param line position in that file
   * @param stpEventId notice of STP it came in, or null
   * @param businessDate business date on which it arrived
   * @param booked whether the bank defines it as final
   * @param transactionId movement it concerns. Only {@link RecordStatus#MATCHED} says that it
   *     belongs to it
   * @param earlierRecordId earlier entry with the same number or the same content, or null
   * @param runId run that decided it, or null when a person did
   */
  public record StatementRecord(
      long id,
      TreasuryChannel channel,
      StatementSource source,
      Long fileId,
      String fileName,
      Integer line,
      Long stpEventId,
      String statementReference,
      String entryReference,
      String accountReference,
      TreasuryDirection direction,
      String currencyCode,
      BigDecimal amount,
      LocalDate operationDate,
      LocalDate valueDate,
      String internalReference,
      String externalReference,
      String operationCode,
      String resultCode,
      String meaning,
      boolean booked,
      LocalDate businessDate,
      Instant receivedAt,
      RecordStatus status,
      Finding reasonCode,
      Method method,
      Long transactionId,
      String movementReference,
      Long earlierRecordId,
      Long decidedBy,
      Instant decidedAt,
      Long runId,
      long version) {

    /** Whether the bank says that the operation took place. */
    boolean isApplied() {
      return "APPLIED".equals(meaning);
    }
  }

  /**
   * A movement that an entry could belong to.
   *
   * @param referenceAgrees whether they share a reference. Without one, the movement is only listed
   *     because its account, amount and date fit
   * @param rejected whether a person refused this pair before
   * @param findings what speaks against it, the most serious first
   * @param confirmable whether a person may confirm it
   */
  public record Candidate(
      TreasuryTransaction transaction,
      boolean referenceAgrees,
      boolean rejected,
      List<Finding> findings,
      boolean confirmable) {}

  /**
   * @param candidates only while the entry is open, and only for users of the head office
   */
  public record RecordDetail(
      StatementRecord record, Movement movement, List<Candidate> candidates) {}

  /**
   * @param matchedRecords entries that confirm it, of different kinds of statement
   * @param blockers why it cannot be settled yet; empty once it can be, or is reconciled
   */
  public record Movement(
      TreasuryTransaction transaction, int matchedRecords, List<Blocker> blockers) {}

  /**
   * @param postingReferences native entries that booked it
   */
  public record SettlementRecord(
      long recordId,
      String ruleVersion,
      long configurationVersion,
      List<String> postingReferences,
      LocalDate businessDate,
      long runId,
      long settledBy,
      Instant settledAt) {}

  /**
   * @param settlement null until it was booked
   */
  public record MovementDetail(
      Movement movement, List<StatementRecord> records, SettlementRecord settlement) {}

  /** Movements that share a group of money, a channel and a state. Groups are never added up. */
  public record MovementFigure(
      TreasuryClassification classification,
      TreasuryChannel channel,
      TreasuryDirection direction,
      String currencyCode,
      TreasuryReconciliationStatus reconciliationStatus,
      int transactions,
      BigDecimal amount) {}

  /**
   * Entries of one account in one state.
   *
   * @param amount null when no entry states one
   */
  public record RecordFigure(
      TreasuryChannel channel,
      String accountReference,
      TreasuryDirection direction,
      String currencyCode,
      RecordStatus status,
      int records,
      BigDecimal amount) {}

  /**
   * @param businessDate day of the movements, and of the operations on the statements
   * @param awaitingSettlement movements with a confirmed match that are not settled
   * @param settlementRule version the approved configuration names, or null
   * @param settlementBlocker why nothing can be booked at all, or null
   */
  public record Summary(
      LocalDate businessDate,
      List<MovementFigure> movements,
      List<RecordFigure> records,
      int awaitingSettlement,
      String settlementRule,
      Blocker settlementBlocker) {}
}
