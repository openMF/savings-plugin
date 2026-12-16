/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import java.util.HashSet;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.classification.RiskLevel;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.notification.data.NotificationData;
import org.apache.fineract.notification.service.UserNotificationService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The committed history row is also the delivery record for the native event and notification. */
@Component
@Slf4j
class RiskChangePublisher {
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final BusinessEventNotifierService events;
  private final UserNotificationService notifications;
  private final PlatformSecurityContext security;
  private final FineractProperties properties;

  RiskChangePublisher(
      JdbcTemplate jdbc,
      @Qualifier("transactionManager") PlatformTransactionManager manager,
      BusinessEventNotifierService events,
      UserNotificationService notifications,
      PlatformSecurityContext security,
      FineractProperties properties) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.events = events;
    this.notifications = notifications;
    this.security = security;
    this.properties = properties;
  }

  void publishAfterCommit(long history) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              publish(history);
            } catch (RuntimeException ex) {
              log.warn("Client risk delivery queued for retry ({})", ex.getClass().getSimpleName());
            }
          }
        });
  }

  List<Long> pending(int limit) {
    return jdbc.queryForList(
        """
        SELECT id FROM m_client_risk_profile_history WHERE published_on IS NULL ORDER BY id LIMIT ?
        """,
        Long.class,
        limit);
  }

  void publish(long id) {
    transactions.executeWithoutResult(
        status -> {
          var changes =
              jdbc.query(
                  """
          SELECT client_id, office_id, previous_risk, overall_risk
          FROM m_client_risk_profile_history WHERE id = ? AND published_on IS NULL FOR UPDATE
          """,
                  (rs, row) ->
                      new ClientRiskLevelChangedBusinessEvent.Change(
                          rs.getLong(1),
                          rs.getLong(2),
                          id,
                          ClientRiskService.level(rs.getString(3)),
                          ClientRiskService.level(rs.getString(4))),
                  id);
          if (changes.isEmpty()) {
            return;
          }
          var change = changes.getFirst();
          if (change.overallRisk() == RiskLevel.HIGH
              && properties.getNotification().getUserNotificationSystem().isEnabled()) {
            notifyCompliance(change.clientId());
          }
          events.notifyPostBusinessEvent(new ClientRiskLevelChangedBusinessEvent(change));
          jdbc.update(
              "UPDATE m_client_risk_profile_history SET published_on = ? WHERE id = ?",
              EconomicActivityRepository.now(),
              id);
        });
  }

  private void notifyCompliance(long client) {
    var recipients =
        jdbc.queryForList(
            """
        SELECT u.id FROM m_appuser u JOIN m_office uo ON uo.id = u.office_id
        JOIN m_client c ON c.id = ? JOIN m_office co ON co.id = c.office_id
        WHERE u.is_deleted = false AND u.enabled = true AND co.hierarchy LIKE CONCAT(uo.hierarchy, '%')
          AND EXISTS (SELECT 1 FROM m_appuser_role ur
            JOIN m_role r ON r.id = ur.role_id AND r.is_disabled = false
            JOIN m_role_permission rp ON rp.role_id = r.id JOIN m_permission p ON p.id = rp.permission_id
            WHERE ur.appuser_id = u.id AND p.code = 'NOTIFY_CLIENTRISKHIGH')
          AND EXISTS (SELECT 1 FROM m_appuser_role ur
            JOIN m_role r ON r.id = ur.role_id AND r.is_disabled = false
            JOIN m_role_permission rp ON rp.role_id = r.id JOIN m_permission p ON p.id = rp.permission_id
            WHERE ur.appuser_id = u.id AND p.code IN ('READ_CLIENTECONOMICACTIVITY', 'ALL_FUNCTIONS_READ', 'ALL_FUNCTIONS'))
        """,
            Long.class, client);
    if (!recipients.isEmpty()) {
      notifications.notifyUsers(
          new NotificationData()
              .setObjectType("client")
              .setObjectId(client)
              .setAction("CLIENT_RISK_HIGH")
              .setActorId(security.authenticatedUser().getId())
              .setContent("Client risk level changed to HIGH.")
              .setRead(false)
              .setSystemGenerated(true)
              .setUserIds(new HashSet<>(recipients)));
    }
  }
}
