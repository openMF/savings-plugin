/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryBatchItem;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryReferences.Scope;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JdbcTreasuryBatchStore implements TreasuryBatchStore {
  static final int MAXIMUM_ITEMS = 5000;
  private static final Pattern RESULT_CODE = Pattern.compile("[A-Za-z0-9._-]{1,20}");
  private static final String SELECT =
      "SELECT x.* FROM m_treasury_batch x WHERE" + TreasuryAccess.VISIBLE;

  /**
   * File-level statuses a caller may report. The remaining ones are derived or have their own call.
   */
  private static final Set<TreasuryProcessingStatus> REPORTABLE =
      EnumSet.of(
          TreasuryProcessingStatus.READY_FOR_TRANSMISSION,
          TreasuryProcessingStatus.TRANSMITTING,
          TreasuryProcessingStatus.TRANSMITTED,
          TreasuryProcessingStatus.ACKNOWLEDGED,
          TreasuryProcessingStatus.UNCERTAIN,
          TreasuryProcessingStatus.FAILED,
          TreasuryProcessingStatus.REJECTED);

  private static final RowMapper<TreasuryBatch> MAPPER =
      (rs, row) ->
          new TreasuryBatch(
              rs.getLong("id"),
              rs.getString("internal_reference"),
              rs.getString("service_code"),
              rs.getLong("office_id"),
              TreasuryJdbc.date(rs, "business_date"),
              TreasuryChannel.valueOf(rs.getString("channel")),
              TreasuryClassification.valueOf(rs.getString("classification")),
              rs.getString("currency_code"),
              rs.getString("account_reference"),
              rs.getInt("transaction_count"),
              rs.getBigDecimal("total_amount"),
              rs.getString("content_hash"),
              rs.getString("layout_version"),
              rs.getLong("configuration_version"),
              rs.getString("external_reference"),
              TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
              TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
              rs.getLong("created_by"),
              TreasuryJdbc.instant(rs, "created_at"),
              TreasuryJdbc.instant(rs, "updated_at"),
              TreasuryJdbc.instant(rs, "processed_at"),
              rs.getLong("version"));

  private static final RowMapper<TreasuryBatchItem> ITEM_MAPPER =
      (rs, row) ->
          new TreasuryBatchItem(
              rs.getLong("id"),
              rs.getLong("batch_id"),
              rs.getLong("transaction_id"),
              rs.getInt("line_number"),
              rs.getBigDecimal("amount"),
              TreasuryJdbc.nullableLong(rs, "active_transaction_id") != null,
              TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
              rs.getString("external_reference"),
              rs.getString("result_code"),
              TreasuryJdbc.instant(rs, "acknowledged_at"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryReferences references;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional
  public TreasuryBatch create(NewBatch request) {
    long actor = access.authorize(TreasuryAccess.CREATE_BATCH);
    var version = configurations.requireEnabled();
    var configuration = version.configuration();
    TreasuryInput.idempotencyKey(request.idempotencyKey());
    var service =
        configuration.service(TreasuryInput.required("serviceCode", request.serviceCode()));
    if (service == null) throw invalid("serviceCode", "The service is not configured.");
    var requested = TreasuryInput.required("transactionIds", request.transactionIds());
    if (requested.isEmpty()
        || requested.size() > MAXIMUM_ITEMS
        || requested.stream().anyMatch(Objects::isNull)
        || new HashSet<>(requested).size() != requested.size())
      throw invalid("transactionIds", "State 1 to " + MAXIMUM_ITEMS + " different transactions.");
    var ids = requested.stream().sorted().toList();

    String requestHash = TreasuryInput.fingerprint(ids);
    var earlier =
        jdbc.queryForList(
            "SELECT id, request_hash FROM m_treasury_batch WHERE service_code = ? AND"
                + " idempotency_key = ?",
            request.serviceCode(),
            request.idempotencyKey());
    if (!earlier.isEmpty()) {
      if (!requestHash.equals(earlier.getFirst().get("request_hash")))
        throw new TreasuryErrors.Conflict("The idempotency key was used for another request.");
      return get(((Number) earlier.getFirst().get("id")).longValue(), false);
    }

    var transactions = lockTransactions(ids);
    for (var transaction : transactions) {
      String blocker =
          TreasuryBatchEligibility.blocker(configuration, request.serviceCode(), transaction);
      if (blocker != null)
        throw refused(
            "transaction.not.eligible",
            "Transaction "
                + transaction.internalReference()
                + " is not eligible: "
                + blocker
                + ".");
    }
    if (service.channel() == TreasuryChannel.STP) requirePayees(transactions);
    BigDecimal total =
        transactions.stream()
            .map(TreasuryTransaction::amount)
            .reduce(BigDecimal::add)
            .orElseThrow();
    if (total.compareTo(TreasuryInput.MAXIMUM) > 0)
      throw invalid("transactionIds", "The total exceeds the supported amount.");

    var account = configuration.account(service.accountReference());
    var today = TreasuryAccess.today();
    var now = TreasuryAccess.now();
    String reference = references.next(Scope.BATCH, today);
    String contentHash =
        contentHash(
            service.code(),
            account.reference(),
            service.layoutVersion(),
            version.version(),
            transactions);
    long id =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_batch(internal_reference, service_code, idempotency_key,"
                + " request_hash, office_id, business_date, channel, classification,"
                + " currency_code, account_reference, transaction_count, total_amount,"
                + " content_hash, layout_version, configuration_version, processing_status,"
                + " authorization_status, created_by, created_at, updated_at, version)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 'UNSUBMITTED',"
                + " ?, ?, ?, 0)",
            reference,
            service.code(),
            request.idempotencyKey(),
            requestHash,
            access.officeId(),
            today,
            service.channel().name(),
            service.classification().name(),
            account.currencyCode(),
            account.reference(),
            transactions.size(),
            total,
            contentHash,
            service.layoutVersion(),
            version.version(),
            actor,
            now,
            now);
    List<Object[]> lines = new ArrayList<>();
    for (var t : transactions)
      lines.add(
          new Object[] {
            id,
            t.id(),
            lines.size() + 1,
            t.classification().name(),
            t.channel().name(),
            t.currencyCode(),
            t.amount(),
            t.id(),
            now
          });
    try {
      jdbc.batchUpdate(
          "INSERT INTO m_treasury_batch_item(batch_id, transaction_id, line_number,"
              + " classification, channel, currency_code, amount, active_transaction_id,"
              + " processing_status, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', ?)",
          lines);
    } catch (DuplicateKeyException e) {
      throw refused("transaction.already.batched", "A transaction is still live in another batch.");
    }
    // A concurrent change that read these transactions before they were batched must now fail.
    jdbc.batchUpdate(
        "UPDATE m_treasury_transaction SET updated_by = ?, updated_at = ?, version = version + 1"
            + " WHERE id = ?",
        ids.stream().map(transaction -> new Object[] {actor, now, transaction}).toList());
    var batch = get(id, false);
    audit.record(
        entry(batch, Type.BATCH_CREATED)
            .to(TreasuryProcessingStatus.DRAFT)
            .dimension(Dimension.PROCESSING)
            .details(
                Map.of(
                    "service", service.code(),
                    "items", transactions.size(),
                    "total", total,
                    "configurationVersion", version.version()))
            .build());
    return batch;
  }

  @Override
  @Transactional
  public TreasuryBatch advance(
      long id,
      long expectedVersion,
      TreasuryProcessingStatus next,
      String externalReference,
      String reason) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    TreasuryInput.required("next", next);
    TreasuryInput.optionalExternalReference(externalReference);
    if (next.isReleased() || next == TreasuryProcessingStatus.UNCERTAIN || reason != null)
      TreasuryInput.reason(reason);
    var batch = get(id, true);
    TreasuryJdbc.requireVersion(batch.version(), expectedVersion);
    // Orders are sent one by one, so once they start leaving the batch only follows its lines.
    if (!REPORTABLE.contains(next)
        || (batch.channel() == TreasuryChannel.STP
            && next != TreasuryProcessingStatus.READY_FOR_TRANSMISSION
            && next != TreasuryProcessingStatus.TRANSMITTING)
        || !batch.processingStatus().canTransitionTo(next, TreasuryExecutionMode.HOST_TO_HOST))
      throw notAllowed(batch, next);
    if (next == TreasuryProcessingStatus.READY_FOR_TRANSMISSION
        || next == TreasuryProcessingStatus.TRANSMITTING) requireTransmissible(batch, next);
    // A whole-file rejection or failure must release every line, so none may have its own answer.
    if (next.isReleased()
        && count(
                id,
                "active_transaction_id IS NOT NULL AND (processing_status IN ('ACCEPTED',"
                    + " 'SETTLED') OR processing_status <> '"
                    + batch.processingStatus().name()
                    + "')")
            > 0)
      throw refused(
          "batch.partly.answered",
          "The bank already answered lines of this batch; record the result of each line.");
    return move(batch, next, batch.authorizationStatus(), externalReference, reason, null);
  }

  @Override
  @Transactional
  public TreasuryBatch cancel(long id, long expectedVersion, String reason) {
    access.authorize(TreasuryAccess.CREATE_BATCH);
    TreasuryInput.reason(reason);
    var batch = get(id, true);
    TreasuryJdbc.requireVersion(batch.version(), expectedVersion);
    jdbc.update(
        "UPDATE m_treasury_authorization SET status = 'VOIDED' WHERE batch_id = ? AND status IN"
            + " ('PENDING_CHECKER', 'PENDING_EXCEPTION', 'AUTHORIZED')",
        id);
    return move(
        batch,
        TreasuryProcessingStatus.CANCELLED,
        TreasuryAuthorizationStatus.VOIDED,
        null,
        reason,
        null);
  }

  @Override
  @Transactional
  public TreasuryBatchItem recordItemResult(long batchId, long transactionId, ItemResult result) {
    long actor = access.authorize(TreasuryAccess.PROCESS_BATCH);
    var next = TreasuryInput.required("status", result.status());
    TreasuryInput.optionalExternalReference(result.externalReference());
    TreasuryInput.matching("resultCode", result.resultCode(), RESULT_CODE);
    if (next == TreasuryProcessingStatus.REJECTED || result.reason() != null)
      TreasuryInput.reason(result.reason());
    var batch = get(batchId, true);
    var item = item(batchId, transactionId);
    if (item.processingStatus() == next
        && (result.externalReference() == null
            || result.externalReference().equals(item.externalReference()))) return item;
    if (!EnumSet.of(
                TreasuryProcessingStatus.ACKNOWLEDGED,
                TreasuryProcessingStatus.ACCEPTED,
                TreasuryProcessingStatus.SETTLED,
                TreasuryProcessingStatus.REJECTED)
            .contains(next)
        || !item.processingStatus().canTransitionTo(next, TreasuryExecutionMode.HOST_TO_HOST))
      throw lineNotAllowed(item, next);
    return moveLine(batch, item, result, actor);
  }

  /**
   * Records how far one STP order came: sent, certainly not sent, or neither. Its answers are
   * recorded like those of any other line.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public TreasuryBatchItem recordOrder(long batchId, long transactionId, ItemResult result) {
    long actor = access.authorize(TreasuryAccess.PROCESS_BATCH);
    var next = result.status();
    TreasuryInput.optionalExternalReference(result.externalReference());
    if (result.reason() != null) TreasuryInput.reason(result.reason());
    var batch = get(batchId, true);
    var item = item(batchId, transactionId);
    if (batch.channel() != TreasuryChannel.STP
        || !EnumSet.of(
                TreasuryProcessingStatus.TRANSMITTED,
                TreasuryProcessingStatus.UNCERTAIN,
                TreasuryProcessingStatus.FAILED)
            .contains(next)
        || !item.processingStatus().canTransitionTo(next, TreasuryExecutionMode.PAYMENT_ORDER))
      throw lineNotAllowed(item, next);
    return moveLine(batch, item, result, actor);
  }

  private TreasuryBatchItem moveLine(
      TreasuryBatch batch, TreasuryBatchItem item, ItemResult result, long actor) {
    var next = result.status();
    long batchId = batch.id();
    long transactionId = item.transactionId();
    var now = TreasuryAccess.now();
    boolean answered =
        !EnumSet.of(
                TreasuryProcessingStatus.TRANSMITTED,
                TreasuryProcessingStatus.UNCERTAIN,
                TreasuryProcessingStatus.FAILED)
            .contains(next);
    var transactions = transactions(batchId, "i.transaction_id = " + transactionId);
    jdbc.update(
        "UPDATE m_treasury_transaction SET processing_status = ?, external_reference = COALESCE(?,"
            + " external_reference), updated_by = ?, updated_at = ?, version = version + 1 WHERE id"
            + " = ?",
        next.name(),
        result.externalReference(),
        actor,
        now,
        transactionId);
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_batch_item SET processing_status = ?, active_transaction_id = ?,"
                + " external_reference = COALESCE(?, external_reference), result_code = ?,"
                + " acknowledged_at = COALESCE(acknowledged_at, ?), updated_at = ? WHERE id = ? AND"
                + " processing_status = ?",
            next.name(),
            next.isReleased() ? null : transactionId,
            result.externalReference(),
            result.resultCode(),
            answered ? now : null,
            now,
            item.id(),
            item.processingStatus().name()));
    Map<String, Object> details = new HashMap<>();
    details.put("batch", batch.internalReference());
    if (result.resultCode() != null) details.put("resultCode", result.resultCode());
    audit.record(
        JdbcTreasuryTransactionStore.entry(
                transactions.getFirst(), answered ? Type.ITEM_RESULT_RECORDED : Type.STATUS_CHANGED)
            .dimension(Dimension.PROCESSING)
            .from(item.processingStatus())
            .to(next)
            .reason(result.reason())
            .details(details)
            .build());
    followLines(batch);
    return items(batchId, "i.id = " + item.id()).getFirst();
  }

  private TreasuryBatchItem item(long batchId, long transactionId) {
    return items(batchId, "i.transaction_id = " + transactionId).stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("batch item", transactionId));
  }

  private static RuntimeException lineNotAllowed(
      TreasuryBatchItem item, TreasuryProcessingStatus next) {
    return refused(
        "transition.not.allowed",
        "A batch line cannot go from " + item.processingStatus() + " to " + next + ".");
  }

  @Override
  @Transactional(readOnly = true)
  public TreasuryBatch find(long id) {
    access.authorize(TreasuryAccess.READ);
    return get(id, false);
  }

  @Override
  @Transactional(readOnly = true)
  public List<TreasuryBatchItem> items(long batchId) {
    access.authorize(TreasuryAccess.READ);
    get(batchId, false);
    return items(batchId, "1 = 1");
  }

  @Override
  @Transactional(readOnly = true)
  public List<TreasuryBatch> search(Query query) {
    access.authorize(TreasuryAccess.READ);
    TreasuryInput.page(query.afterId(), query.limit());
    var sql = new StringBuilder(SELECT).append(" AND x.id > ?");
    List<Object> arguments = new ArrayList<>(List.of(access.hierarchy(), query.afterId()));
    if (query.businessDate() != null) {
      sql.append(" AND x.business_date = ?");
      arguments.add(query.businessDate());
    }
    if (query.processingStatus() != null) {
      sql.append(" AND x.processing_status = ?");
      arguments.add(query.processingStatus().name());
    }
    if (query.authorizationStatus() != null) {
      sql.append(" AND x.authorization_status = ?");
      arguments.add(query.authorizationStatus().name());
    }
    arguments.add(query.limit());
    return jdbc.query(sql.append(" ORDER BY x.id LIMIT ?").toString(), MAPPER, arguments.toArray());
  }

  TreasuryBatch get(long id, boolean lock) {
    return jdbc
        .query(
            SELECT + " AND x.id = ?" + (lock ? " FOR UPDATE" : ""), MAPPER, access.hierarchy(), id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("batch", id));
  }

  /** A visible batch by our reference. */
  Optional<TreasuryBatch> byReference(String reference, boolean lock) {
    return jdbc
        .query(
            SELECT + " AND x.internal_reference = ?" + (lock ? " FOR UPDATE" : ""),
            MAPPER,
            access.hierarchy(),
            reference)
        .stream()
        .findFirst();
  }

  /** Those of the given batches, by id. The caller already checked that they are visible. */
  Map<Long, TreasuryBatch> byIds(Collection<Long> ids) {
    if (ids.isEmpty()) return Map.of();
    return jdbc
        .query(
            "SELECT * FROM m_treasury_batch WHERE id IN (" + placeholders(ids.size()) + ")",
            MAPPER,
            ids.toArray())
        .stream()
        .collect(Collectors.toMap(TreasuryBatch::id, Function.identity()));
  }

  /**
   * Those of the given batches that a user created, or whose content they recorded, classified or
   * issued a folio for. They may not sign them.
   */
  Set<Long> preparedBy(long user, Collection<Long> ids) {
    if (ids.isEmpty()) return Set.of();
    String batches = "(" + placeholders(ids.size()) + ")";
    List<Object> arguments = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      arguments.addAll(ids);
      arguments.add(user);
    }
    return new HashSet<>(
        jdbc.queryForList(
            "SELECT id FROM m_treasury_batch WHERE id IN "
                + batches
                + " AND created_by = ? UNION SELECT i.batch_id FROM m_treasury_batch_item i JOIN"
                + " m_treasury_audit_event e ON e.resource_type = 'TRANSACTION' AND e.resource_id"
                + " = i.transaction_id AND e.event_type IN ('TRANSACTION_RECORDED',"
                + " 'TRANSACTION_CLASSIFIED') WHERE i.batch_id IN "
                + batches
                + " AND e.actor_id = ? UNION SELECT i.batch_id FROM m_treasury_batch_item i JOIN"
                + " m_treasury_transaction t ON t.id = i.transaction_id JOIN"
                + " m_treasury_audit_event e ON e.resource_type = 'ACCESSORY' AND e.resource_id ="
                + " t.accessory_id AND e.event_type = 'ACCESSORY_GENERATED' WHERE i.batch_id IN "
                + batches
                + " AND e.actor_id = ?",
            Long.class,
            arguments.toArray()));
  }

  private static String placeholders(int count) {
    return String.join(", ", Collections.nCopies(count, "?"));
  }

  /** Why signatures over a batch no longer mean what they say. It must be built again. */
  enum Staleness {
    CONFIGURATION_CHANGED("The configuration changed after the batch was created"),
    AUTHORIZATION_EXPIRED("The batch belongs to another business date"),
    CONTENT_CHANGED("The batch content no longer matches what was created");

    private final String message;

    Staleness(String message) {
      this.message = message;
    }
  }

  /**
   * Compares the day and the configuration of a batch with those in force, without reading its
   * content.
   *
   * @param active version in force, or null when treasury is disabled
   */
  static Staleness staleness(LocalDate businessDate, long configurationVersion, Long active) {
    if (active == null || active != configurationVersion) return Staleness.CONFIGURATION_CHANGED;
    return businessDate.equals(TreasuryAccess.today()) ? null : Staleness.AUTHORIZATION_EXPIRED;
  }

  /** The complete comparison, or null when the batch is still what was signed. */
  Staleness staleness(TreasuryBatch batch) {
    var active =
        configurations
            .active()
            .filter(version -> version.configuration().treasuryEnabled())
            .map(TreasuryConfigurationVersion::version)
            .orElse(null);
    var staleness = staleness(batch.businessDate(), batch.configurationVersion(), active);
    if (staleness != null) return staleness;
    return currentContentHash(batch).equals(batch.contentHash()) ? null : Staleness.CONTENT_CHANGED;
  }

  /** Requires that signatures given now, or earlier today, still mean what they say. */
  void requireCurrent(TreasuryBatch batch) {
    configurations.requireEnabled();
    var staleness = staleness(batch);
    if (staleness != null)
      throw refused(
          staleness.name().toLowerCase(Locale.ROOT).replace('_', '.'),
          staleness.message + "; cancel it and create a new one.");
  }

  /** Hash of the content as it is now, whatever was recorded for the batch. */
  String currentContentHash(TreasuryBatch batch) {
    return contentHash(
        batch.serviceCode(),
        batch.accountReference(),
        batch.layoutVersion(),
        batch.configurationVersion(),
        transactions(batch.id()));
  }

  /** Transactions of a batch in line order. */
  List<TreasuryTransaction> transactions(long batchId) {
    return transactions(batchId, "1 = 1");
  }

  /**
   * Applies one validated change to the batch and to the lines that are in step with it. Lines the
   * bank already answered keep their own status. Cancelling returns transactions to draft.
   */
  TreasuryBatch move(
      TreasuryBatch batch,
      TreasuryProcessingStatus processing,
      TreasuryAuthorizationStatus authorization,
      String externalReference,
      String reason,
      Map<String, ?> details) {
    boolean processingChanges = processing != batch.processingStatus();
    boolean authorizationChanges = authorization != batch.authorizationStatus();
    if ((processingChanges
            && !batch
                .processingStatus()
                .canTransitionTo(processing, TreasuryExecutionMode.HOST_TO_HOST))
        || (authorizationChanges && !batch.authorizationStatus().canTransitionTo(authorization))
        || !(processingChanges || authorizationChanges)) throw notAllowed(batch, processing);

    var now = TreasuryAccess.now();
    boolean cancelled = processing == TreasuryProcessingStatus.CANCELLED;
    var transactionProcessing = cancelled ? TreasuryProcessingStatus.DRAFT : processing;
    var transactionAuthorization =
        cancelled ? TreasuryAuthorizationStatus.UNSUBMITTED : authorization;
    String inStep =
        "i.active_transaction_id IS NOT NULL AND i.processing_status = '"
            + batch.processingStatus().name()
            + "'";
    var transactions = transactions(batch.id(), inStep);
    jdbc.update(
        "UPDATE m_treasury_transaction SET processing_status = ?, authorization_status = ?,"
            + " updated_by = ?, updated_at = ?, version = version + 1 WHERE id IN (SELECT"
            + " i.transaction_id FROM m_treasury_batch_item i WHERE i.batch_id = ? AND "
            + inStep
            + ")",
        transactionProcessing.name(),
        transactionAuthorization.name(),
        access.actor(),
        now,
        batch.id());
    if (processingChanges)
      jdbc.update(
          "UPDATE m_treasury_batch_item SET processing_status = ?, active_transaction_id ="
              + (processing.isReleased() ? " NULL" : " transaction_id")
              + ", acknowledged_at = COALESCE(acknowledged_at, ?), updated_at = ? WHERE"
              + " batch_id = ? AND active_transaction_id IS NOT NULL AND processing_status = ?",
          processing.name(),
          processing == TreasuryProcessingStatus.ACKNOWLEDGED ? now : null,
          now,
          batch.id(),
          batch.processingStatus().name());
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_batch SET processing_status = ?, authorization_status = ?,"
                + " external_reference = COALESCE(?, external_reference), processed_at ="
                + " COALESCE(processed_at, ?), updated_at = ?, version = version + 1 WHERE id = ?"
                + " AND version = ?",
            processing.name(),
            authorization.name(),
            externalReference,
            processing == TreasuryProcessingStatus.TRANSMITTING ? now : null,
            now,
            batch.id(),
            batch.version()));

    List<Entry> entries = new ArrayList<>();
    if (authorizationChanges)
      entries.add(
          entry(batch, Type.STATUS_CHANGED)
              .dimension(Dimension.AUTHORIZATION)
              .from(batch.authorizationStatus())
              .to(authorization)
              .reason(reason)
              .details(details)
              .build());
    if (processingChanges)
      entries.add(
          entry(batch, Type.STATUS_CHANGED)
              .dimension(Dimension.PROCESSING)
              .from(batch.processingStatus())
              .to(processing)
              .reason(reason)
              .build());
    for (var t : transactions) {
      if (t.authorizationStatus() != transactionAuthorization)
        entries.add(
            transactionEntry(batch, t)
                .dimension(Dimension.AUTHORIZATION)
                .from(t.authorizationStatus())
                .to(transactionAuthorization)
                .build());
      if (t.processingStatus() != transactionProcessing)
        entries.add(
            transactionEntry(batch, t)
                .dimension(Dimension.PROCESSING)
                .from(t.processingStatus())
                .to(transactionProcessing)
                .build());
    }
    audit.record(entries);
    return get(batch.id(), false);
  }

  static Entry.EntryBuilder entry(TreasuryBatch batch, Type type) {
    return Entry.builder()
        .type(type)
        .resource(Resource.BATCH)
        .resourceId(batch.id())
        .reference(batch.internalReference())
        .officeId(batch.officeId())
        .contentHash(batch.contentHash());
  }

  private static Entry.EntryBuilder transactionEntry(
      TreasuryBatch batch, TreasuryTransaction transaction) {
    return JdbcTreasuryTransactionStore.entry(transaction, Type.STATUS_CHANGED)
        .details(Map.of("batch", batch.internalReference()));
  }

  private void requireTransmissible(TreasuryBatch batch, TreasuryProcessingStatus next) {
    var configuration = configurations.requireEnabled().configuration();
    boolean file = batch.channel() == TreasuryChannel.BANORTE;
    if (file && !configuration.transmissionEnabled())
      throw refused("transmission.disabled", "Host-to-host transmission is not enabled.");
    if (!file && !configuration.stpEnabled()) throw refused("stp.disabled", "STP is not enabled.");
    if (batch.authorizationStatus() != TreasuryAuthorizationStatus.AUTHORIZED)
      throw refused("not.authorized", "The batch does not have all its signatures.");
    requireCurrent(batch);
    if (file
        && next == TreasuryProcessingStatus.TRANSMITTING
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM m_treasury_file WHERE instruction_batch_id = ? AND"
                    + " processing_status = 'SECURED'",
                Long.class,
                batch.id())
            != 1) throw refused("file.not.secured", "The batch has no encrypted and signed file.");
  }

  /** Derives the batch status once every line has its final answer. */
  private void followLines(TreasuryBatch batch) {
    long lines = count(batch.id(), "1 = 1");
    long rejected = count(batch.id(), "processing_status = 'REJECTED'");
    long accepted = count(batch.id(), "processing_status = 'ACCEPTED'");
    long settled = count(batch.id(), "processing_status = 'SETTLED'");
    // Only orders fail one by one; a file fails with all its lines.
    long failed = count(batch.id(), "processing_status = 'FAILED'");
    if (rejected + accepted + settled + failed < lines) {
      if (batch.channel() == TreasuryChannel.STP) followOrders(batch);
      return;
    }
    var target =
        accepted > 0
            ? TreasuryProcessingStatus.ACCEPTED
            : settled > 0
                ? TreasuryProcessingStatus.SETTLED
                : rejected > 0
                    ? TreasuryProcessingStatus.REJECTED
                    : TreasuryProcessingStatus.FAILED;
    var current = batch;
    if (target != TreasuryProcessingStatus.FAILED) current = sent(current);
    if (target == TreasuryProcessingStatus.SETTLED
        && current.processingStatus() != TreasuryProcessingStatus.ACCEPTED)
      current = follow(current, TreasuryProcessingStatus.ACCEPTED);
    if (current.processingStatus() != target) follow(current, target);
  }

  /** Before that, a batch of orders is as far as the line that is furthest behind. */
  private void followOrders(TreasuryBatch batch) {
    if (count(batch.id(), "processing_status = 'TRANSMITTING'") > 0) return;
    var target =
        count(batch.id(), "processing_status = 'UNCERTAIN'") > 0
            ? TreasuryProcessingStatus.UNCERTAIN
            : count(batch.id(), "processing_status = 'TRANSMITTED'") > 0
                ? TreasuryProcessingStatus.TRANSMITTED
                : TreasuryProcessingStatus.ACKNOWLEDGED;
    var current = target == TreasuryProcessingStatus.UNCERTAIN ? batch : sent(batch);
    if (current.processingStatus() != target) follow(current, target);
  }

  /** A batch whose orders were answered while others were still leaving has been sent by now. */
  private TreasuryBatch sent(TreasuryBatch batch) {
    return batch.processingStatus() == TreasuryProcessingStatus.TRANSMITTING
        ? follow(batch, TreasuryProcessingStatus.TRANSMITTED)
        : batch;
  }

  private TreasuryBatch follow(TreasuryBatch batch, TreasuryProcessingStatus next) {
    return move(batch, next, batch.authorizationStatus(), null, "It follows its lines.", null);
  }

  /** Locks in id order, so that overlapping requests cannot deadlock, and keeps that order. */
  private List<TreasuryTransaction> lockTransactions(List<Long> ids) {
    List<Object> arguments = new ArrayList<>();
    arguments.add(access.hierarchy());
    arguments.addAll(ids);
    var transactions =
        jdbc.query(
            "SELECT x.* FROM m_treasury_transaction x WHERE"
                + TreasuryAccess.VISIBLE
                + " AND x.id IN ("
                + placeholders(ids.size())
                + ") ORDER BY x.id FOR UPDATE",
            JdbcTreasuryTransactionStore.MAPPER,
            arguments.toArray());
    if (transactions.size() != ids.size()) {
      var found = transactions.stream().map(TreasuryTransaction::id).collect(Collectors.toSet());
      throw new TreasuryErrors.NotFound(
          "transaction", ids.stream().filter(id -> !found.contains(id)).findFirst().orElseThrow());
    }
    return transactions;
  }

  private List<TreasuryTransaction> transactions(long batchId, String condition) {
    return jdbc.query(
        "SELECT t.* FROM m_treasury_batch_item i JOIN m_treasury_transaction t ON t.id ="
            + " i.transaction_id WHERE i.batch_id = ? AND "
            + condition
            + " ORDER BY i.line_number",
        JdbcTreasuryTransactionStore.MAPPER,
        batchId);
  }

  private List<TreasuryBatchItem> items(long batchId, String condition) {
    return jdbc.query(
        "SELECT i.* FROM m_treasury_batch_item i WHERE i.batch_id = ? AND "
            + condition
            + " ORDER BY i.line_number",
        ITEM_MAPPER,
        batchId);
  }

  private long count(long batchId, String condition) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM m_treasury_batch_item WHERE batch_id = ? AND " + condition,
        Long.class,
        batchId);
  }

  /** Every order needs its payee, and the customer's account exactly when the customer pays. */
  private void requirePayees(List<TreasuryTransaction> transactions) {
    Map<Long, Boolean> funded = new HashMap<>();
    jdbc.query(
        "SELECT transaction_id, savings_account_id FROM m_treasury_stp_payment WHERE transaction_id"
            + " IN ("
            + placeholders(transactions.size())
            + ")",
        rs -> {
          funded.put(
              rs.getLong("transaction_id"),
              TreasuryJdbc.nullableLong(rs, "savings_account_id") != null);
        },
        transactions.stream().map(TreasuryTransaction::id).toArray());
    for (var t : transactions)
      if (!Objects.equals(
          funded.get(t.id()), StpOutboundTransactionService.isPaidByCustomer(t.type())))
        throw refused(
            "transaction.not.eligible",
            "Transaction "
                + t.internalReference()
                + " is not eligible: "
                + (funded.containsKey(t.id()) ? "PAYING_ACCOUNT_MISMATCH" : "PAYEE_MISSING")
                + ".");
  }

  /** Fingerprints of the payees of STP orders, by movement. */
  private Map<Long, String> payees(List<TreasuryTransaction> transactions) {
    var orders =
        transactions.stream()
            .filter(t -> t.executionMode() == TreasuryExecutionMode.PAYMENT_ORDER)
            .map(TreasuryTransaction::id)
            .toList();
    Map<Long, String> payees = new HashMap<>();
    if (!orders.isEmpty())
      jdbc.query(
          "SELECT transaction_id, fingerprint FROM m_treasury_stp_payment WHERE transaction_id IN ("
              + placeholders(orders.size())
              + ")",
          rs -> {
            payees.put(rs.getLong("transaction_id"), rs.getString("fingerprint"));
          },
          orders.toArray());
    return payees;
  }

  private String contentHash(
      String serviceCode,
      String accountReference,
      String layoutVersion,
      long configurationVersion,
      List<TreasuryTransaction> transactions) {
    List<Object> content =
        new ArrayList<>(
            List.of(serviceCode, accountReference, layoutVersion, configurationVersion));
    var payees = payees(transactions);
    for (var t : transactions) {
      content.add(t.internalReference());
      content.add(t.type());
      content.add(t.currencyCode());
      content.add(t.amount());
      content.add(t.clientId());
      content.add(t.loanId());
      content.add(t.accessoryId());
      content.add(t.sourceAccountReference());
      content.add(t.destinationAccountReference());
      // Files already signed must keep their hash, so only orders carry their payee.
      if (t.executionMode() == TreasuryExecutionMode.PAYMENT_ORDER) content.add(payees.get(t.id()));
    }
    return TreasuryInput.fingerprint(content.toArray());
  }

  private static RuntimeException notAllowed(TreasuryBatch batch, TreasuryProcessingStatus next) {
    return refused(
        "transition.not.allowed",
        "A batch that is "
            + batch.processingStatus()
            + " and "
            + batch.authorizationStatus()
            + " cannot become "
            + next
            + ".");
  }
}
