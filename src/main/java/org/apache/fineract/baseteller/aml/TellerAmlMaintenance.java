package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlStore.instant;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.core.service.tenant.TenantDetailsService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOn("runSavingsPluginMigrations")
@RequiredArgsConstructor
@Slf4j
class TellerAmlMaintenance {
  private final JdbcTemplate jdbc;
  private final TellerAmlStore store;
  private final TellerAmlIntegrations integrations;
  private final TenantDetailsService tenants;
  private final java.util.concurrent.ScheduledExecutorService scheduler =
      Executors.newScheduledThreadPool(
          2, Thread.ofPlatform().daemon().name("teller-aml-worker-", 0).factory());

  @Value("${fineract.plugin.teller-aml.sync-interval-minutes:1440}")
  private int syncIntervalMinutes;

  @PostConstruct
  void start() {
    if (integrations.screening() != null) {
      scheduler.scheduleWithFixedDelay(
          () -> forEachTenant(this::refresh), 0, syncIntervalMinutes, TimeUnit.MINUTES);
    }
    if (integrations.notifications() != null) {
      scheduler.scheduleWithFixedDelay(() -> forEachTenant(this::deliver), 0, 15, TimeUnit.SECONDS);
    }
  }

  @PreDestroy
  void stop() {
    scheduler.shutdownNow();
  }

  List<SourceStatus> statuses() {
    return store.sourcesToRefresh().stream().map(store::source).toList();
  }

  List<SourceStatus> refresh() {
    var tenant = TellerAmlAccess.tenant();
    var provider = integrations.screening();
    var sources = store.sourcesToRefresh();
    for (String source : sources) {
      var attempted = Instant.now();
      try {
        if (provider == null) throw new TellerAmlIntegrations.Unavailable("ADAPTER_UNCONFIGURED");
        SourceVersion snapshot = integrations.call(() -> provider.synchronize(tenant, source));
        var successful = Instant.now();
        if (snapshot == null
            || !source.equals(snapshot.source())
            || !TellerAmlValidation.validReference(snapshot.version())
            || snapshot.expiresAt() == null
            || !snapshot.expiresAt().isAfter(successful)) {
          throw new TellerAmlIntegrations.Unavailable("INVALID_SOURCE_SNAPSHOT");
        }
        store.saveRefresh(source, attempted, successful, snapshot, null);
      } catch (TellerAmlIntegrations.Unavailable failure) {
        store.saveRefresh(source, attempted, null, null, failure.getMessage());
      }
    }
    return statuses();
  }

  record DeliveryStatus(
      String id,
      String correlationId,
      String eventType,
      int attempts,
      Instant nextAttempt,
      Instant deliveredAt,
      String failure) {}

  List<DeliveryStatus> deliveries(boolean pendingOnly) {
    return jdbc.query(
        """
        SELECT o.id,o.decision_id,o.event_type,o.attempts,o.next_attempt_at,o.delivered_at,o.failure
        FROM m_teller_aml_outbox o JOIN m_teller_aml_decision d ON d.id=o.decision_id
        WHERE d.tenant_id=? AND (?=false OR o.delivered_at IS NULL)
        ORDER BY o.next_attempt_at,o.id LIMIT 100
        """,
        (rs, row) ->
            new DeliveryStatus(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getInt(4),
                instant(rs, 5),
                instant(rs, 6),
                rs.getString(7)),
        TellerAmlAccess.tenant(),
        pendingOnly);
  }

  void deliver() {
    var sink = integrations.notifications();
    if (sink == null) return;
    String tenant = TellerAmlAccess.tenant();
    for (int i = 0; i < 20; i++) {
      String lease = UUID.randomUUID().toString();
      var claimed =
          jdbc.query(
              """
          WITH candidate AS (
            SELECT o.id FROM m_teller_aml_outbox o JOIN m_teller_aml_decision d ON d.id=o.decision_id
            WHERE d.tenant_id=? AND o.delivered_at IS NULL AND o.next_attempt_at<=CURRENT_TIMESTAMP
            ORDER BY o.next_attempt_at,o.id LIMIT 1 FOR UPDATE OF o SKIP LOCKED
          )
          UPDATE m_teller_aml_outbox o SET lease_token=?,attempts=o.attempts+1,
            next_attempt_at=CURRENT_TIMESTAMP + INTERVAL '60 seconds'
          FROM candidate c WHERE o.id=c.id RETURNING o.id,o.decision_id,o.event_type,o.native_transaction_id
          """,
              (rs, row) ->
                  new Notification(
                      rs.getString(1),
                      tenant,
                      rs.getString(2),
                      rs.getString(3),
                      rs.getObject(4, Long.class)),
              tenant,
              lease);
      if (claimed.isEmpty()) return;
      Notification notification = claimed.getFirst();
      try {
        integrations.call(
            () -> {
              sink.deliver(notification);
              return null;
            });
        jdbc.update(
            """
            UPDATE m_teller_aml_outbox SET delivered_at=CURRENT_TIMESTAMP,lease_token=NULL,failure=NULL
            WHERE id=? AND lease_token=?
            """,
            notification.id(),
            lease);
      } catch (TellerAmlIntegrations.Unavailable failure) {
        jdbc.update(
            """
            UPDATE m_teller_aml_outbox SET lease_token=NULL,failure=?,
              next_attempt_at=CURRENT_TIMESTAMP + LEAST(3600, 15 * power(2, LEAST(attempts, 8))) * INTERVAL '1 second'
            WHERE id=? AND lease_token=?
            """,
            failure.getMessage(),
            notification.id(),
            lease);
      }
    }
  }

  private void forEachTenant(Runnable work) {
    try {
      for (var tenant : tenants.findAllTenants()) {
        try {
          ThreadLocalContextUtil.setTenant(tenant);
          work.run();
        } catch (RuntimeException failure) {
          log.warn(
              "Teller AML background work failed for tenant {} ({})",
              tenant.getTenantIdentifier(),
              failure.getClass().getSimpleName());
        } finally {
          ThreadLocalContextUtil.clearTenant();
        }
      }
    } catch (RuntimeException failure) {
      log.warn("Teller AML tenant discovery failed ({})", failure.getClass().getSimpleName());
    }
  }
}
