/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.organisation.teller.data.CashierData;
import org.apache.fineract.organisation.teller.domain.TellerStatus;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Resolves only the authenticated operator's current credit-payment assignment. */
@Component
@RequiredArgsConstructor
public class CreditPaymentCashierResolver {

  private final JdbcTemplate jdbc;

  public CashierData resolve(final AppUser user) {
    // Read the current associations as well as the principal: cached authentication must not
    // authorize a new payment after an administrator changes the operator's staff or office.
    final List<Identity> identities =
        jdbc.query(
            """
            SELECT u.staff_id,o.id office_id,s.office_id staff_office_id,s.is_active
            FROM m_appuser u LEFT JOIN m_office o ON o.id=u.office_id
            LEFT JOIN m_staff s ON s.id=u.staff_id WHERE u.id=? AND u.is_deleted=false
            """,
            (rs, row) ->
                new Identity(
                    rs.getObject("staff_id", Long.class),
                    rs.getObject("office_id", Long.class),
                    rs.getObject("staff_office_id", Long.class),
                    rs.getBoolean("is_active")),
            user.getId());
    if (identities.isEmpty()) throw changed();
    final Identity identity = identities.get(0);
    if (identity.staffId() == null) {
      // Retain the original code for the reported missing-staff case.
      throw invalid(
          "cashier.context.required",
          "Authenticated user has no staff association. Ask an administrator to link the correct"
              + " staff member in User administration, then sign in again.");
    }
    if (identity.officeId() == null || user.getOffice() == null) {
      throw invalid(
          "cashier.office.required",
          "Authenticated user has no valid office association. Ask an administrator to set the"
              + " user's office, then sign in again.");
    }
    if (!Objects.equals(identity.staffId(), user.getStaffId())
        || !Objects.equals(identity.officeId(), user.getOffice().getId())) throw changed();
    if (!identity.active()) {
      throw invalid(
          "cashier.staff.inactive",
          "Linked staff is inactive. Ask an administrator to review staff eligibility.");
    }
    if (!identity.officeId().equals(identity.staffOfficeId())) {
      throw invalid(
          "cashier.office.mismatch",
          "Linked staff and user offices differ. Ask an administrator to correct the staff and user"
              + " office associations, then sign in again.");
    }
    final LocalDate date = DateUtils.getBusinessLocalDate();
    // Native getTellers ignores officeId and getCashiersForTeller ignores its date arguments.
    // Use the same native relationships with explicit office, status, date and shift predicates.
    final List<CashierData> cashiers =
        jdbc.query(
            """
            SELECT c.id,c.teller_id FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id
            WHERE c.staff_id=? AND t.office_id=? AND t.state=?
            AND (t.valid_from IS NULL OR t.valid_from<=?) AND (t.valid_to IS NULL OR t.valid_to>=?)
            AND (c.start_date IS NULL OR c.start_date<=?) AND (c.end_date IS NULL OR c.end_date>=?)
            AND (c.full_day=true OR (c.full_day=false
              AND CAST(? AS time) BETWEEN CAST(c.start_time AS time) AND CAST(c.end_time AS time)))
            ORDER BY c.id LIMIT 2
            """,
            (rs, row) ->
                new CashierData()
                    .setId(rs.getLong("id"))
                    .setTellerId(rs.getLong("teller_id"))
                    .setOfficeId(identity.officeId())
                    .setStaffId(identity.staffId()),
            identity.staffId(),
            identity.officeId(),
            TellerStatus.ACTIVE.getValue(),
            date,
            date,
            date,
            date,
            DateUtils.getLocalDateTimeOfTenant().toLocalTime());
    if (cashiers.isEmpty()) {
      throw invalid(
          "cashier.not.allocated",
          "No eligible cashier allocation exists in the user's office for the tenant business date"
              + " and current shift. Ask an administrator to review teller status, validity dates"
              + " and cashier assignment.");
    }
    if (cashiers.size() > 1) {
      throw invalid(
          "cashier.allocation.ambiguous",
          "Multiple eligible cashier allocations exist. Ask an administrator to remove overlapping"
              + " assignments, then refresh context.");
    }
    return cashiers.get(0);
  }

  private static GeneralPlatformDomainRuleException changed() {
    return invalid(
        "cashier.context.changed",
        "Authenticated user associations have changed or are unavailable. Sign in again; ask an"
            + " administrator to review the user if the problem persists.");
  }

  private static GeneralPlatformDomainRuleException invalid(
      final String code, final String message) {
    return new GeneralPlatformDomainRuleException(
        "error.msg.base.teller.credit.payment." + code, message);
  }

  private record Identity(Long staffId, Long officeId, Long staffOfficeId, boolean active) {}
}
