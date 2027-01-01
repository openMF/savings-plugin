/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.sql.Timestamp;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.foreigncurrency.FxData.SessionStatus;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The published rate that a teller's current session works with. It opens no transaction and only
 * reads append-only rows, so a trade can call it inside its own transaction without a lock. Callers
 * authorize the operator and establish the drawer's branch first.
 */
@Component
@RequiredArgsConstructor
public class FxActivatedRateReader {
  private final JdbcTemplate jdbc;
  private final FxRateRevisions revisions;

  private record Session(Long id, LocalDate businessDate, Timestamp startedAt) {}

  private record Activation(Long id, Long rateId, Timestamp activatedAt) {}

  private record State(
      SessionStatus status,
      Session session,
      Activation activation,
      FxData.RateDraft activated,
      FxData.RateDraft published) {}

  public FxData.SessionActivation activation(AppUser actor, Long officeId, LocalDate date) {
    var s = state(actor, officeId, date);
    boolean usable = s.activated() != null;
    return new FxData.SessionActivation(
        s.status(),
        s.session() == null ? null : s.session().id(),
        s.session() == null ? null : s.session().startedAt().toInstant().toString(),
        date.toString(),
        s.published(),
        s.activated(),
        usable ? s.activated().purchaseRate() : null,
        usable ? s.activated().saleRate() : null,
        switch (s.status()) {
          case NO_SESSION, SESSION_EXPIRED, NOT_ACTIVATED, RESTART_REQUIRED -> true;
          case NOT_CONFIGURED, NO_PUBLISHED_RATE, CURRENT -> false;
        },
        usable ? s.activation().activatedAt().toInstant().toString() : null);
  }

  /**
   * The rate to trade with, or a domain error that says what is missing. A newer publication does
   * not invalidate it: the session keeps its rate until the teller signs in again.
   */
  public FxData.ActivatedRate require(AppUser actor, Long officeId, LocalDate date) {
    var s = state(actor, officeId, date);
    if (s.activated() == null) throw unavailable(s.status());
    return new FxData.ActivatedRate(
        s.activation().id(),
        s.session().id(),
        s.activated().id(),
        s.activated().version(),
        officeId,
        date,
        s.activated().baseCurrency(),
        s.activated().quoteCurrency(),
        s.activated().purchaseRate(),
        s.activated().saleRate(),
        s.activated().publishedAt(),
        s.activation().activatedAt().toInstant().toString());
  }

  private State state(AppUser actor, Long officeId, LocalDate date) {
    if (!tradingEnabled(revisions.currencies()))
      return new State(SessionStatus.NOT_CONFIGURED, null, null, null, null);
    var session = session(actor.getId());
    boolean today = session != null && session.businessDate().equals(date);
    var activation = today ? activation(session.id(), officeId) : null;
    // Read last, so a publication made meanwhile is reported as pending and never as activated.
    var published = revisions.latestPublished(officeId, date);
    SessionStatus status;
    if (published == null) status = SessionStatus.NO_PUBLISHED_RATE;
    else if (session == null) status = SessionStatus.NO_SESSION;
    else if (!today) status = SessionStatus.SESSION_EXPIRED;
    else if (activation == null) status = SessionStatus.NOT_ACTIVATED;
    else if (activation.rateId().equals(published.id())) status = SessionStatus.CURRENT;
    else status = SessionStatus.RESTART_REQUIRED;
    FxData.RateDraft activated = null;
    if (activation != null)
      activated =
          status == SessionStatus.CURRENT
              ? published
              : revisions.find(activation.rateId(), FxRateService.hierarchy(actor));
    return new State(status, session, activation, activated, published);
  }

  private Session session(Long userId) {
    var rows =
        jdbc.query(
            "SELECT id,business_date,started_at FROM m_fx_teller_session WHERE user_id=? ORDER BY"
                + " id DESC LIMIT 1",
            (rs, i) -> new Session(rs.getLong(1), rs.getDate(2).toLocalDate(), rs.getTimestamp(3)),
            userId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Activation activation(Long sessionId, Long officeId) {
    var rows =
        jdbc.query(
            "SELECT id,rate_id,activated_at FROM m_fx_session_rate WHERE session_id=? AND"
                + " office_id=?",
            (rs, i) -> new Activation(rs.getLong(1), rs.getLong(2), rs.getTimestamp(3)),
            sessionId,
            officeId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private static RuntimeException unavailable(SessionStatus status) {
    return switch (status) {
      case NOT_CONFIGURED ->
          invalid("currency.disabled", "USD and MXN must both be enabled for this tenant.");
      case NO_PUBLISHED_RATE ->
          invalid("rate.not.published", "No rate is published for this branch and business date.");
      case NO_SESSION -> invalid("session.required", "Sign in again to start a teller session.");
      case SESSION_EXPIRED ->
          invalid(
              "session.expired",
              "The teller session belongs to another business date. Sign in again.");
      case NOT_ACTIVATED, RESTART_REQUIRED, CURRENT ->
          invalid(
              "rate.not.activated",
              "A rate was published after this session started. Sign in again to use it.");
    };
  }
}
