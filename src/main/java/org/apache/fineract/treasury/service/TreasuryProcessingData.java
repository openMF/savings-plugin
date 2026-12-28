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
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;

/**
 * What the treasury jobs did and what they left for a person. Failures are codes: file content,
 * accounts, customers and the text of an exception never appear here.
 */
public final class TreasuryProcessingData {
  private TreasuryProcessingData() {}

  public enum Job {
    /** Sends what is authorized and collects what the bank answered, every few minutes. */
    AGENT_CYCLE,
    /** Builds the batches of the day after its cutoff. The agent and the end of day do it too. */
    DAILY_BATCH,
    /** All of the above once more, and the state in which the day is left. */
    END_OF_DAY,
    /** On request only: asks STP about every order without a final answer, and sends nothing. */
    STP_STATUS
  }

  public enum Trigger {
    SCHEDULED,
    MANUAL
  }

  public enum RunStatus {
    RUNNING,
    COMPLETED,
    /** The run finished, but something needs another attempt or a person. */
    COMPLETED_WITH_EXCEPTIONS,
    /** At least one stage broke off. The others still ran. */
    FAILED,
    /** The server stopped during the run. The next one continued its work. */
    INTERRUPTED
  }

  public enum Stage {
    PREPARATION,
    OUTBOUND,
    INBOUND,
    /** Bank answers carried to the movements they belong to. */
    RESPONSES,
    /** Entries of bank statements matched with movements, and what that settles. */
    RECONCILIATION,
    DAY_SUMMARY
  }

  public enum Result {
    SUCCEEDED,
    RETRY_SCHEDULED,
    REVIEW_REQUIRED,
    FAILED,
    NOT_RUN
  }

  /**
   * @param errorCode why the run failed, or null
   * @param pendingAuthorization batches of the business date still waiting for signatures when the
   *     run ended; null while it runs
   * @param pendingResponse batches of any date without a final bank answer when the run ended
   */
  public record Run(
      long id,
      Job job,
      Trigger trigger,
      LocalDate businessDate,
      long configurationVersion,
      RunStatus status,
      long startedBy,
      Instant startedAt,
      Instant completedAt,
      int batchesDiscovered,
      int batchesProcessed,
      int transactionsProcessed,
      int itemsRejected,
      int itemsFailed,
      int retries,
      Integer pendingAuthorization,
      Integer pendingResponse,
      String errorCode) {}

  /**
   * What a run did with one batch or file, or why it left a stage out.
   *
   * @param transactions movements it concerned
   */
  public record StageOutcome(
      long id,
      Stage stage,
      Result result,
      String serviceCode,
      Long batchId,
      String batchReference,
      Long fileId,
      int transactions,
      String errorCode,
      Instant recordedAt) {}

  public enum IssueKind {
    /** An authorized batch that was refused before it had a file. */
    BATCH,
    /** A file that stopped: given up, quarantined, or sent with an unknown outcome. */
    FILE,
    /** A bank answer that could not be applied. */
    RECORD,
    /** An order of which nobody knows whether STP has it. */
    STP_ORDER,
    /** Something STP said that could not be applied, such as a deposit for an unknown account. */
    STP_EVENT
  }

  public enum IssueStatus {
    /** Will be tried again without anybody's help. */
    WAITING,
    OPEN,
    CLOSED
  }

  public enum Resolution {
    /** Reviewed; nothing else changes. */
    REVIEWED,
    /** The reviewer confirmed the bank's answer, which was then applied. */
    ANSWER_APPLIED,
    /** The bank confirmed that it has a file whose outcome was unknown. */
    BANK_HAS_FILE,
    /** The bank confirmed that it never received it, which releases the movements. */
    BANK_NEVER_HAD_FILE,
    /** STP confirmed that it has an order whose outcome was unknown. */
    STP_HAS_ORDER,
    /** STP confirmed that it never received it, which releases the movement and the funds. */
    STP_NEVER_HAD_ORDER,
    /** The situation ended by itself, for example with an answer from the bank. */
    SUPERSEDED
  }

  /** What the bank said about one operation, as its file stated it. */
  public record BankAnswer(
      int line,
      String movementReference,
      String externalReference,
      String resultCode,
      String meaning,
      String match,
      BigDecimal amount,
      String currencyCode) {}

  /**
   * What an issue about STP refers to. Accounts and names are only in the movement itself.
   *
   * @param transactionId movement, or null when nothing could be recorded
   * @param providerStatus exactly as STP sent it
   * @param kind null for {@link IssueKind#STP_ORDER}, about which STP said nothing certain
   */
  public record StpSubject(
      Long transactionId,
      String movementReference,
      String trackingReference,
      String providerReference,
      String providerStatus,
      Kind kind,
      Meaning meaning,
      BigDecimal amount,
      String currencyCode) {}

  /**
   * @param attempts failures so far
   * @param retryable whether a retry can be requested
   * @param answer only for {@link IssueKind#RECORD}
   * @param stp only for {@link IssueKind#STP_ORDER} and {@link IssueKind#STP_EVENT}
   */
  public record Issue(
      long id,
      IssueKind kind,
      Long batchId,
      String batchReference,
      Long fileId,
      String serviceCode,
      LocalDate businessDate,
      String errorCode,
      IssueStatus status,
      int attempts,
      Instant nextAttemptAt,
      boolean retryable,
      BankAnswer answer,
      StpSubject stp,
      long lastRunId,
      Instant createdAt,
      Instant updatedAt,
      Resolution resolution,
      String reason,
      Long closedBy,
      Instant closedAt,
      long version) {}

  /**
   * How a business date stands. A day is {@link #COMPLETED} only when nothing is outstanding; the
   * order is that of urgency, and the first that applies is the status of the day.
   */
  public enum DayStatus {
    /** A stage broke off, or an authorized batch did not reach the bank. */
    FAILED_PROCESSING,
    PENDING_AUTHORIZATION,
    PENDING_BANK_RESPONSE,
    /** Rejections, open issues, or batches of earlier days that are still open. */
    COMPLETED_WITH_EXCEPTIONS,
    /**
     * Applied by the bank, or recorded from a channel that nobody confirmed yet, and not matched
     * against its statements.
     */
    RECONCILIATION_REQUIRED,
    COMPLETED
  }

  /**
   * @param conditions everything that applies to the day, most urgent first
   */
  public record DaySummary(
      long id,
      long runId,
      LocalDate businessDate,
      DayStatus status,
      List<DayStatus> conditions,
      DayFigures figures,
      Instant createdAt) {}

  /**
   * @param notBatched payments that were ready at the cutoff and are in no batch
   * @param nextCycle payments recorded after the cutoff, which the next daily batch takes
   * @param earlierBatchesOpen batches of earlier dates without an end
   * @param toReconcile movements of the day that the bank applied and nobody reconciled
   * @param statements entries of bank statements for the day; null in summaries of versions that
   *     had none
   */
  public record DayFigures(
      List<BatchTotal> batches,
      List<MovementTotal> externalMovements,
      int notBatched,
      int nextCycle,
      int rejectedMovements,
      int openIssues,
      int earlierBatchesOpen,
      int toReconcile,
      StatementFigures statements) {
    public DayFigures(
        List<BatchTotal> batches,
        List<MovementTotal> externalMovements,
        int notBatched,
        int nextCycle,
        int rejectedMovements,
        int openIssues,
        int earlierBatchesOpen,
        int toReconcile) {
      this(
          batches,
          externalMovements,
          notBatched,
          nextCycle,
          rejectedMovements,
          openIssues,
          earlierBatchesOpen,
          toReconcile,
          null);
    }
  }

  /**
   * Entries of bank statements for one day.
   *
   * @param matched entries that belong to a movement, whether it is settled or not
   * @param open entries about which nobody decided yet, discrepancies included
   * @param awaitingSettlement movements of the day that an entry confirms and that are not settled
   */
  public record StatementFigures(
      int matched, int open, int discrepancies, int awaitingSettlement) {}

  /** Batches of the day that share a service and a state. Groups of money are never added up. */
  public record BatchTotal(
      String serviceCode,
      TreasuryClassification classification,
      TreasuryChannel channel,
      String currencyCode,
      TreasuryProcessingStatus processingStatus,
      TreasuryAuthorizationStatus authorizationStatus,
      int batches,
      int transactions,
      BigDecimal amount) {}

  /** Movements executed elsewhere, such as customer deposits and STP, for reconciliation. */
  public record MovementTotal(
      TreasuryChannel channel,
      TreasuryClassification classification,
      String transactionType,
      String currencyCode,
      TreasuryProcessingStatus processingStatus,
      int transactions,
      BigDecimal amount) {}

  /** One batch with its way through the jobs. */
  public record BatchProgress(
      long id,
      String reference,
      LocalDate businessDate,
      String serviceCode,
      TreasuryClassification classification,
      TreasuryChannel channel,
      String currencyCode,
      int transactionCount,
      BigDecimal totalAmount,
      long configurationVersion,
      String layoutVersion,
      TreasuryProcessingStatus processingStatus,
      TreasuryAuthorizationStatus authorizationStatus,
      boolean daily,
      Long fileId,
      String fileName,
      String fileStatus,
      String fileErrorCode,
      Integer fileAttempts,
      Instant fileNextAttemptAt,
      Long issueId,
      IssueStatus issueStatus,
      String issueErrorCode,
      long version) {}

  public record BatchDetail(
      BatchProgress batch, List<LineTotal> lines, List<StageOutcome> outcomes) {}

  /** Lines of a batch in one state, with the code the bank gave them. */
  public record LineTotal(
      TreasuryProcessingStatus processingStatus,
      String resultCode,
      int transactions,
      BigDecimal amount) {}

  /**
   * @param problems why files cannot be exchanged now; empty when they can
   */
  public record Integration(
      boolean treasuryEnabled,
      boolean dailyBatchEnabled,
      String environment,
      Integer agentIntervalMinutes,
      String cutoffTime,
      String authorizationDeadline,
      String transmissionTime,
      String businessTimezone,
      List<String> problems) {}

  /**
   * @param nextRunAt as planned by the scheduler; null when the job is inactive or not yet planned
   */
  public record Schedule(
      Job job,
      boolean active,
      String cronExpression,
      Instant nextRunAt,
      Run lastAttempt,
      Run lastSuccess) {}

  /**
   * Current numbers of the whole institution. A number is null when it is not known: all of them
   * before treasury is configured, and those about files while no exchange is installed.
   */
  public record Figures(
      Integer pendingAuthorizationBatches,
      Integer authorizedAwaitingProcessing,
      Integer expiredBatches,
      Integer publishedFiles,
      Integer pendingBankResponses,
      Integer unknownOutcomes,
      Integer rejectedBatches,
      Integer failedBatches,
      Integer rejectedMovements,
      Integer waitingRetries,
      Integer requiringReview,
      Integer readyForReconciliation) {}

  /**
   * @param problems why STP cannot be used now; empty when it can
   * @param ordersToSend authorized orders that did not leave yet
   * @param ordersAwaitingAnswer orders without a final answer
   * @param unknownOrders orders of which nobody knows whether STP has them
   * @param eventsToProcess notices and answers that the next run applies
   * @param unmatchedDeposits deposits whose customer is not known
   */
  public record StpStatus(
      boolean enabled,
      String environment,
      String contractVersion,
      List<String> problems,
      int ordersToSend,
      int ordersAwaitingAnswer,
      int unknownOrders,
      int eventsToProcess,
      int unmatchedDeposits) {}

  /** Who files or orders are exchanged with. */
  public enum Counterpart {
    BANORTE,
    STP
  }

  /** Only what happened over a connection makes it operational, never that it is configured. */
  public enum ConnectionState {
    /** Treasury has no approved configuration. */
    NOT_CONFIGURED,
    /** Switched off in the approved configuration, which is not a fault. */
    DISABLED,
    /** Approved, but this server cannot use it. */
    UNAVAILABLE,
    /** It could work. The other side answered nothing since the business date began. */
    CONFIGURED,
    /** The other side answered since the business date began, and nothing failed after that. */
    OPERATIONAL,
    /** The last thing that happened over it was a failure. */
    FAILED
  }

  /**
   * @param problem code of what switches it off or makes it unavailable, or null
   * @param lastAnswerAt last file of the bank that was understood, or last news of STP
   * @param lastFailureAt last file that stopped or order without a clear outcome
   */
  public record ConnectionStatus(
      Counterpart counterpart,
      ConnectionState state,
      String problem,
      Instant lastAnswerAt,
      Instant lastFailureAt) {}

  /** What is waiting for somebody, whatever the state of the connections. */
  public enum Attention {
    PENDING_AUTHORIZATION,
    PENDING_RESPONSE,
    UNCERTAIN_TRANSMISSION,
    RECOVERY_REQUIRED,
    PENDING_RECONCILIATION,
    DISCREPANCY
  }

  public record RunTotal(Job job, RunStatus status, int runs) {}

  /** The latest day that has a summary. */
  public record ClosedDay(LocalDate businessDate, DayStatus status, Instant recordedAt) {}

  /**
   * @param paymentStatus how far the payment of these folios came, or null without a payment
   */
  public record AccessoryTotal(
      CreditAccessoryReference.Status status, TreasuryProcessingStatus paymentStatus, int folios) {}

  /**
   * How the operation of treasury stands. A number is null when it is not known.
   *
   * @param runs runs of the current business date by how they ended
   * @param lastFailedRun last run of any date that failed or was interrupted
   * @param openDiscrepancies movements that differ from what the bank reported
   * @param unmatchedBankRecords open answers of the bank that fit no movement
   * @param unmatchedStatements null: lines of bank statements are not counted yet
   * @param lastStpCheckAt when STP was last asked about an order
   */
  public record Operations(
      List<ConnectionStatus> connections,
      List<Attention> attention,
      List<RunTotal> runs,
      Run lastFailedRun,
      ClosedDay lastClosedDay,
      Integer openDiscrepancies,
      Integer unmatchedBankRecords,
      Integer unmatchedStatements,
      Instant lastStpCheckAt,
      List<AccessoryTotal> accessories) {}

  /**
   * @param stp null before treasury is configured
   */
  public record Status(
      Integration integration,
      List<Schedule> jobs,
      Run running,
      Figures figures,
      StpStatus stp,
      Operations operations) {}
}
