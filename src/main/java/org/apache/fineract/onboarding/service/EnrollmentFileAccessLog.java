/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.AccessData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileResource;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.domain.Role;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only log of the queries of enrollment files made through Mifos. It never holds document
 * contents or personal data of the client.
 */
@Component
@RequiredArgsConstructor
class EnrollmentFileAccessLog {

  static final int MAX_ENTRIES = 50;

  private final JdbcTemplate jdbc;

  /**
   * Logs this access and returns the latest ones to the same file, newest first and including this
   * one. savingsAccountId is null for the enrollment file of the client; the accesses to the file
   * of a deposit account are listed only for that account. The caller must not return the file when
   * this fails.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<AccessData> record(
      AppUser user,
      Long clientId,
      Long savingsAccountId,
      String applicationId,
      FileResource resource) {
    jdbc.update(
        "INSERT INTO m_enrollment_file_access"
            + " (client_id, savings_account_id, application_id, appuser_id, user_name, role_names,"
            + " resource, accessed_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        clientId,
        savingsAccountId,
        applicationId,
        user.getId(),
        user.getDisplayName(),
        user.getRoles().stream().map(Role::getName).sorted().collect(Collectors.joining(", ")),
        resource.name(),
        DateUtils.getAuditLocalDateTime().truncatedTo(ChronoUnit.MICROS));
    return jdbc.query(
        "SELECT user_name, role_names, resource, accessed_at_utc FROM m_enrollment_file_access"
            + " WHERE client_id = ? AND application_id = ? AND "
            + (savingsAccountId == null ? "savings_account_id IS NULL" : "savings_account_id = ?")
            + " ORDER BY id DESC LIMIT "
            + MAX_ENTRIES,
        (rs, row) ->
            new AccessData(
                rs.getObject("accessed_at_utc", LocalDateTime.class)
                    .toInstant(ZoneOffset.UTC)
                    .toString(),
                rs.getString("user_name"),
                rs.getString("role_names"),
                FileResource.valueOf(rs.getString("resource"))),
        savingsAccountId == null
            ? new Object[] {clientId, applicationId}
            : new Object[] {clientId, applicationId, savingsAccountId});
  }
}
