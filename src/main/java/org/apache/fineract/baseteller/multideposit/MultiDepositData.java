/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.baseteller.data.BaseTellerDepositReceiptData;

/** Typed responses of the WEB-1566 multi-deposit session API. */
public final class MultiDepositData {

  private MultiDepositData() {}

  /** Session lifecycle. Only COMPLETED and CANCELLED are terminal; both are immutable. */
  public enum SessionStatus {
    OPEN,
    AWAITING_ADDITIONAL_CASH,
    RECONCILIATION_REQUIRED,
    COMPLETED,
    CANCELLED;

    public boolean active() {
      return this != COMPLETED && this != CANCELLED;
    }

    /** States in which the teller may still receive cash or post deposits. */
    public boolean acceptsOperations() {
      return this == OPEN || this == AWAITING_ADDITIONAL_CASH;
    }
  }

  /**
   * One deposit operation inside a session. RESERVED and UNCERTAIN hold funds that may not be
   * reused until native evidence resolves them.
   */
  public enum AllocationStatus {
    RESERVED,
    UNCERTAIN,
    POSTED,
    PENDING_COLLECTION,
    FAILED,
    REVERSED;

    public boolean unresolved() {
      return this == RESERVED || this == UNCERTAIN;
    }
  }

  public enum Outcome {
    POSTED,
    PENDING_COLLECTION,
    SHORTFALL,
    FAILED,
    UNCERTAIN
  }

  /** RN-03/RN-05 options offered after a deposit, plus recovery actions. */
  public enum NextAction {
    MAKE_ANOTHER_DEPOSIT,
    ADD_CASH,
    FINISH_AND_DELIVER_CHANGE,
    COMPLETE,
    CANCEL,
    RECONCILE
  }

  public record Denomination(
      String denominationId,
      String denominationType,
      BigDecimal value,
      long quantity,
      BigDecimal lineTotal) {}

  /**
   * Remaining balance (RN-01..RN-05): {@code remaining = cashReceived - allocated -
   * changeDelivered} and {@code available = remaining - reserved}. Reserved cash belongs to an
   * in-flight or uncertain deposit and cannot fund another one.
   */
  public record Balance(
      BigDecimal cashReceived,
      BigDecimal allocated,
      BigDecimal reserved,
      BigDecimal changeDelivered,
      BigDecimal available,
      BigDecimal remaining) {}

  public record Customer(
      Long clientId,
      String accountNo,
      String displayName,
      Long officeId,
      String officeName,
      String legalForm) {}

  public record Cashier(
      Long cashierId,
      Long staffId,
      String cashierName,
      Long tellerId,
      String tellerName,
      Long officeId,
      String officeName) {}

  public record Tender(
      Long id,
      int sequence,
      String type,
      BigDecimal amount,
      Long createdBy,
      String createdByUsername,
      OffsetDateTime createdOnUtc,
      List<Denomination> denominations) {}

  public record Allocation(
      Long id,
      int sequence,
      String operationId,
      String fundingType,
      Long savingsAccountId,
      String savingsAccountNo,
      String productName,
      BigDecimal amount,
      AllocationStatus status,
      Long depositId,
      String receiptNumber,
      Long savingsTransactionId,
      String failureMessage,
      OffsetDateTime createdOnUtc,
      OffsetDateTime resolvedOnUtc) {}

  public record Change(
      BigDecimal amount,
      Long confirmedBy,
      String confirmedByUsername,
      OffsetDateTime confirmedOnUtc,
      List<Denomination> denominations) {}

  /** RN-04: the requested deposit exceeds the cash still available in the session. */
  public record Shortfall(
      Long savingsAccountId,
      BigDecimal requestedAmount,
      BigDecimal availableAmount,
      BigDecimal requiredAdditionalCash,
      String currencyCode,
      List<NextAction> actions) {}

  public record Blocker(String code, String message) {}

  public record Session(
      Long id,
      String reference,
      SessionStatus status,
      long version,
      String businessDate,
      Customer customer,
      Cashier cashier,
      Long operatorId,
      String operatorUsername,
      String currencyCode,
      int decimalPlaces,
      Long paymentTypeId,
      Balance balance,
      Shortfall pendingShortfall,
      List<Tender> tenders,
      List<Allocation> deposits,
      Change change,
      List<NextAction> availableActions,
      List<Blocker> blockers,
      String reconciliationReason,
      String closingReason,
      OffsetDateTime createdOnUtc,
      OffsetDateTime completedOnUtc,
      OffsetDateTime cancelledOnUtc) {}

  /** Light row for recovering a session after a browser refresh. */
  public record ActiveSession(
      Long id,
      String reference,
      SessionStatus status,
      long version,
      String businessDate,
      Long clientId,
      String customerName,
      String currencyCode,
      BigDecimal remaining,
      OffsetDateTime createdOnUtc) {}

  public record DepositResult(
      Outcome outcome,
      Allocation deposit,
      BaseTellerDepositReceiptData receipt,
      Shortfall shortfall,
      String failureMessage,
      Session session) {}

  /** Native evidence for one deposit operation, read from Fineract's own tables. */
  public record Evidence(
      String operationId,
      String fundingType,
      AllocationStatus status,
      Long savingsAccountId,
      Long savingsTransactionId,
      BigDecimal amount,
      boolean found,
      boolean reversed,
      boolean matchesOperation,
      boolean cashPaymentType,
      boolean attributedToCashier,
      boolean accountingEnabled,
      int journalEntryCount,
      BigDecimal journalDebitTotal,
      boolean consistent,
      String finding) {}

  /**
   * General transaction summary. Physical figures describe the customer's cash at the counter;
   * {@code bankCashPosition} is the part that became the bank's cash through native postings and
   * must equal {@code nativeCashierInflows}, which Fineract's own teller summary counts as cash-in.
   * Checks never enter the cash figures.
   */
  public record Summary(
      String currencyCode,
      BigDecimal totalCashReceived,
      BigDecimal initialTender,
      BigDecimal additionalTender,
      BigDecimal cashDeposits,
      BigDecimal reservedCash,
      BigDecimal changeReturned,
      BigDecimal remainingCash,
      BigDecimal heldCustomerCash,
      BigDecimal postedCheckDeposits,
      BigDecimal pendingCheckDeposits,
      BigDecimal physicalInflows,
      BigDecimal physicalOutflows,
      BigDecimal netPhysicalCash,
      BigDecimal bankCashPosition,
      BigDecimal nativeCashierInflows,
      BigDecimal nativeDifference,
      List<Long> nativeTransactionIds) {}

  public record Reconciliation(
      Long sessionId,
      String reference,
      SessionStatus status,
      String reconciliationStatus,
      String businessDate,
      Summary summary,
      List<Evidence> evidence,
      List<Blocker> blockers) {}

  /** Structured, read-only receipt for Web App printing; reading it never posts anything. */
  public record Receipt(
      String receiptNumber,
      String receiptStatus,
      boolean partial,
      String businessDate,
      Customer customer,
      Cashier cashier,
      Long operatorId,
      String operatorUsername,
      String currencyCode,
      Summary summary,
      List<Tender> tenders,
      Change change,
      List<ReceiptLine> deposits,
      String reconciliationStatus,
      List<Blocker> blockers,
      OffsetDateTime createdOnUtc,
      OffsetDateTime completedOnUtc) {}

  public record ReceiptLine(
      String operationId, String lineStatus, BaseTellerDepositReceiptData deposit) {}
}
