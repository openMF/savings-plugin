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
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.ConsultationCategory;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileResource;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.domain.Role;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only log of the queries of enrollment, deposit account and credit application files made
 * through Mifos. It never holds document contents or personal data of the client.
 *
 * <p>The same Opportunity may have an enrollment file and a credit file, so the rows of credit
 * applications have their own scope and neither list shows the queries of the other file.
 */
@Component
@RequiredArgsConstructor
public class EnrollmentFileAccessLog {

  static final int MAX_ENTRIES = 50;

  private static final String CREDIT_APPLICATION = "CREDIT_APPLICATION";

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
    insert(
        user, null, applicationId, clientId, savingsAccountId, null, resource, Consultation.NONE);
    return savingsAccountId == null
        ? latest(
            "client_id = ? AND application_id = ? AND file_scope IS NULL"
                + " AND savings_account_id IS NULL",
            clientId,
            applicationId)
        : latest(
            "client_id = ? AND application_id = ? AND file_scope IS NULL"
                + " AND savings_account_id = ?",
            clientId,
            applicationId,
            savingsAccountId);
  }

  /**
   * As {@link #record}, for the file of one credit application. clientId and loanId are null while
   * the prospect does not exist in Mifos X. The list keeps the queries made before that client
   * existed, but never those made while the Application ID belonged to another client.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<AccessData> recordCreditApplication(
      AppUser user,
      String applicationId,
      Long clientId,
      Long loanId,
      FileResource resource,
      Consultation consultation) {
    insert(user, CREDIT_APPLICATION, applicationId, clientId, null, loanId, resource, consultation);
    return clientId == null
        ? latest(
            "application_id = ? AND file_scope = ? AND client_id IS NULL",
            applicationId,
            CREDIT_APPLICATION)
        : latest(
            "application_id = ? AND file_scope = ? AND (client_id IS NULL OR client_id = ?)",
            applicationId,
            CREDIT_APPLICATION,
            clientId);
  }

  /** How many times each credit file was opened for this category, over the whole log. */
  public List<CreditConsultations> countCreditConsultations(ConsultationCategory category) {
    return jdbc.query(
        "SELECT application_id, loan_id, COUNT(*) AS consultations FROM m_enrollment_file_access"
            + " WHERE consultation_category = ? AND file_scope = ?"
            + " GROUP BY application_id, loan_id",
        (rs, row) ->
            new CreditConsultations(
                rs.getString("application_id"),
                rs.getObject("loan_id") == null ? null : rs.getLong("loan_id"),
                rs.getLong("consultations")),
        category.name(),
        CREDIT_APPLICATION);
  }

  private void insert(
      AppUser user,
      String scope,
      String applicationId,
      Long clientId,
      Long savingsAccountId,
      Long loanId,
      FileResource resource,
      Consultation consultation) {
    jdbc.update(
        "INSERT INTO m_enrollment_file_access"
            + " (file_scope, client_id, savings_account_id, loan_id, application_id, appuser_id,"
            + " user_name, role_names, resource, accessed_at_utc, consultation_category,"
            + " consultation_reason, request_reference)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        scope,
        clientId,
        savingsAccountId,
        loanId,
        applicationId,
        user.getId(),
        user.getDisplayName(),
        user.getRoles().stream().map(Role::getName).sorted().collect(Collectors.joining(", ")),
        resource.name(),
        DateUtils.getAuditLocalDateTime().truncatedTo(ChronoUnit.MICROS),
        consultation.category() == null ? null : consultation.category().name(),
        consultation.reason(),
        consultation.requestReference());
  }

  private List<AccessData> latest(String condition, Object... parameters) {
    return jdbc.query(
        "SELECT user_name, role_names, resource, accessed_at_utc, consultation_category,"
            + " consultation_reason, request_reference FROM m_enrollment_file_access WHERE "
            + condition
            + " ORDER BY id DESC LIMIT "
            + MAX_ENTRIES,
        (rs, row) -> {
          final String category = rs.getString("consultation_category");
          return new AccessData(
              rs.getObject("accessed_at_utc", LocalDateTime.class)
                  .toInstant(ZoneOffset.UTC)
                  .toString(),
              rs.getString("user_name"),
              rs.getString("role_names"),
              FileResource.valueOf(rs.getString("resource")),
              category == null ? null : ConsultationCategory.valueOf(category),
              rs.getString("consultation_reason"),
              rs.getString("request_reference"));
        },
        parameters);
  }

  /**
   * What the user declared when opening the file. It proves that somebody consulted it, not that a
   * request of the CNBV was fulfilled.
   */
  public record Consultation(
      ConsultationCategory category, String reason, String requestReference) {

    public static final Consultation NONE = new Consultation(null, null, null);
  }

  /** loanId is null for the consultations made before the application had a loan. */
  public record CreditConsultations(String applicationId, Long loanId, long count) {}
}
