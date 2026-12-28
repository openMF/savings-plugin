/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.service.StpData.Receipt;
import org.apache.fineract.treasury.service.StpData.Source;
import org.apache.fineract.treasury.service.StpIntegrationService.Connection;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.stp.StpProvider;
import org.apache.fineract.treasury.stp.StpProvider.Kind;
import org.springframework.stereotype.Service;

/**
 * Takes the notices of STP. A notice needs two proofs: a platform user of the head office with the
 * permission to deliver them, and whatever the contract defines as proof that STP wrote it.
 *
 * <p>Its events are only kept here, each once. The agent applies them later, so a notice can
 * neither sign nor send a payment, nor credit an account.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StpNotificationHandler {
  private static final Pattern EVENT_ID = Pattern.compile("[\\x21-\\x7E]{1,100}");
  private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

  /** Decimal places of DECIMAL(19,6). */
  private static final int SCALE = 6;

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final StpIntegrationService integration;
  private final StpEvents events;
  private final TreasurySteps steps;
  private final TreasuryAuditTrail audit;

  /**
   * @param headers of the request, with names in lower case and without the platform's credentials
   */
  public Receipt receive(Map<String, String> headers, InputStream body) {
    long actor = access.authorizeInstitution(TreasuryAccess.RECEIVE_STP);
    var configuration = configurations.requireEnabled().configuration();
    String problem = integration.problem(configuration);
    if (problem != null)
      throw refused("stp.not.available", "Notices of STP are not accepted: " + problem + ".");
    var stp = integration.connect(configuration);
    var message =
        new StpProvider.Message(headers, read(body, stp.profile().settings().maxMessageBytes()));
    String sha256 = SecureFiles.sha256(message.body());

    int received = 0;
    int repeated = 0;
    TreasuryErrors.Conflict contradiction = null;
    for (var event : open(stp, message, sha256)) {
      try {
        // One by one, so that a contradiction cannot make the others disappear.
        if (store(stp, event, sha256, actor)) received++;
        else repeated++;
      } catch (StpEvents.Contradiction e) {
        contradiction = e;
        block(stp, sha256, "STP used the identifier of an earlier event for something else.");
      }
    }
    if (contradiction != null) throw contradiction;
    return new Receipt(received, repeated);
  }

  private static byte[] read(InputStream body, int maximum) {
    byte[] content;
    try {
      content = body.readNBytes(maximum + 1);
    } catch (IOException e) {
      throw invalid("body", "The message could not be read.");
    }
    if (content.length == 0 || content.length > maximum)
      throw invalid("body", "A message has 1 to " + maximum + " bytes.");
    return content;
  }

  /** Nothing of a message is believed, or even read, before its proof was checked. */
  private List<StpProvider.Event> open(Connection stp, StpProvider.Message message, String sha256) {
    try {
      stp.provider().authenticate(stp.profile(), message);
    } catch (RuntimeException e) {
      log.warn("A notice of STP was refused: {}", e.getClass().getName());
      block(stp, sha256, "The message has no valid proof that STP wrote it.");
      throw refused("message.not.authentic", "The message has no valid proof of its origin.");
    }
    List<StpProvider.Event> read;
    try {
      read = List.copyOf(stp.provider().read(stp.profile(), message));
    } catch (RuntimeException e) {
      log.warn("A notice of STP cannot be read: {}", e.getClass().getName());
      read = List.of();
    }
    if (read.isEmpty() || !read.stream().allMatch(StpNotificationHandler::isReadable)) {
      block(stp, sha256, "The message is authentic but does not follow the contract.");
      throw refused("message.not.readable", "The message does not follow the contract.");
    }
    return read;
  }

  private boolean store(Connection stp, StpProvider.Event event, String sha256, long actor) {
    try {
      return storeOnce(stp, event, sha256, actor);
    } catch (StpEvents.Contradiction e) {
      throw e;
    } catch (TreasuryErrors.Conflict e) {
      // The same event arrived twice at the same moment. By now the other one is there.
      return storeOnce(stp, event, sha256, actor);
    }
  }

  private boolean storeOnce(Connection stp, StpProvider.Event event, String sha256, long actor) {
    return steps.commit(
        () -> events.store(Source.NOTICE, event, stp.provider().contract(), sha256, actor));
  }

  private static boolean isReadable(StpProvider.Event event) {
    return EVENT_ID.matcher(event.eventId()).matches()
        // Not every entry of a statement is a transfer; a fee has no reference.
        && (event.kind() == Kind.STATEMENT
            || (event.trackingReference() != null && !event.trackingReference().isBlank()))
        && isReadable(event.answer());
  }

  /** Whether an answer can be kept exactly as it is. Amounts are never rounded to fit. */
  static boolean isReadable(StpProvider.Answer answer) {
    BigDecimal amount = answer.amount();
    return (amount == null
            || (amount.signum() >= 0
                && amount.compareTo(TreasuryInput.MAXIMUM) <= 0
                && amount.stripTrailingZeros().scale() <= SCALE))
        && (answer.currencyCode() == null || CURRENCY.matcher(answer.currencyCode()).matches());
  }

  /** The digest finds the message in the records of STP without keeping any of it here. */
  private void block(Connection stp, String sha256, String reason) {
    audit.recordBlockedAttempt(
        Entry.builder()
            .type(Type.ATTEMPT_BLOCKED)
            .resource(Resource.STP_EVENT)
            .resourceId(0)
            .reference(stp.profile().reference())
            .reason(reason)
            .details(Map.of("messageSha256", sha256))
            .build());
  }
}
