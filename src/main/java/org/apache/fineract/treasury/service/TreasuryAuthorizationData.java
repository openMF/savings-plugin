/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import com.google.gson.JsonElement;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Decision;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryLimitEvaluation;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;

/** What signers see. It never contains account numbers, key material or file content. */
public final class TreasuryAuthorizationData {
  private TreasuryAuthorizationData() {}

  /** Why a request can no longer be approved. It can still be rejected or withdrawn. */
  public enum Problem {
    CONFIGURATION_CHANGED,
    AUTHORIZATION_EXPIRED,
    /** Reported in the detail only, because it requires reading the whole batch. */
    CONTENT_CHANGED,
    LIMITS_NOT_EVALUATED
  }

  /** What the current user may do with a request in its current state. */
  public enum Action {
    APPROVE,
    /** The checker's approval of a batch over a limit, which sends it to the exception approver. */
    REFER,
    REJECT,
    APPROVE_EXCEPTION,
    REJECT_EXCEPTION,
    WITHDRAW
  }

  public record Person(long id, String username, String displayName) {}

  /**
   * One submitted batch.
   *
   * @param id identifies the request
   * @param risk as evaluated at submission, or RED when an open request has a problem
   * @param reasons limits that were reached or exceeded at submission
   */
  public record Request(
      long id,
      long batchId,
      String reference,
      LocalDate businessDate,
      String serviceCode,
      TreasuryChannel channel,
      TreasuryClassification classification,
      String currencyCode,
      BigDecimal amount,
      int transactionCount,
      long officeId,
      String officeName,
      Person maker,
      Instant submittedAt,
      TreasuryAuthorizationStatus status,
      TreasuryProcessingStatus processingStatus,
      TreasuryRisk risk,
      Requirement requirement,
      List<String> reasons,
      boolean exceptionRequired,
      String exceptionReason,
      String policyReference,
      long configurationVersion,
      List<Problem> problems,
      List<Action> permittedActions) {}

  /**
   * Everything a signer needs to decide.
   *
   * @param contentHash identifies the reviewed content; a decision must state it
   * @param limits comparisons made at submission
   * @param authorizedAmount amount covered by the complete signatures, or null without them
   */
  public record Detail(
      Request request,
      String contentHash,
      String accountReference,
      String layoutVersion,
      long batchVersion,
      List<TypeTotal> totals,
      List<TreasuryLimitEvaluation.Check> limits,
      BigDecimal authorizedAmount,
      Signature checker,
      Signature exceptionApprover) {}

  public record TypeTotal(
      TreasuryTransactionType transactionType, int transactionCount, BigDecimal amount) {}

  public record Signature(Person user, Decision decision, String reason, Instant decidedAt) {}

  /**
   * One movement of a submitted batch.
   *
   * @param masked whether the customer, loan, folio and destination were withheld because the user
   *     may not read clients
   */
  public record Line(
      int lineNumber,
      long transactionId,
      String reference,
      TreasuryTransactionType transactionType,
      String currencyCode,
      BigDecimal amount,
      TreasuryProcessingStatus processingStatus,
      Long clientId,
      Long loanId,
      String folio,
      String destinationAccountReference,
      boolean masked) {}

  public record Event(
      long id,
      TreasuryAuditEvent.Type type,
      TreasuryAuditEvent.Dimension dimension,
      String fromStatus,
      String toStatus,
      Person actor,
      String clientIp,
      LocalDate businessDate,
      Instant recordedAt,
      String reason,
      String contentHash,
      JsonElement details) {}
}
