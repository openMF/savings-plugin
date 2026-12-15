/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.notification.data.NotificationData;
import org.apache.fineract.notification.service.UserNotificationService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Notifies authorized users once about each expired or expiring identification and each revoked
 * power of attorney of an active legal figure. Reads derive statuses on their own; this monitor
 * only decides whom to tell, and the alert ledger's unique key decides whether to tell them again.
 */
@Service
@Slf4j
class LegalFigureDocumentMonitor {
  static final String RECIPIENT_PERMISSION = "NOTIFY_LEGALFIGUREDOCUMENT";
  static final String ACTION = "legalFigureDocumentAlert";
  static final int CONDITION_LIMIT = 200;
  static final int RECIPIENT_LIMIT = 500;
  static final int NAMES_SHOWN = 3;

  private final JdbcTemplate jdbc;
  private final UserNotificationService notifications;
  private final FineractProperties properties;
  private final TransactionTemplate perCompany;

  LegalFigureDocumentMonitor(
      JdbcTemplate jdbc,
      UserNotificationService notifications,
      FineractProperties properties,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.notifications = notifications;
    this.properties = properties;
    // Ledger rows and the notification commit together, on the native JPA manager that owns the
    // notification tables.
    this.perCompany = new TransactionTemplate(transactions);
    this.perCompany.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  record Condition(
      long companyId,
      long figureId,
      String displayName,
      LegalFigureDocuments.Type type,
      LegalFigureDocuments.Status status,
      LocalDate referenceDate) {}

  /** Outcome of one company page. {@code cursor} is the last company examined. */
  record Page(
      int companies, int alerts, int notified, int withoutRecipients, int skipped, Long cursor) {}

  boolean enabled() {
    return properties.getNotification().getUserNotificationSystem().isEnabled();
  }

  /** Processes the next {@code batch} companies with unalerted conditions after {@code after}. */
  Page run(LocalDate today, long after, int batch, long actorId) {
    List<Long> companies =
        jdbc.queryForList(
            "SELECT DISTINCT company_client_id FROM ("
                + pending("c.company_client_id > ?")
                + ") pending ORDER BY company_client_id LIMIT ?",
            Long.class,
            parameters(today, after, batch));
    int alerts = 0;
    int notified = 0;
    int withoutRecipients = 0;
    int skipped = 0;
    for (long company : companies) {
      try {
        // A company with more conditions than one notification carries is notified in chunks,
        // each committed with its ledger rows, until none of its conditions is left.
        int companyAlerts = 0;
        int sent;
        do {
          Integer chunk = perCompany.execute(status -> notifyCompany(company, today, actorId));
          sent = chunk == null ? -1 : chunk;
          companyAlerts += Math.max(sent, 0);
        } while (sent == CONDITION_LIMIT);
        if (companyAlerts > 0) {
          alerts += companyAlerts;
          notified++;
        } else if (sent < 0) {
          withoutRecipients++;
        }
      } catch (DataIntegrityViolationException ex) {
        // Another scheduler instance claimed the same conditions first and has notified them.
        skipped++;
        log.info("Legal figure document alerts for company {} were already claimed.", company);
      }
    }
    return new Page(
        companies.size(),
        alerts,
        notified,
        withoutRecipients,
        skipped,
        companies.isEmpty() ? null : companies.getLast());
  }

  /** Returns the number of conditions notified, or -1 when the company has no recipient. */
  private int notifyCompany(long companyId, LocalDate today, long actorId) {
    List<Condition> conditions =
        jdbc.query(
            pending("c.company_client_id = ?")
                + " ORDER BY c.figure_id, c.document_type, c.reference_date LIMIT ?",
            (rs, n) ->
                new Condition(
                    rs.getLong("company_client_id"),
                    rs.getLong("figure_id"),
                    rs.getString("display_name"),
                    LegalFigureDocuments.Type.valueOf(rs.getString("document_type")),
                    LegalFigureDocuments.Status.valueOf(rs.getString("status")),
                    rs.getObject("reference_date", LocalDate.class)),
            parameters(today, companyId, CONDITION_LIMIT));
    if (conditions.isEmpty()) {
      return 0;
    }
    var company =
        jdbc.queryForMap(
            """
            SELECT c.display_name, o.hierarchy FROM m_client c JOIN m_office o ON o.id = c.office_id
            WHERE c.id = ?
            """,
            companyId);
    Set<Long> recipients = new HashSet<>(recipients((String) company.get("hierarchy"), actorId));
    if (recipients.isEmpty()) {
      // Nothing is recorded, so the conditions are notified once a recipient is configured.
      return -1;
    }
    Timestamp now = Timestamp.from(DateUtils.getAuditOffsetDateTime().toInstant());
    for (Condition condition : conditions) {
      jdbc.update(
          """
          INSERT INTO m_legal_figure_document_alert
            (figure_id, company_client_id, document_type, status, reference_date, business_date,
             recipient_count, created_on)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?)
          """,
          condition.figureId(),
          companyId,
          condition.type().name(),
          condition.status().name(),
          Date.valueOf(condition.referenceDate()),
          Date.valueOf(today),
          recipients.size(),
          now);
    }
    notifications.notifyUsers(
        new NotificationData()
            .setObjectType("client")
            .setObjectId(companyId)
            .setAction(ACTION)
            .setActorId(actorId)
            .setContent(content((String) company.get("display_name"), conditions))
            .setRead(false)
            .setSystemGenerated(true)
            .setUserIds(recipients));
    return conditions.size();
  }

  /**
   * Enabled staff users in the company's office or an ancestor office whose active roles grant both
   * the alert permission and legal figure read access. The alert permission is never implied by
   * ALL_FUNCTIONS, so nobody is notified until a role opts in. The job's own user is excluded.
   */
  List<Long> recipients(String companyHierarchy, long actorId) {
    var parameters =
        new MapSqlParameterSource()
            .addValue("actor", actorId)
            .addValue("offices", ancestors(companyHierarchy))
            .addValue("permission", RECIPIENT_PERMISSION)
            .addValue("limit", RECIPIENT_LIMIT);
    return new NamedParameterJdbcTemplate(jdbc)
        .queryForList(
            """
        SELECT u.id FROM m_appuser u JOIN m_office uo ON uo.id = u.office_id
        WHERE u.is_deleted = false AND u.enabled = true
          AND u.id <> :actor AND uo.hierarchy IN (:offices)
          AND EXISTS (SELECT 1 FROM m_appuser_role ur
            JOIN m_role r ON r.id = ur.role_id AND r.is_disabled = false
            JOIN m_role_permission rp ON rp.role_id = r.id
            JOIN m_permission p ON p.id = rp.permission_id
            WHERE ur.appuser_id = u.id AND p.code = :permission)
          AND EXISTS (SELECT 1 FROM m_appuser_role ur
            JOIN m_role r ON r.id = ur.role_id AND r.is_disabled = false
            JOIN m_role_permission rp ON rp.role_id = r.id
            JOIN m_permission p ON p.id = rp.permission_id
            WHERE ur.appuser_id = u.id
              AND p.code IN ('READ_LEGALFIGURE', 'ALL_FUNCTIONS_READ', 'ALL_FUNCTIONS'))
        ORDER BY u.id LIMIT :limit
        """,
            parameters,
            Long.class);
  }

  /** The office hierarchy and each ancestor's, e.g. ".1.4." gives ".", ".1." and ".1.4.". */
  static List<String> ancestors(String hierarchy) {
    List<String> offices = new ArrayList<>();
    for (int i = hierarchy.indexOf('.'); i >= 0; i = hierarchy.indexOf('.', i + 1)) {
      offices.add(hierarchy.substring(0, i + 1));
    }
    return offices;
  }

  /**
   * Counts per condition and the first few figure names: enough to find the figures on the
   * company's legal figure list, and no identification number or other identifier.
   */
  static String content(String companyName, List<Condition> conditions) {
    Map<String, Integer> counts = new TreeMap<>();
    Set<String> names = new LinkedHashSet<>();
    for (Condition condition : conditions) {
      counts.merge(label(condition), 1, Integer::sum);
      names.add(condition.displayName());
    }
    List<String> parts = new ArrayList<>();
    counts.forEach((label, count) -> parts.add(count + " " + label));
    List<String> shown = names.stream().limit(NAMES_SHOWN).toList();
    String figures = String.join(", ", shown);
    if (names.size() > shown.size()) {
      figures += " and " + (names.size() - shown.size()) + " more";
    }
    return "Legal figure documents of "
        + companyName
        + " need review: "
        + String.join(", ", parts)
        + ". Figures: "
        + figures
        + ".";
  }

  private static String label(Condition condition) {
    if (condition.type() == LegalFigureDocuments.Type.POWER_OF_ATTORNEY) {
      return "revoked power(s) of attorney";
    }
    return condition.status() == LegalFigureDocuments.Status.EXPIRED
        ? "expired identification(s)"
        : "identification(s) expiring within " + LegalFigureDocuments.WARNING_DAYS + " days";
  }

  /** Unalerted conditions of active figures; {@code scope} filters on the company column. */
  private static String pending(String scope) {
    return """
        SELECT c.* FROM (
          SELECT f.company_client_id, f.id AS figure_id, %1$s AS display_name,
            'IDENTIFICATION' AS document_type,
            CASE WHEN i.expiry_date < ? THEN 'EXPIRED' ELSE 'EXPIRING' END AS status,
            i.expiry_date AS reference_date
          FROM m_legal_figure_identification i
          JOIN m_client_legal_figure f ON f.id = i.figure_id AND f.status = 'ACTIVE'
          WHERE i.expiry_date <= ?
          UNION ALL
          SELECT f.company_client_id, f.id, %1$s, 'POWER_OF_ATTORNEY', 'REVOKED', p.revoked_on
          FROM m_legal_figure_power_of_attorney p
          JOIN m_client_legal_figure f ON f.id = p.figure_id AND f.status = 'ACTIVE'
          WHERE p.status = 'REVOKED'
        ) c
        WHERE %2$s AND NOT EXISTS (
          SELECT 1 FROM m_legal_figure_document_alert a
          WHERE a.figure_id = c.figure_id AND a.document_type = c.document_type
            AND a.status = c.status AND a.reference_date = c.reference_date)
        """
        .formatted(LegalFigureReadRepository.NAME, scope);
  }

  private static Object[] parameters(LocalDate today, long scope, int limit) {
    return new Object[] {
      Date.valueOf(today),
      Date.valueOf(today.plusDays(LegalFigureDocuments.WARNING_DAYS)),
      scope,
      limit
    };
  }
}
