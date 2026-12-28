/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import com.google.gson.JsonParser;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformException;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.provider.TreasurySettlementRule;
import org.apache.fineract.treasury.provider.TreasurySettlementRule.Settlement;
import org.apache.fineract.treasury.service.TreasuryBatchStore.ItemResult;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Result;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Stage;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Blocker;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.SettlementRecord;
import org.apache.fineract.treasury.service.TreasuryRuns.Subject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Settles movements that a bank statement confirmed: the approved accounting rule books them, the
 * hold on the customer's money ends, and the movement is reconciled, all in one commit.
 *
 * <p>Without a rule that the institution approved, nothing is booked, no hold ends, and every
 * movement says what it is waiting for.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class TreasurySettlement {
  static final String REFUSED = "SETTLEMENT_REFUSED";

  /** Evidence about a movement {@code x}, as columns of a query. */
  static final String EVIDENCE =
      ", (SELECT COUNT(*) FROM m_treasury_statement_record m WHERE m.active_transaction_id = x.id)"
          + " AS matched_records, (SELECT MIN(m.id) FROM m_treasury_statement_record m WHERE"
          + " m.active_transaction_id = x.id AND (m.booked = TRUE OR EXISTS (SELECT 1 FROM"
          + " m_treasury_statement_record d WHERE d.earlier_id = m.id AND d.status = 'DUPLICATE'"
          + " AND d.booked = TRUE))) AS booked_record, (SELECT COUNT(*) FROM"
          + " m_treasury_statement_record m WHERE m.transaction_id = x.id AND m.status ="
          + " 'DISCREPANCY') AS disputes, (SELECT COUNT(*) FROM m_treasury_stp_order o WHERE"
          + " o.transaction_id = x.id AND o.hold_transaction_id IS NOT NULL AND o.hold_released_at"
          + " IS NULL) AS holds";

  private static final int PAGE = 200;

  /** Characters of the stored references, as JSON. */
  private static final int REFERENCES = 1000;

  private final TreasuryAccess access;
  private final TreasurySteps steps;
  private final TreasuryProcessingProperties settings;
  private final TreasuryRuns runs;
  private final TreasuryStatements statements;
  private final JdbcTreasuryTransactionStore movements;
  private final JdbcTreasuryBatchStore batches;
  private final StpOrders orders;
  private final StpFunds funds;
  private final TreasuryAuditTrail audit;
  private final ObjectProvider<TreasurySettlementRule> rules;
  private final JdbcTemplate jdbc;

  /**
   * @param matches entries that confirm the movement
   * @param booked one of them that is final, or null
   * @param disputed whether an entry contradicts it and nobody decided about that
   * @param held whether the customer's money is reserved for it
   */
  record Evidence(int matches, Long booked, boolean disputed, boolean held) {
    static Evidence of(ResultSet rs) throws SQLException {
      return new Evidence(
          rs.getInt("matched_records"),
          TreasuryJdbc.nullableLong(rs, "booked_record"),
          rs.getInt("disputes") > 0,
          rs.getInt("holds") > 0);
    }
  }

  /**
   * Why nothing can be booked for a channel, or null when a rule can be asked.
   *
   * @param channel null to leave out what depends on it
   */
  Blocker problem(TreasuryConfiguration configuration, TreasuryChannel channel) {
    if (configuration.reconciliation().settlementRule() == null)
      return Blocker.SETTLEMENT_RULE_NOT_APPROVED;
    var installed = installed(configuration);
    // Two implementations of one version would leave the choice to chance.
    if (installed.size() != 1) return Blocker.SETTLEMENT_RULE_NOT_INSTALLED;
    if (channel == null || installed.getFirst().assurance() == Assurance.CERTIFIED) return null;
    var environment =
        channel == TreasuryChannel.STP
            ? configuration.stp().environment()
            : configuration.hostToHost().environment();
    return environment == Environment.TEST ? null : Blocker.SETTLEMENT_RULE_NOT_CERTIFIED;
  }

  private List<TreasurySettlementRule> installed(TreasuryConfiguration configuration) {
    String version = configuration.reconciliation().settlementRule();
    return rules.stream().filter(rule -> version.equals(rule.version())).toList();
  }

  /** Everything that keeps a movement from being settled and reconciled now. */
  List<Blocker> blockers(
      TreasuryTransaction movement, Evidence evidence, TreasuryConfiguration configuration) {
    if (movement.reconciliationStatus() == TreasuryReconciliationStatus.RECONCILED)
      return List.of();
    var found = new ArrayList<Blocker>();
    if (evidence.matches() == 0) found.add(Blocker.MATCH_NOT_CONFIRMED);
    else if (evidence.booked() == null) found.add(Blocker.EVIDENCE_NOT_BOOKED);
    if (evidence.disputed()
        || movement.reconciliationStatus() == TreasuryReconciliationStatus.DISCREPANCY)
      found.add(Blocker.DISCREPANCY_OPEN);
    if (movement.classification() == TreasuryClassification.UNCLASSIFIED)
      found.add(Blocker.CLASSIFICATION_REQUIRED);
    if (movement.processingStatus() == TreasuryProcessingStatus.SETTLED) {
      if (evidence.held()) found.add(Blocker.FUNDS_STILL_HELD);
      return found;
    }
    if (movement.processingStatus() != TreasuryProcessingStatus.ACCEPTED
        && !isReportedByStatementOnly(movement)) found.add(Blocker.MOVEMENT_NOT_ACCEPTED);
    var problem = problem(configuration, movement.channel());
    if (problem != null) found.add(problem);
    else if (!installed(configuration).getFirst().covers(movement))
      found.add(Blocker.SETTLEMENT_RULE_NOT_APPLICABLE);
    return found;
  }

  /** Nobody else reports what was executed outside, so the statement is the bank's answer. */
  private static boolean isReportedByStatementOnly(TreasuryTransaction movement) {
    return movement.executionMode() == TreasuryExecutionMode.EXTERNAL
        && movement.processingStatus() == TreasuryProcessingStatus.DRAFT;
  }

  void settle(TreasuryRun run) {
    boolean booking = problem(run.configuration(), null) == null;
    int left = settings.answersPerRun();
    int settled = 0;
    int refused = 0;
    int failures = 0;
    String problem = null;
    long after = 0;
    while (left > 0 && failures < TreasuryReconciliation.GIVE_UP_AFTER) {
      var page = ready(after, booking);
      for (var candidate : page) {
        after = candidate.movement().id();
        // Decided again under lock. What still waits for something costs no commit.
        if (left <= 0
            || failures >= TreasuryReconciliation.GIVE_UP_AFTER
            || !blockers(candidate.movement(), candidate.evidence(), run.configuration()).isEmpty())
          continue;
        left--;
        try {
          if (settle(run, after)) settled++;
          else refused++;
          failures = 0;
        } catch (TreasuryRuns.Displaced e) {
          throw e;
        } catch (RuntimeException e) {
          // Everything was undone, and the next run tries again.
          problem = TreasuryRuns.code(e);
          failures++;
          log.warn("Treasury run {}: movement {} was not settled: {}", run.id, after, problem);
        }
      }
      if (page.size() < PAGE) break;
    }
    if (settled == 0 && refused == 0 && problem == null) return;
    run.transactionsProcessed += settled;
    runs.report(
        run,
        Stage.RECONCILIATION,
        problem != null
            ? Result.RETRY_SCHEDULED
            : refused > 0 ? Result.REVIEW_REQUIRED : Result.SUCCEEDED,
        Subject.NONE,
        settled,
        problem != null ? problem : refused > 0 ? REFUSED : null);
  }

  private record Ready(TreasuryTransaction movement, Evidence evidence) {}

  private List<Ready> ready(long after, boolean booking) {
    return jdbc.query(
        "SELECT x.*"
            + EVIDENCE
            + " FROM m_treasury_transaction x WHERE x.id > ? AND x.reconciliation_status ="
            + " 'SUGGESTED' AND "
            + (booking
                ? "(x.processing_status IN ('ACCEPTED', 'SETTLED') OR (x.processing_status ="
                    + " 'DRAFT' AND x.execution_mode = 'EXTERNAL'))"
                : "x.processing_status = 'SETTLED'")
            + " AND EXISTS (SELECT 1 FROM m_treasury_statement_record m WHERE"
            + " m.active_transaction_id = x.id) ORDER BY x.id LIMIT "
            + PAGE,
        (rs, row) ->
            new Ready(JdbcTreasuryTransactionStore.MAPPER.mapRow(rs, row), Evidence.of(rs)),
        after);
  }

  /**
   * @return false when the rule refused the movement, which then waits for a person
   */
  private boolean settle(TreasuryRun run, long id) {
    try {
      steps.commit(
          () -> {
            runs.beat(run);
            settleNow(run, id);
            return null;
          });
      return true;
    } catch (AbstractPlatformDomainRuleException
        | PlatformApiDataValidationException
        | AbstractPlatformResourceNotFoundException e) {
      // It would be refused tomorrow as well, and it must not block the ones after it. The code is
      // safe to store; the message could name a customer.
      String code = ((AbstractPlatformException) e).getGlobalisationMessageCode();
      steps.commit(
          () -> {
            runs.beat(run);
            var movement = movements.recorded(id);
            if (movement.reconciliationStatus() == TreasuryReconciliationStatus.SUGGESTED)
              movements.reconcile(
                  id,
                  movement.version(),
                  TreasuryReconciliationStatus.DISCREPANCY,
                  "It could not be booked: " + code + ".");
            return null;
          });
      return false;
    }
  }

  private void settleNow(TreasuryRun run, long id) {
    // Locked in the order in which answers lock them: the order, its batch and its movement.
    var order = orders.current(id).orElse(null);
    var line = line(id);
    if (line != null) batches.get(line.batchId(), true);
    var movement = movements.recorded(id);
    var evidence = evidence(id);
    if (!blockers(movement, evidence, run.configuration()).isEmpty())
      throw new TreasuryErrors.Conflict("The movement changed since it was read.");
    if (movement.processingStatus() != TreasuryProcessingStatus.SETTLED)
      movement = book(run, movement, evidence.booked(), order, line);
    movements.reconcile(
        id,
        movement.version(),
        TreasuryReconciliationStatus.RECONCILED,
        "Statement record " + evidence.booked() + " confirms it.");
  }

  private TreasuryTransaction book(
      TreasuryRun run,
      TreasuryTransaction movement,
      long recordId,
      StpOrders.Row order,
      Line line) {
    long id = movement.id();
    var rule = installed(run.configuration()).getFirst();
    var record = statements.lock(recordId);
    String evidence = "Statement record " + recordId + ", rule " + rule.version() + ".";
    if (isReportedByStatementOnly(movement))
      movement =
          movements.advance(
              id, movement.version(), TreasuryProcessingStatus.ACCEPTED, null, evidence);
    // The hold and the entry that replaces it change in the same commit, so that the customer can
    // neither spend the money in between nor pay twice.
    if (order != null && order.holdId() != null && isHeld(order.id())) {
      funds.release(order.savingsId(), order.holdId());
      orders.released(order.id());
      audit.record(StpDispatch.entry(order, Type.FUNDS_RELEASED, order.holdId()));
    }
    var today = TreasuryAccess.today();
    String references =
        references(
            rule.book(
                new Settlement(
                    movement,
                    savingsAccount(movement, order),
                    record.operationDate(),
                    record.valueDate(),
                    today,
                    record.source() + "-" + recordId)));
    jdbc.update(
        "INSERT INTO m_treasury_settlement(transaction_id, record_id, rule_version,"
            + " configuration_version, posting_references, business_date, execution_id, settled_by,"
            + " settled_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        id,
        recordId,
        rule.version(),
        run.version.version(),
        references,
        today,
        run.id,
        access.actor(),
        steps.utc());
    audit.record(
        JdbcTreasuryTransactionStore.entry(movement, Type.SETTLEMENT_BOOKED)
            .details(
                Map.of(
                    "statementRecord",
                    recordId,
                    "rule",
                    rule.version(),
                    "postings",
                    JsonParser.parseString(references),
                    "runId",
                    run.id))
            .build());
    if (line == null)
      return movements.advance(
          id, movement.version(), TreasuryProcessingStatus.SETTLED, null, evidence);
    batches.recordItemResult(
        line.batchId(),
        id,
        new ItemResult(TreasuryProcessingStatus.SETTLED, null, line.resultCode(), evidence));
    return movements.recorded(id);
  }

  /** The line of the batch in which a movement is being paid. */
  private record Line(long batchId, String resultCode) {}

  private Line line(long transactionId) {
    return jdbc
        .query(
            "SELECT batch_id, result_code FROM m_treasury_batch_item WHERE active_transaction_id ="
                + " ?",
            (rs, row) -> new Line(rs.getLong("batch_id"), rs.getString("result_code")),
            transactionId)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private Evidence evidence(long transactionId) {
    return jdbc.query(
            "SELECT x.id" + EVIDENCE + " FROM m_treasury_transaction x WHERE x.id = ?",
            (rs, row) -> Evidence.of(rs),
            transactionId)
        .getFirst();
  }

  private boolean isHeld(long orderId) {
    return !jdbc.queryForList(
            "SELECT id FROM m_treasury_stp_order WHERE id = ? AND hold_released_at IS NULL",
            Long.class,
            orderId)
        .isEmpty();
  }

  /** The customer's native account, when treasury knows it and it does belong to the customer. */
  private Long savingsAccount(TreasuryTransaction movement, StpOrders.Row order) {
    if (order != null) return order.savingsId();
    String reference = movement.destinationAccountReference();
    if (movement.direction() != TreasuryDirection.INCOMING
        || reference == null
        || !reference.matches(StpInboundTransactionService.ACCOUNT + "[0-9]{1,9}")) return null;
    return jdbc
        .queryForList(
            "SELECT id FROM m_savings_account WHERE id = ? AND client_id = ?",
            Long.class,
            Long.valueOf(reference.substring(StpInboundTransactionService.ACCOUNT.length())),
            movement.clientId())
        .stream()
        .findFirst()
        .orElse(null);
  }

  private static String references(List<String> booked) {
    String json =
        booked == null
                || booked.isEmpty()
                || booked.stream().anyMatch(value -> value == null || value.isBlank())
            ? null
            : CreditProductJson.JSON.toJson(booked);
    if (json == null || json.length() > REFERENCES)
      throw new IllegalStateException("The settlement rule did not say what it booked.");
    return json;
  }

  /** What the rule booked for a movement, or null. */
  SettlementRecord find(long transactionId) {
    return jdbc
        .query(
            "SELECT * FROM m_treasury_settlement WHERE transaction_id = ?",
            (rs, row) ->
                new SettlementRecord(
                    rs.getLong("record_id"),
                    rs.getString("rule_version"),
                    rs.getLong("configuration_version"),
                    List.of(
                        CreditProductJson.JSON.fromJson(
                            rs.getString("posting_references"), String[].class)),
                    TreasuryJdbc.date(rs, "business_date"),
                    rs.getLong("execution_id"),
                    rs.getLong("settled_by"),
                    TreasuryJdbc.instant(rs, "settled_at")),
            transactionId)
        .stream()
        .findFirst()
        .orElse(null);
  }
}
