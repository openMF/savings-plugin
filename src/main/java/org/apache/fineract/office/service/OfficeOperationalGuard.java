/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.aopalliance.intercept.MethodInvocation;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanDisbursalBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.api.OfficeDisabledException;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Checks the posting office inside the same transaction as the financial write. */
@Component
@Lazy(false)
@RequiredArgsConstructor
public class OfficeOperationalGuard {

  private final BusinessEventNotifierService events;
  private final JdbcTemplate jdbc;
  private final PlatformSecurityContext context;

  @PostConstruct
  void register() {
    events.addPreBusinessEventListener(
        LoanDisbursalBusinessEvent.class, event -> requireActive(jdbc, event.get().getOfficeId()));
  }

  @Transactional
  public Object guardNativeCashMovement(MethodInvocation call) throws Throwable {
    Object[] arguments = call.getArguments();
    Long cashierId = (Long) arguments[0];
    var command = (JsonCommand) arguments[1];
    String hierarchy = context.authenticatedUser().getOffice().getHierarchy();
    var offices =
        jdbc.queryForList(
            """
            SELECT o.id FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id
            JOIN m_office o ON o.id=t.office_id
            WHERE c.id=? AND t.id=? AND o.hierarchy LIKE ?
            """,
            Long.class,
            cashierId,
            command.entityId(),
            hierarchy + "%");
    // Native Fineract retains responsibility for rejecting an unknown or out-of-scope cashier.
    if (!offices.isEmpty()) {
      // Use the same custody boundary as plugin closings before reading or posting drawer cash.
      jdbc.queryForObject("SELECT id FROM m_cash_exchange_mutex WHERE id=1 FOR UPDATE", Long.class);
      requireActive(jdbc, offices.getFirst());
    }
    return call.proceed();
  }

  public static void requireActive(JdbcTemplate jdbc, long officeId) {
    lockPosting(jdbc, officeId);
    // With a fixed snapshot, a status change can hide the new profile or its new status.
    // A locking read of the office version makes PostgreSQL reject that stale snapshot.
    jdbc.query(
        """
        SELECT id FROM m_office WHERE id=?
          AND current_setting('transaction_isolation') IN ('repeatable read', 'serializable')
        FOR SHARE
        """,
        rs -> null,
        officeId);
    checkStatus(jdbc, officeId);
  }

  public static void lockPosting(JdbcTemplate jdbc, long officeId) {
    // Shared posting locks permit concurrent transactions but fence a branch status change.
    jdbc.query(
        "SELECT pg_advisory_xact_lock_shared(hashtextextended('office-operational:' || ?, 0))",
        rs -> null,
        Long.toString(officeId));
  }

  public static void checkStatus(JdbcTemplate jdbc, long officeId) {
    if (isDisabled(jdbc, officeId)) {
      throw new OfficeDisabledException(officeId);
    }
  }

  /** Returns the office status visible to the current transaction. */
  public static boolean isDisabled(JdbcTemplate jdbc, long officeId) {
    return !jdbc.queryForList(
            "SELECT office_id FROM m_office_operational_profile WHERE office_id=? AND"
                + " status='DISABLED'",
            Long.class,
            officeId)
        .isEmpty();
  }

  static void lockStatusChange(JdbcTemplate jdbc, long officeId) {
    jdbc.query(
        "SELECT pg_advisory_xact_lock(hashtextextended('office-operational:' || ?, 0))",
        rs -> null,
        Long.toString(officeId));
  }
}
