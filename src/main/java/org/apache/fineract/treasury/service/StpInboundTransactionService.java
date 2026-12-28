/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.StpData.EventStatus;
import org.apache.fineract.treasury.service.StpReferenceResolver.Match;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.apache.fineract.treasury.stp.StpProvider.Meaning;
import org.springframework.stereotype.Component;

/**
 * Records the deposits that STP reports, for matching and settlement. It credits no account and
 * posts no entry: {@code ACCEPTED} means that STP says so, and settlement needs its own evidence.
 *
 * <p>Every deposit with a usable amount becomes a movement. One whose customer is not certain is
 * recorded as unclassified in the head office, where a person finds it.
 */
@Component
@RequiredArgsConstructor
class StpInboundTransactionService {
  static final String SOURCE_SYSTEM = "STP";
  static final String CATEGORY = "INCOMING";

  /** Starts the idempotency keys of these movements, so that nobody else can take one. */
  static final String KEY = "STP-EVENT:";

  /** Starts the reference of a customer's native account. */
  static final String ACCOUNT = "SAVINGS-";

  static final String TWIN = "POSSIBLE_DUPLICATE";
  static final String CURRENCY_NOT_CONFIGURED = "CURRENCY_NOT_CONFIGURED";
  static final String CLASSIFICATION_REQUIRED = "CLASSIFICATION_REQUIRED";

  /** Causes that somebody can correct, after which the same event is looked at again. */
  static final Set<String> CORRECTABLE =
      Set.of(
          StpReferenceResolver.NOT_FOUND,
          StpReferenceResolver.AMBIGUOUS,
          StpReferenceResolver.WITHOUT_CUSTOMER,
          StpReferenceResolver.NOT_ACTIVE,
          StpReferenceResolver.CUSTOMER_NOT_ACTIVE,
          StpReferenceResolver.CURRENCY_MISMATCH,
          CURRENCY_NOT_CONFIGURED,
          CLASSIFICATION_REQUIRED,
          StpTransactionStatusService.NOT_ACCEPTED);

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final StpEvents events;
  private final StpReferenceResolver resolver;
  private final JdbcTreasuryTransactionStore transactions;

  /**
   * @param code why a person has to look at it, or null
   */
  record Outcome(EventStatus status, String code, Long transactionId) {
    private static Outcome review(String code, Long transactionId) {
      return new Outcome(EventStatus.REVIEW, code, transactionId);
    }
  }

  /**
   * @param confirmed whether a person confirmed that a deposit like an earlier one is another one
   */
  Outcome apply(StpEvents.Row event, boolean confirmed) {
    var configuration = configurations.requireEnabled().configuration();
    if (event.meaning() != Meaning.APPLIED)
      return Outcome.review("DEPOSIT_" + event.meaning(), event.transactionId());
    if (event.amount() == null || event.amount().signum() <= 0)
      return Outcome.review("AMOUNT_MISSING", null);
    if (!configuration.currencies().contains(event.currencyCode()))
      return Outcome.review(CURRENCY_NOT_CONFIGURED, null);
    if (!configuration.stpEnabled()) throw refused("stp.disabled", "STP is not enabled.");
    if (!confirmed && event.transactionId() == null && events.hasTwin(event))
      return Outcome.review(TWIN, null);

    var match =
        resolver.resolve(
            configuration.stp().accountIdentifier(),
            event.destinationAccount(),
            event.currencyCode());
    var transaction = event.transactionId() == null ? record(event, match) : identify(event, match);
    if (transaction.classification() != TreasuryClassification.UNCLASSIFIED)
      return new Outcome(EventStatus.APPLIED, null, transaction.id());
    return Outcome.review(
        match.problem() == null ? CLASSIFICATION_REQUIRED : match.problem(), transaction.id());
  }

  private TreasuryTransaction record(StpEvents.Row event, Match match) {
    var recorded =
        transactions.recordStp(
            new NewTransaction(
                SOURCE_SYSTEM,
                CATEGORY,
                KEY + event.id(),
                match.clientId() == null
                    ? access.officeId()
                    : access.clientOffice(match.clientId()),
                event.businessDate(),
                TreasuryDirection.INCOMING,
                TreasuryChannel.STP,
                TreasuryExecutionMode.EXTERNAL,
                event.currencyCode(),
                event.amount(),
                match.clientId(),
                null,
                null,
                reference("ORIGIN", event.sourceAccount()),
                destination(event, match),
                event.trackingReference()));
    return recorded.processingStatus() != TreasuryProcessingStatus.DRAFT
        ? recorded
        : transactions.advance(
            recorded.id(), recorded.version(), TreasuryProcessingStatus.ACCEPTED, null, null);
  }

  /** The deposit was recorded before; since then its account may have been corrected. */
  private TreasuryTransaction identify(StpEvents.Row event, Match match) {
    var recorded = transactions.recorded(event.transactionId());
    // Somebody else may have classified it, for example as income of the institution.
    return recorded.classification() == TreasuryClassification.UNCLASSIFIED
            && match.clientId() != null
        ? transactions.identify(recorded.id(), match.clientId(), destination(event, match))
        : recorded;
  }

  private static String destination(StpEvents.Row event, Match match) {
    return match.savingsId() == null
        ? reference("UNMATCHED", event.destinationAccount())
        : ACCOUNT + match.savingsId();
  }

  /** Names an account by its last four digits only. */
  static String reference(String prefix, String account) {
    if (account == null) return null;
    String digits = account.replaceAll("[^0-9]", "");
    return prefix + "-" + digits.substring(Math.max(0, digits.length() - 4));
  }
}
