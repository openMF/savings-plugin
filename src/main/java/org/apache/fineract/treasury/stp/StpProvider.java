/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.provider.StatementEntry;

/**
 * STP as one version of its integration contract describes it, registered as a Spring bean. This
 * module registers none: the addresses, message formats, signatures and codes of STP belong to its
 * official documentation, and each institution's contract, and nothing here guesses them.
 *
 * <p>An implementation only talks. It neither decides what may be paid nor what an answer changes,
 * and it must say {@link Result#UNKNOWN} or {@link Meaning#UNRECOGNIZED} whenever its documentation
 * leaves a doubt.
 */
public interface StpProvider {

  /** Version of the contract, which the approved configuration names exactly. */
  String contract();

  Assurance assurance();

  /** Names of the secret files that a profile has to state, such as a signing key. */
  Set<String> secrets();

  /**
   * Requires that the contract can carry this order, before anything is recorded or sent.
   *
   * @throws StpException with {@link StpError#ORDER_NOT_ACCEPTED}
   */
  void check(Order order);

  /**
   * Hands one order over. It is called at most once per tracking reference, except after {@link
   * Result#NOT_SENT}. An exception means that the outcome is unknown.
   */
  Submission submit(StpProfile profile, Order order);

  /**
   * Asks for the state of an order by its tracking reference. It never repeats the order.
   *
   * @throws StpException with {@link StpError#UNAVAILABLE} when STP gave no answer
   */
  Answer status(StpProfile profile, Order order);

  /**
   * Requires that STP itself wrote this message, for the institution of this profile, as the
   * contract defines it. It is always called before {@link #read}, and a contract without such a
   * proof cannot receive notices.
   *
   * @throws StpException with {@link StpError#MESSAGE_NOT_AUTHENTIC}
   */
  void authenticate(StpProfile profile, Message message);

  /**
   * @throws StpException with {@link StpError#MESSAGE_NOT_READABLE}
   */
  List<Event> read(StpProfile profile, Message message);

  /**
   * @param providerReference what STP calls the order, or null while it is not known
   */
  record Order(
      String trackingReference,
      String providerReference,
      LocalDate businessDate,
      String currencyCode,
      BigDecimal amount,
      String beneficiaryName,
      String beneficiaryAccount,
      String beneficiaryInstitution,
      String concept) {
    /** Accounts and names must not reach a log. */
    @Override
    public String toString() {
      return "Order[" + trackingReference + "]";
    }
  }

  enum Result {
    /** STP has the order. That says nothing about its payment. */
    TAKEN,
    /** STP refused it for good, which the contract makes certain. */
    REFUSED,
    /** Certainly nothing left this server, so the same order may be tried again. */
    NOT_SENT,
    UNKNOWN
  }

  /**
   * @param providerStatus code or text of STP, unchanged; required for {@link Result#REFUSED}
   */
  record Submission(Result result, String providerReference, String providerStatus) {
    public Submission {
      Objects.requireNonNull(result, "result");
      if (result == Result.REFUSED && (providerStatus == null || providerStatus.isBlank()))
        throw new IllegalArgumentException("A refusal needs the code STP gave.");
    }
  }

  /**
   * What STP says about a payment. There is no value for settlement: neither an answer nor a notice
   * is proof that funds moved. Only an entry of its statement can be.
   */
  enum Meaning {
    IN_PROCESS,
    APPLIED,
    /** Not paid, for good. */
    REJECTED,
    CANCELLED,
    /** Paid and sent back by the other institution. */
    RETURNED,
    /** STP does not know the reference. That alone does not prove that it never will. */
    NOT_FOUND,
    /** The contract does not define the code. A person has to look at it. */
    UNRECOGNIZED
  }

  /**
   * @param providerStatus code or text of STP, unchanged
   * @param amount null when STP does not repeat it
   */
  record Answer(
      Meaning meaning,
      String providerReference,
      String providerStatus,
      BigDecimal amount,
      String currencyCode,
      Instant occurredAt) {
    public Answer {
      Objects.requireNonNull(meaning, "meaning");
    }
  }

  /** A message as it arrived. Header names are in lower case. */
  record Message(Map<String, String> headers, byte[] body) {
    public Message {
      headers = Map.copyOf(headers);
      body = body.clone();
    }

    /** Headers can hold credentials, and the body customer data. */
    @Override
    public String toString() {
      return "Message[" + body.length + " bytes]";
    }
  }

  enum Kind {
    /** Money that arrived for an account at the institution. */
    DEPOSIT,
    /** News about an order of ours. */
    ORDER_STATUS,
    /**
     * An entry of STP's statement of the institution's own account. Only a contract that defines
     * such a statement has them; the notices above are none.
     */
    STATEMENT
  }

  record Party(String account, String name, String institution) {
    @Override
    public String toString() {
      return "Party[]";
    }
  }

  /**
   * @param eventId what STP calls the event: repeated for the same one, never for another
   * @param trackingReference for orders, the one we issued; for deposits, the sender's
   * @param answer for deposits, only {@link Meaning#APPLIED} says that the money arrived
   * @param entry what a statement says besides; for {@link Kind#STATEMENT}, and only for it
   */
  record Event(
      Kind kind,
      String eventId,
      String trackingReference,
      Answer answer,
      Party source,
      Party destination,
      String concept,
      StatementEntry entry) {
    public Event {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(eventId, "eventId");
      Objects.requireNonNull(answer, "answer");
      if ((kind == Kind.STATEMENT) != (entry != null))
        throw new IllegalArgumentException("Statements, and nothing else, have entries.");
    }

    public Event(
        Kind kind,
        String eventId,
        String trackingReference,
        Answer answer,
        Party source,
        Party destination,
        String concept) {
      this(kind, eventId, trackingReference, answer, source, destination, concept, null);
    }

    @Override
    public String toString() {
      return "Event[" + kind + "]";
    }
  }
}
