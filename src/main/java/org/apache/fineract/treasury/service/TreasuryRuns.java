/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Run;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Trigger;
import org.apache.fineract.treasury.stp.StpException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Durable record of the runs, which is also what keeps two of them apart: a unique key allows one
 * run in progress per tenant, across all servers. A run that stops reporting loses that place, and
 * finds out at its next report.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class TreasuryRuns {
  private static final String SCOPE = "TENANT";

  static final RowMapper<Run> MAPPER =
      (rs, row) ->
          new Run(
              rs.getLong("id"),
              Job.valueOf(rs.getString("job_type")),
              Trigger.valueOf(rs.getString("trigger_type")),
              TreasuryJdbc.date(rs, "business_date"),
              rs.getLong("configuration_version"),
              RunStatus.valueOf(rs.getString("status")),
              rs.getLong("started_by"),
              TreasuryJdbc.instant(rs, "started_at"),
              TreasuryJdbc.instant(rs, "completed_at"),
              rs.getInt("batches_discovered"),
              rs.getInt("batches_processed"),
              rs.getInt("transactions_processed"),
              rs.getInt("items_rejected"),
              rs.getInt("items_failed"),
              rs.getInt("retries"),
              rs.getObject("pending_authorization", Integer.class),
              rs.getObject("pending_response", Integer.class),
              rs.getString("error_code"));

  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final JdbcTemplate jdbc;

  /**
   * @param slot interval or day a scheduled run stands for; null for manual ones
   * @param idempotencyKey caller's key of a manual run; null for scheduled ones
   */
  record Claim(
      Job job,
      Trigger trigger,
      String slot,
      String idempotencyKey,
      String requestHash,
      LocalDate businessDate,
      TreasuryConfigurationVersion version) {}

  /** What an outcome is about. Every part is optional. */
  record Subject(String serviceCode, Long batchId, Long fileId) {
    static final Subject NONE = new Subject(null, null, null);
  }

  /** Another run took this one's place after it stopped reporting. */
  static final class Displaced extends RuntimeException {
    private Displaced(long id) {
      super("Treasury run " + id + " was displaced.");
    }
  }

  /** Starts a run, or returns empty when another one is in progress or already took the slot. */
  Optional<TreasuryRun> start(Claim claim) {
    try {
      steps.commit(this::releaseAbandoned);
      var now = steps.utc();
      long id =
          steps.commit(
              () ->
                  TreasuryJdbc.insert(
                      jdbc,
                      "INSERT INTO m_treasury_job_execution(job_type, trigger_type, slot,"
                          + " idempotency_key, request_hash, active_scope, business_date,"
                          + " configuration_version, status, started_by, started_at, heartbeat_at)"
                          + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', ?, ?, ?)",
                      claim.job().name(),
                      claim.trigger().name(),
                      claim.slot(),
                      claim.idempotencyKey(),
                      claim.requestHash(),
                      SCOPE,
                      claim.businessDate(),
                      claim.version().version(),
                      access.actor(),
                      now,
                      now));
      return Optional.of(new TreasuryRun(id, claim.job(), claim.businessDate(), claim.version()));
    } catch (TreasuryErrors.Conflict | ConcurrencyFailureException e) {
      return Optional.empty();
    }
  }

  boolean isTaken(String slot) {
    return !jdbc.queryForList(
            "SELECT id FROM m_treasury_job_execution WHERE slot = ?", Long.class, slot)
        .isEmpty();
  }

  /** The run started under a caller's key, unless that key stood for another request. */
  Optional<Run> requested(String idempotencyKey, String requestHash) {
    var earlier =
        jdbc.queryForList(
            "SELECT id, request_hash FROM m_treasury_job_execution WHERE idempotency_key = ?",
            idempotencyKey);
    if (earlier.isEmpty()) return Optional.empty();
    if (!requestHash.equals(earlier.getFirst().get("request_hash")))
      throw new TreasuryErrors.Conflict("The idempotency key was used for another request.");
    return Optional.of(get(((Number) earlier.getFirst().get("id")).longValue()));
  }

  Run get(long id) {
    return jdbc.query("SELECT * FROM m_treasury_job_execution WHERE id = ?", MAPPER, id).stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("processing run", id));
  }

  /** Records what happened to one batch or file, and that the run is alive. */
  void report(
      TreasuryRun run, Stage stage, Result result, Subject subject, int transactions, String code) {
    if (result != Result.SUCCEEDED && !TreasuryExchange.DISABLED.equals(code)) run.itemsFailed++;
    steps.commit(
        () -> {
          beat(run);
          return jdbc.update(
              "INSERT INTO m_treasury_job_outcome(execution_id, stage, result, service_code,"
                  + " batch_id, file_id, transactions, error_code, recorded_at) VALUES (?, ?, ?, ?,"
                  + " ?, ?, ?, ?, ?)",
              run.id,
              stage.name(),
              result.name(),
              subject.serviceCode(),
              subject.batchId(),
              subject.fileId(),
              transactions,
              code,
              steps.utc());
        });
  }

  /** Stores the numbers so far. Fails when the run lost its place, before it does anything else. */
  void beat(TreasuryRun run) {
    int updated =
        jdbc.update(
            "UPDATE m_treasury_job_execution SET heartbeat_at = ?, batches_discovered = ?,"
                + " batches_processed = ?, transactions_processed = ?, items_rejected = ?,"
                + " items_failed = ?, retries = ? WHERE id = ? AND status = 'RUNNING'",
            steps.utc(),
            run.batchesDiscovered,
            run.batchesProcessed,
            run.transactionsProcessed,
            run.itemsRejected,
            run.itemsFailed,
            run.retries,
            run.id);
    if (updated != 1) throw new Displaced(run.id);
  }

  Run finish(TreasuryRun run) {
    boolean failed = run.failure != null;
    var status =
        failed
            ? RunStatus.FAILED
            : run.itemsFailed > 0 ? RunStatus.COMPLETED_WITH_EXCEPTIONS : RunStatus.COMPLETED;
    steps.commit(
        () -> {
          beat(run);
          return jdbc.update(
              "UPDATE m_treasury_job_execution SET status = ?, active_scope = NULL, slot = "
                  + (failed ? "NULL" : "slot")
                  + ", completed_at = ?, error_code = ?, pending_authorization = (SELECT COUNT(*)"
                  + " FROM m_treasury_batch b WHERE b.business_date = ? AND"
                  + TreasuryProcessingMonitor.PENDING_AUTHORIZATION
                  + "), pending_response = (SELECT COUNT(*) FROM m_treasury_batch b WHERE"
                  + TreasuryProcessingMonitor.PENDING_RESPONSE
                  + ") WHERE id = ?",
              status.name(),
              steps.utc(),
              run.failure,
              run.businessDate,
              run.id);
        });
    var result = get(run.id);
    log.info(
        "Treasury run {} ({}): {}, batches={}, movements={}, exceptions={}, error={}",
        result.id(),
        result.job(),
        result.status(),
        result.batchesProcessed(),
        result.transactionsProcessed(),
        result.itemsFailed(),
        result.errorCode());
    return result;
  }

  /** Name of a failure that is safe to store and show. The message could quote data. */
  static String code(RuntimeException e) {
    return switch (e) {
      case H2hException known -> known.error().name();
      case StpException known -> "STP_" + known.error().name();
      case GeneralPlatformDomainRuleException refused -> code(refused);
      case TreasuryErrors.Conflict conflict -> "CONCURRENT_CHANGE";
      case ConcurrencyFailureException conflict -> "CONCURRENT_CHANGE";
      case DataAccessException database -> "DATABASE_ERROR";
      case TransactionException database -> "DATABASE_ERROR";
      case PlatformApiDataValidationException invalid -> "INVALID_DATA";
      case NoAuthorizationException denied -> "PERMISSION_MISSING";
      case AccessDeniedException denied -> "PERMISSION_MISSING";
      default -> "UNEXPECTED_ERROR";
    };
  }

  private static String code(GeneralPlatformDomainRuleException refused) {
    String code = refused.getGlobalisationMessageCode();
    code =
        code.replace(TreasuryErrors.PREFIX, "")
            .toUpperCase(Locale.ROOT)
            .replaceAll("[^A-Z0-9]+", "_");
    return code.length() > 60 ? code.substring(0, 60) : code;
  }

  private int releaseAbandoned() {
    var now = steps.now();
    List<Long> abandoned =
        jdbc.queryForList(
            "SELECT id FROM m_treasury_job_execution WHERE active_scope = ? AND heartbeat_at < ?",
            Long.class,
            SCOPE,
            TreasurySteps.utc(now.minus(settings.abandonedAfter())));
    for (long id : abandoned) {
      log.warn("Treasury run {} stopped without finishing.", id);
      jdbc.update(
          "UPDATE m_treasury_job_execution SET status = 'INTERRUPTED', active_scope = NULL, slot ="
              + " NULL, completed_at = ?, error_code = 'INTERRUPTED' WHERE id = ? AND status ="
              + " 'RUNNING' AND heartbeat_at < ?",
          TreasurySteps.utc(now),
          id,
          TreasurySteps.utc(now.minus(settings.abandonedAfter())));
    }
    return abandoned.size();
  }
}
