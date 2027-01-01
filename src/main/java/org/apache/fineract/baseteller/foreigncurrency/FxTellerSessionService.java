/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxBranchActivations.ASSIGNED;
import static org.apache.fineract.baseteller.foreigncurrency.FxBranchActivations.DRAWERS;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Starts teller sessions. The latest sign-in of a user is the current session. It fixes, for each
 * branch where the user has a drawer that day, the published rate in force at that moment; nothing
 * changes it afterwards, so a newer rate is only used after signing in again.
 */
@Service
@RequiredArgsConstructor
public class FxTellerSessionService {
  private final JdbcTemplate jdbc;

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public void start(Long userId) {
    var key = new GeneratedKeyHolder();
    var businessDate = DateUtils.getBusinessLocalDate();
    jdbc.update(
        c -> {
          var s =
              c.prepareStatement(
                  "INSERT INTO m_fx_teller_session(user_id,business_date,started_at)"
                      + " VALUES(?,?,CURRENT_TIMESTAMP)",
                  new String[] {"id"});
          s.setLong(1, userId);
          s.setObject(2, businessDate);
          return s;
        },
        key);
    jdbc.update(
        "INSERT INTO m_fx_session_rate(session_id,office_id,business_date,rate_id,activated_at)"
            + " SELECT s.id,r.office_id,s.business_date,r.id,CURRENT_TIMESTAMP FROM"
            + " m_fx_teller_session s JOIN m_appuser u ON u.id=s.user_id JOIN m_office home ON"
            + " home.id=u.office_id JOIN m_fx_rate_draft r ON r.effective_date=s.business_date AND"
            + " r.status='PUBLISHED' AND r.base_currency='USD' AND r.quote_currency='MXN' JOIN"
            + " m_office o ON o.id=r.office_id WHERE s.id=? AND o.hierarchy LIKE"
            + " CONCAT(home.hierarchy,'%') AND NOT EXISTS(SELECT 1 FROM m_fx_rate_draft n WHERE"
            + " n.status='PUBLISHED' AND n.office_id=r.office_id AND"
            + " n.effective_date=r.effective_date AND n.base_currency=r.base_currency AND"
            + " n.quote_currency=r.quote_currency AND n.version>r.version) AND r.office_id"
            + " IN(SELECT t.office_id FROM m_appuser u"
            + DRAWERS
            + " WHERE u.id=s.user_id AND"
            + ASSIGNED
            + ")",
        key.getKey().longValue());
  }
}
