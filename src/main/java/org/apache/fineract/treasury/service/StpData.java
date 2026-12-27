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
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;

/** STP movements as users see them. Accounts always appear by their last four digits. */
public final class StpData {
  private StpData() {}

  public enum OrderStatus {
    /** It has its tracking reference and was not sent. */
    PENDING,
    /** STP is being called. */
    SUBMITTING,
    /** STP has it. */
    SUBMITTED,
    /** STP may or may not have it. It is asked about, and never sent again. */
    UNKNOWN,
    /** Given up before anything was sent. */
    NOT_SENT
  }

  public enum Source {
    /** STP sent it. */
    NOTICE,
    /** STP answered when it was asked about an order. */
    QUERY
  }

  public enum EventStatus {
    RECEIVED,
    APPLIED,
    /** It said what was already known. */
    UNCHANGED,
    /** Older news than what is already recorded. */
    SUPERSEDED,
    /** Kept for a person; see the reason code. */
    REVIEW
  }

  /**
   * @param trackingReference ours for an order, the sender's for a deposit
   * @param providerStatus exactly as STP sent it
   * @param reviewCode why a person has to look at it, or null
   */
  public record Movement(
      TreasuryTransaction transaction,
      String trackingReference,
      String providerReference,
      String providerStatus,
      OrderStatus orderStatus,
      String batchReference,
      String reviewCode) {}

  /**
   * @param payment null for a deposit
   */
  public record Detail(
      Movement movement, Payment payment, List<Order> orders, List<Event> events) {}

  /**
   * @param savingsAccountId customer account that pays; null when the institution does
   */
  public record Payment(
      Long savingsAccountId,
      String beneficiaryName,
      String beneficiaryAccount,
      String beneficiaryInstitution,
      String concept) {}

  /**
   * One attempt to pay. A corrected payment has another one, with another tracking reference, in
   * another signed batch.
   *
   * @param fundsHeld whether the amount is reserved on the customer's account
   */
  public record Order(
      long id,
      long batchId,
      String batchReference,
      String trackingReference,
      OrderStatus status,
      int attempts,
      Instant nextAttemptAt,
      Instant submittedAt,
      String providerReference,
      String providerStatus,
      Instant lastCheckedAt,
      String errorCode,
      boolean fundsHeld) {}

  public record Event(
      long id,
      Source source,
      Kind kind,
      String trackingReference,
      String providerReference,
      String providerStatus,
      Meaning meaning,
      String currencyCode,
      BigDecimal amount,
      String sourceAccount,
      String sourceName,
      String sourceInstitution,
      String destinationAccount,
      String concept,
      Instant occurredAt,
      LocalDate businessDate,
      Instant receivedAt,
      EventStatus status,
      String reasonCode,
      Instant processedAt) {}

  /** Answer to a notice. Receiving one changes no payment and credits no account. */
  public record Receipt(int received, int repeated) {}

  /** The last four digits, which identify an account to who knows it. */
  static String masked(String account) {
    if (account == null) return null;
    return account.length() <= 4 ? "****" : "****" + account.substring(account.length() - 4);
  }

  /** Text of STP that fits its column and cannot break a log or a screen. */
  static String text(String value, int maximum) {
    if (value == null) return null;
    String clean = value.replaceAll("\\p{Cntrl}", " ").strip();
    if (clean.isEmpty()) return null;
    return clean.length() > maximum ? clean.substring(0, maximum) : clean;
  }
}
