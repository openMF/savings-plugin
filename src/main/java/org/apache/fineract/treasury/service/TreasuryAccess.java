/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/**
 * Permission, tenant and office checks. They run inside every service, so that jobs and direct Java
 * callers are held to the same rules as an API.
 */
@Component
@RequiredArgsConstructor
public class TreasuryAccess {
  public static final String READ = "READ_TREASURY";
  public static final String EXPORT_REPORT = "EXPORT_TREASURY_REPORT";
  public static final String CREATE_TRANSACTION = "CREATE_TREASURY_TRANSACTION";
  public static final String CLASSIFY_TRANSACTION = "CLASSIFY_TREASURY_TRANSACTION";
  public static final String RECONCILE_TRANSACTION = "RECONCILE_TREASURY_TRANSACTION";
  public static final String CREATE_BATCH = "CREATE_TREASURY_BATCH";
  public static final String APPROVE_BATCH = "APPROVE_TREASURY_BATCH";
  public static final String APPROVE_EXCEPTION = "APPROVE_TREASURY_EXCEPTION";
  public static final String PROCESS_BATCH = "PROCESS_TREASURY_BATCH";
  public static final String UPDATE_CONFIGURATION = "UPDATE_TREASURY_CONFIGURATION";
  public static final String APPROVE_CONFIGURATION = "APPROVE_TREASURY_CONFIGURATION";
  public static final String EXECUTE_PROCESSING = "EXECUTE_TREASURY_PROCESSING";
  public static final String RECOVER_PROCESSING = "RECOVER_TREASURY_PROCESSING";
  public static final String RECEIVE_STP = "RECEIVE_TREASURY_STP";

  /** Restricts rows of a table aliased {@code x} to the user's office and those below it. */
  static final String VISIBLE =
      " EXISTS (SELECT 1 FROM m_office o WHERE o.id = x.office_id AND o.hierarchy LIKE ?)";

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;

  long authorize(String permission) {
    var user = user();
    user.validateHasPermissionTo(permission);
    return user.getId();
  }

  /** Whether the user holds a permission, decided exactly as {@link #authorize} would. */
  boolean can(String permission) {
    try {
      authorize(permission);
      return true;
    } catch (NoAuthorizationException e) {
      return false;
    }
  }

  long actor() {
    return user().getId();
  }

  long officeId() {
    return user().getOffice().getId();
  }

  /** Argument for {@link #VISIBLE}. */
  String hierarchy() {
    return user().getOffice().getHierarchy() + "%";
  }

  /**
   * Requires the permission and a user of the head office. The jobs work for the whole institution,
   * so what they did, and starting or correcting them, does not belong to one branch.
   */
  long authorizeInstitution(String permission) {
    long user = authorize(permission);
    if (!".".equals(user().getOffice().getHierarchy()))
      throw TreasuryErrors.refused(
          "head.office.required", "Treasury processing is available to head office users only.");
    return user;
  }

  /** Whether the user belongs to the head office, which sees what belongs to no branch. */
  boolean isInstitution() {
    return ".".equals(user().getOffice().getHierarchy());
  }

  void requireOffice(long officeId) {
    if (jdbc.queryForList(
            "SELECT id FROM m_office WHERE id = ? AND hierarchy LIKE ?",
            Long.class,
            officeId,
            hierarchy())
        .isEmpty()) throw new TreasuryErrors.NotFound("office", officeId);
  }

  /** Office of a visible client. */
  long clientOffice(long clientId) {
    return first(
        jdbc.queryForList(
            "SELECT x.office_id FROM m_client x WHERE x.id = ? AND" + VISIBLE,
            Long.class,
            clientId,
            hierarchy()),
        "client",
        clientId);
  }

  /** Requires that the native loan belongs to the client and is kept in the same currency. */
  void requireLoan(long loanId, long clientId, String currencyCode) {
    String currency =
        first(
            jdbc.queryForList(
                "SELECT currency_code FROM m_loan WHERE id = ? AND client_id = ?",
                String.class,
                loanId,
                clientId),
            "loan of this client",
            loanId);
    if (!currency.equals(currencyCode))
      throw TreasuryErrors.invalid("currencyCode", "The loan is kept in " + currency + ".");
  }

  /** Decimal places of a currency enabled for the organisation, or null. */
  Integer currencyDigits(String code) {
    var digits =
        jdbc.queryForList(
            "SELECT decimal_places FROM m_organisation_currency WHERE code = ?",
            Integer.class,
            code);
    return digits.isEmpty() ? null : digits.getFirst();
  }

  static LocalDate today() {
    return ThreadLocalContextUtil.getBusinessDate();
  }

  static LocalDateTime now() {
    return DateUtils.getAuditLocalDateTime().truncatedTo(ChronoUnit.MICROS);
  }

  private AppUser user() {
    var user = security.authenticatedUser();
    if (ThreadLocalContextUtil.getTenant() == null)
      throw new AccessDeniedException("Authenticated tenant required.");
    if (user.getOffice() == null || user.getOffice().getHierarchy() == null)
      throw new AccessDeniedException("An office-scoped user is required.");
    return user;
  }

  private static <T> T first(List<T> rows, String resource, Object id) {
    if (rows.isEmpty()) throw new TreasuryErrors.NotFound(resource, id);
    return rows.getFirst();
  }
}
