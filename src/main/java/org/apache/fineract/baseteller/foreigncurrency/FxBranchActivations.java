/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.foreigncurrency.FxData.BranchStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Compares the current teller sessions of each branch with its latest published revision. A session
 * counts from its sign-in until the business day ends, the same user signs in again or its drawer
 * is closed, because Basic authentication does not tell the server about a sign-out.
 */
@Component
@RequiredArgsConstructor
class FxBranchActivations {
  /** Joins the drawers {@code c} of user {@code u} with their teller and staff records. */
  static final String DRAWERS =
      " JOIN m_cashiers c ON c.staff_id=u.staff_id JOIN m_tellers t ON t.id=c.teller_id"
          + " JOIN m_staff f ON f.id=c.staff_id";

  /** Keeps the drawers assigned on the business date of session {@code s}, funded or not. */
  static final String ASSIGNED =
      " f.is_active=true AND t.state=300"
          + " AND (t.valid_from IS NULL OR t.valid_from<=s.business_date)"
          + " AND (t.valid_to IS NULL OR t.valid_to>=s.business_date)"
          + " AND (c.start_date IS NULL OR c.start_date<=s.business_date)"
          + " AND (c.end_date IS NULL OR c.end_date>=s.business_date)";

  private final JdbcTemplate jdbc;
  private final FxRateRevisions revisions;

  private record Session(Long officeId, Long rateId, Timestamp activatedAt) {}

  List<FxData.BranchActivation> of(List<FxData.Branch> branches, String hierarchy, LocalDate date) {
    var sessions = sessions(hierarchy, date).stream().collect(groupingBy(Session::officeId));
    var published =
        revisions.latestPublished(hierarchy, date).stream()
            .collect(toMap(FxData.RateDraft::officeId, Function.identity()));
    return branches.stream()
        .map(
            branch ->
                activation(
                    branch,
                    date,
                    published.get(branch.id()),
                    sessions.getOrDefault(branch.id(), List.of())))
        .toList();
  }

  private static FxData.BranchActivation activation(
      FxData.Branch branch, LocalDate date, FxData.RateDraft published, List<Session> sessions) {
    var current =
        published == null
            ? List.<Session>of()
            : sessions.stream().filter(s -> Objects.equals(s.rateId(), published.id())).toList();
    int pending = published == null ? 0 : sessions.size() - current.size();
    BranchStatus status;
    if (published == null) status = BranchStatus.NO_PUBLISHED_RATE;
    else if (sessions.isEmpty()) status = BranchStatus.NO_ACTIVE_SESSION;
    else status = pending > 0 ? BranchStatus.RESTART_PENDING : BranchStatus.SYNCHRONIZED;
    return new FxData.BranchActivation(
        branch.id(),
        branch.name(),
        date.toString(),
        published,
        status,
        sessions.size(),
        pending,
        pending > 0,
        current.stream()
            .map(Session::activatedAt)
            .max(Comparator.naturalOrder())
            .map(at -> at.toInstant().toString())
            .orElse(null));
  }

  private List<Session> sessions(String hierarchy, LocalDate date) {
    return jdbc.query(
        "SELECT DISTINCT s.id,t.office_id,a.rate_id,a.activated_at FROM m_fx_teller_session s JOIN"
            + " m_appuser u ON u.id=s.user_id"
            + DRAWERS
            + " JOIN m_office o ON o.id=t.office_id LEFT JOIN m_fx_session_rate a ON"
            + " a.session_id=s.id AND a.office_id=t.office_id WHERE s.business_date=? AND"
            + " o.hierarchy LIKE ? AND u.enabled=true AND u.is_deleted=false AND NOT EXISTS(SELECT"
            + " 1 FROM m_fx_teller_session n WHERE n.user_id=s.user_id AND n.id>s.id) AND NOT"
            + " EXISTS(SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_id=c.id AND"
            + " r.business_date=s.business_date) AND"
            + ASSIGNED,
        (rs, i) -> new Session(rs.getLong(2), rs.getObject(3, Long.class), rs.getTimestamp(4)),
        date,
        hierarchy);
  }
}
