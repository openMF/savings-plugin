/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryReferences.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JdbcTreasuryTransactionStore implements TreasuryTransactionStore {
  private static final String SELECT =
      "SELECT x.* FROM m_treasury_transaction x WHERE" + TreasuryAccess.VISIBLE;

  static final RowMapper<TreasuryTransaction> MAPPER =
      (rs, row) ->
          new TreasuryTransaction(
              rs.getLong("id"),
              rs.getString("internal_reference"),
              rs.getString("source_system"),
              rs.getString("source_category"),
              rs.getLong("office_id"),
              TreasuryJdbc.date(rs, "business_date"),
              TreasuryTransactionType.valueOf(rs.getString("transaction_type")),
              TreasuryClassification.valueOf(rs.getString("classification")),
              TreasuryDirection.valueOf(rs.getString("direction")),
              TreasuryChannel.valueOf(rs.getString("channel")),
              TreasuryExecutionMode.valueOf(rs.getString("execution_mode")),
              rs.getString("currency_code"),
              rs.getBigDecimal("amount"),
              TreasuryJdbc.nullableLong(rs, "client_id"),
              TreasuryJdbc.nullableLong(rs, "loan_id"),
              TreasuryJdbc.nullableLong(rs, "accessory_id"),
              rs.getString("source_account_reference"),
              rs.getString("destination_account_reference"),
              rs.getString("external_reference"),
              TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
              TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
              TreasuryReconciliationStatus.valueOf(rs.getString("reconciliation_status")),
              rs.getLong("created_by"),
              rs.getLong("updated_by"),
              TreasuryJdbc.instant(rs, "created_at"),
              TreasuryJdbc.instant(rs, "updated_at"),
              rs.getLong("version"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryTransactionClassifier classifier;
  private final JdbcCreditAccessoryReferences accessories;
  private final TreasuryReferences references;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional
  public TreasuryTransaction record(NewTransaction request) {
    if (request.executionMode() == TreasuryExecutionMode.PAYMENT_ORDER)
      throw invalid("executionMode", "STP orders are recorded as STP payments, with their payee.");
    if (request.idempotencyKey() != null
        && request.idempotencyKey().startsWith(StpInboundTransactionService.KEY))
      throw invalid("idempotencyKey", "This prefix is reserved for the deposits STP reports.");
    return recordChecked(request);
  }

  /** For orders to STP and the deposits it reports, whose services check what this cannot know. */
  TreasuryTransaction recordStp(NewTransaction request) {
    return recordChecked(request);
  }

  private TreasuryTransaction recordChecked(NewTransaction request) {
    long actor = access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    var configuration = configurations.requireEnabled();
    validate(request);
    if (!configuration.configuration().currencies().contains(request.currencyCode()))
      throw invalid("currencyCode", "The currency is not configured.");
    TreasuryInput.amount("amount", request.amount(), access.currencyDigits(request.currencyCode()));
    access.requireOffice(request.officeId());

    String hash = fingerprint(request);
    var earlier =
        jdbc.queryForList(
            "SELECT id, request_hash FROM m_treasury_transaction WHERE source_system = ? AND"
                + " idempotency_key = ?",
            request.sourceSystem(),
            request.idempotencyKey());
    if (!earlier.isEmpty()) {
      if (!hash.equals(earlier.getFirst().get("request_hash")))
        throw new TreasuryErrors.Conflict("The idempotency key was used for another request.");
      return get(((Number) earlier.getFirst().get("id")).longValue(), false);
    }

    if (request.clientId() != null && access.clientOffice(request.clientId()) != request.officeId())
      throw invalid("officeId", "It must be the client's own office.");
    if (request.loanId() != null)
      access.requireLoan(request.loanId(), request.clientId(), request.currencyCode());
    Long accessoryId = accessory(request);
    var result =
        classifier.classify(
            configuration.configuration(),
            new TreasuryTransactionClassifier.Evidence(
                request.sourceSystem(),
                request.sourceCategory(),
                request.direction(),
                request.channel(),
                request.clientId() != null,
                request.loanId() != null,
                accessoryId != null));

    var authorization =
        request.executionMode() == TreasuryExecutionMode.EXTERNAL
            ? TreasuryAuthorizationStatus.NOT_REQUIRED
            : TreasuryAuthorizationStatus.UNSUBMITTED;
    String reference = references.next(Scope.TRANSACTION, TreasuryAccess.today());
    var now = TreasuryAccess.now();
    long id =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_transaction(internal_reference, source_system,"
                + " source_category, idempotency_key, request_hash, office_id, business_date,"
                + " transaction_type, classification, direction, channel, execution_mode,"
                + " currency_code, amount, client_id, loan_id, accessory_id,"
                + " source_account_reference, destination_account_reference, external_reference,"
                + " processing_status, authorization_status, reconciliation_status, created_by,"
                + " updated_by, created_at, updated_at, version)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', ?,"
                + " 'PENDING', ?, ?, ?, ?, 0)",
            reference,
            request.sourceSystem(),
            request.sourceCategory(),
            request.idempotencyKey(),
            hash,
            request.officeId(),
            request.businessDate(),
            result.type().name(),
            result.type().classification().name(),
            request.direction().name(),
            request.channel().name(),
            request.executionMode().name(),
            request.currencyCode(),
            request.amount(),
            request.clientId(),
            request.loanId(),
            accessoryId,
            request.sourceAccountReference(),
            request.destinationAccountReference(),
            request.externalReference(),
            authorization.name(),
            actor,
            actor,
            now,
            now);
    var transaction = get(id, false);
    Map<String, Object> details = new HashMap<>();
    details.put("configurationVersion", configuration.version());
    details.put("ruleId", result.ruleId());
    details.put("result", result.code());
    audit.record(
        entry(transaction, Type.TRANSACTION_RECORDED)
            .dimension(Dimension.CLASSIFICATION)
            .to(result.type())
            .details(details)
            .build());
    return transaction;
  }

  @Override
  @Transactional
  public TreasuryTransaction classify(
      long id, long expectedVersion, TreasuryTransactionType type, String reason) {
    long actor = access.authorize(TreasuryAccess.CLASSIFY_TRANSACTION);
    configurations.requireEnabled();
    TreasuryInput.required("type", type);
    TreasuryInput.reason(reason);
    var current = current(id, expectedVersion);
    if (type == TreasuryTransactionType.UNCLASSIFIED || type == current.type())
      throw invalid("type", "State a different transaction type.");
    // Batch lines pin the classification they were signed under, including closed batches.
    if (everBatched(id))
      throw refused(
          "classification.final", "A transaction that was in a batch cannot be reclassified.");
    if (current.processingStatus() == TreasuryProcessingStatus.CANCELLED
        || current.reconciliationStatus() == TreasuryReconciliationStatus.RECONCILED)
      throw refused("classification.final", "The transaction is closed.");
    String contradiction =
        type.contradiction(
            current.direction(),
            current.channel(),
            current.clientId() != null,
            current.loanId() != null,
            current.accessoryId() != null);
    if (contradiction != null)
      throw refused(
          "classification.contradicted",
          "The transaction does not fit this type: " + contradiction + ".");
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_transaction SET transaction_type = ?, classification = ?,"
                + " updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ? AND version"
                + " = ?",
            type.name(),
            type.classification().name(),
            actor,
            TreasuryAccess.now(),
            id,
            expectedVersion));
    audit.record(
        entry(current, Type.TRANSACTION_CLASSIFIED)
            .dimension(Dimension.CLASSIFICATION)
            .from(current.type())
            .to(type)
            .reason(reason)
            .build());
    return get(id, false);
  }

  /** A visible movement for the jobs, whose user may lack permission to read. */
  TreasuryTransaction recorded(long id) {
    return get(id, true);
  }

  /**
   * Gives an unclassified deposit the customer that was found for it later. The same rules classify
   * it as if the customer had been known from the start.
   */
  TreasuryTransaction identify(long id, long clientId, String destinationAccountReference) {
    long actor = access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    var configuration = configurations.requireEnabled();
    TreasuryInput.optionalAccount("destinationAccountReference", destinationAccountReference);
    var current = get(id, true);
    var result =
        classifier.classify(
            configuration.configuration(),
            new TreasuryTransactionClassifier.Evidence(
                current.sourceSystem(),
                current.sourceCategory(),
                current.direction(),
                current.channel(),
                true,
                false,
                false));
    if (current.classification() != TreasuryClassification.UNCLASSIFIED
        || current.clientId() != null
        || result.type() == TreasuryTransactionType.UNCLASSIFIED)
      throw refused("classification.final", "The customer of this movement cannot be stated now.");
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_transaction SET client_id = ?, office_id = ?, transaction_type = ?,"
                + " classification = ?, destination_account_reference = ?, updated_by = ?,"
                + " updated_at = ?, version = version + 1 WHERE id = ? AND version = ?",
            clientId,
            access.clientOffice(clientId),
            result.type().name(),
            result.type().classification().name(),
            destinationAccountReference,
            actor,
            TreasuryAccess.now(),
            id,
            current.version()));
    var identified = get(id, false);
    Map<String, Object> details = new HashMap<>();
    details.put("configurationVersion", configuration.version());
    details.put("ruleId", result.ruleId());
    audit.record(
        entry(identified, Type.TRANSACTION_CLASSIFIED)
            .dimension(Dimension.CLASSIFICATION)
            .from(current.type())
            .to(result.type())
            .reason("The customer's account was identified.")
            .details(details)
            .build());
    return identified;
  }

  @Override
  @Transactional
  public TreasuryTransaction advance(
      long id,
      long expectedVersion,
      TreasuryProcessingStatus next,
      String externalReference,
      String reason) {
    long actor = access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    configurations.requireEnabled();
    TreasuryInput.required("next", next);
    TreasuryInput.optionalExternalReference(externalReference);
    if (next.isReleased() || next == TreasuryProcessingStatus.DRAFT || reason != null)
      TreasuryInput.reason(reason);
    var current = current(id, expectedVersion);
    var from = current.processingStatus();
    boolean external = current.executionMode() == TreasuryExecutionMode.EXTERNAL;
    boolean allowed =
        external
            ? from.canTransitionTo(next, TreasuryExecutionMode.EXTERNAL)
            : switch (next) {
              case CANCELLED -> from == TreasuryProcessingStatus.DRAFT && !liveInBatch(id);
              case DRAFT ->
                  from == TreasuryProcessingStatus.REJECTED
                      || from == TreasuryProcessingStatus.FAILED;
              default -> false;
            };
    if (!allowed)
      throw refused(
          "transition.not.allowed", "A transaction cannot go from " + from + " to " + next + ".");
    var authorization =
        external
            ? TreasuryAuthorizationStatus.NOT_REQUIRED
            : TreasuryAuthorizationStatus.UNSUBMITTED;
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_transaction SET processing_status = ?, authorization_status = ?,"
                + " external_reference = COALESCE(?, external_reference), updated_by = ?,"
                + " updated_at = ?, version = version + 1 WHERE id = ? AND version = ?",
            next.name(),
            authorization.name(),
            externalReference,
            actor,
            TreasuryAccess.now(),
            id,
            expectedVersion));
    audit.record(
        entry(current, Type.STATUS_CHANGED)
            .dimension(Dimension.PROCESSING)
            .from(from)
            .to(next)
            .reason(reason)
            .build());
    return get(id, false);
  }

  @Override
  @Transactional
  public TreasuryTransaction reconcile(
      long id, long expectedVersion, TreasuryReconciliationStatus next, String reason) {
    long actor = access.authorize(TreasuryAccess.RECONCILE_TRANSACTION);
    configurations.requireEnabled();
    TreasuryInput.required("next", next);
    if (next != TreasuryReconciliationStatus.RECONCILED || reason != null)
      TreasuryInput.reason(reason);
    var current = current(id, expectedVersion);
    if (!current.reconciliationStatus().canTransitionTo(next, current.processingStatus())
        || (next == TreasuryReconciliationStatus.RECONCILED
            && current.classification() == TreasuryClassification.UNCLASSIFIED))
      throw refused(
          "reconciliation.not.allowed",
          "Only classified and settled transactions can be reconciled, following the defined"
              + " steps.");
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_transaction SET reconciliation_status = ?, updated_by = ?,"
                + " updated_at = ?, version = version + 1 WHERE id = ? AND version = ?",
            next.name(),
            actor,
            TreasuryAccess.now(),
            id,
            expectedVersion));
    audit.record(
        entry(current, Type.STATUS_CHANGED)
            .dimension(Dimension.RECONCILIATION)
            .from(current.reconciliationStatus())
            .to(next)
            .reason(reason)
            .build());
    return get(id, false);
  }

  @Override
  @Transactional(readOnly = true)
  public TreasuryTransaction find(long id) {
    access.authorize(TreasuryAccess.READ);
    return get(id, false);
  }

  @Override
  @Transactional(readOnly = true)
  public List<TreasuryTransaction> findByExternalReference(
      TreasuryChannel channel, String externalReference) {
    access.authorize(TreasuryAccess.READ);
    TreasuryInput.required("channel", channel);
    TreasuryInput.required("externalReference", externalReference);
    return jdbc.query(
        SELECT + " AND x.channel = ? AND x.external_reference = ? ORDER BY x.id LIMIT ?",
        MAPPER,
        access.hierarchy(),
        channel.name(),
        externalReference,
        TreasuryInput.MAXIMUM_PAGE);
  }

  @Override
  @Transactional(readOnly = true)
  public List<TreasuryTransaction> search(Query query) {
    access.authorize(TreasuryAccess.READ);
    TreasuryInput.page(query.afterId(), query.limit());
    var sql = new StringBuilder(SELECT).append(" AND x.id > ?");
    List<Object> arguments = new ArrayList<>(List.of(access.hierarchy(), query.afterId()));
    Map<String, Object> filters = new LinkedHashMap<>();
    filters.put("business_date", query.businessDate());
    filters.put("channel", TreasuryJdbc.name(query.channel()));
    filters.put("classification", TreasuryJdbc.name(query.classification()));
    filters.put("processing_status", TreasuryJdbc.name(query.processingStatus()));
    filters.put("reconciliation_status", TreasuryJdbc.name(query.reconciliationStatus()));
    filters.forEach(
        (column, value) -> {
          if (value == null) return;
          sql.append(" AND x.").append(column).append(" = ?");
          arguments.add(value);
        });
    arguments.add(query.limit());
    return jdbc.query(sql.append(" ORDER BY x.id LIMIT ?").toString(), MAPPER, arguments.toArray());
  }

  private static void validate(NewTransaction request) {
    TreasuryInput.matching("sourceSystem", request.sourceSystem(), TreasuryInput.CODE);
    TreasuryInput.matching("sourceCategory", request.sourceCategory(), TreasuryInput.CATEGORY);
    TreasuryInput.idempotencyKey(request.idempotencyKey());
    TreasuryInput.required("direction", request.direction());
    TreasuryInput.required("channel", request.channel());
    TreasuryInput.required("executionMode", request.executionMode());
    TreasuryInput.required("currencyCode", request.currencyCode());
    TreasuryInput.optionalAccount("sourceAccountReference", request.sourceAccountReference());
    TreasuryInput.optionalAccount(
        "destinationAccountReference", request.destinationAccountReference());
    TreasuryInput.optionalExternalReference(request.externalReference());
    if (TreasuryInput.required("businessDate", request.businessDate())
        .isAfter(TreasuryAccess.today()))
      throw invalid("businessDate", "It cannot be after the current business date.");
    if (request.loanId() != null && request.clientId() == null)
      throw invalid("clientId", "A loan needs its client.");
    if (request.executionMode() == TreasuryExecutionMode.HOST_TO_HOST
        && (request.channel() != TreasuryChannel.BANORTE
            || request.direction() != TreasuryDirection.OUTGOING
            || request.sourceAccountReference() == null
            || request.destinationAccountReference() == null))
      throw invalid(
          "executionMode",
          "Host-to-host instructions are outgoing Banorte payments with both accounts stated.");
    if (request.executionMode() == TreasuryExecutionMode.PAYMENT_ORDER
        && (request.channel() != TreasuryChannel.STP
            || request.direction() != TreasuryDirection.OUTGOING
            || request.sourceAccountReference() == null
            || request.destinationAccountReference() == null))
      throw invalid("executionMode", "STP orders are outgoing payments with both accounts stated.");
  }

  private Long accessory(NewTransaction request) {
    if (request.accessoryFolio() == null) return null;
    var accessory = accessories.link(request.accessoryFolio());
    if (!Long.valueOf(accessory.clientId()).equals(request.clientId())
        || !Long.valueOf(accessory.loanId()).equals(request.loanId())
        || !accessory.currencyCode().equals(request.currencyCode())
        || accessory.amount().compareTo(request.amount()) != 0)
      throw invalid(
          "accessoryFolio", "The folio was issued for another client, loan, currency or amount.");
    return accessory.id();
  }

  private static String fingerprint(NewTransaction request) {
    return TreasuryInput.fingerprint(
        request.sourceCategory(),
        request.officeId(),
        request.businessDate(),
        request.direction(),
        request.channel(),
        request.executionMode(),
        request.currencyCode(),
        request.amount(),
        request.clientId(),
        request.loanId(),
        request.accessoryFolio(),
        request.sourceAccountReference(),
        request.destinationAccountReference(),
        request.externalReference());
  }

  private TreasuryTransaction current(long id, long expectedVersion) {
    var transaction = get(id, true);
    TreasuryJdbc.requireVersion(transaction.version(), expectedVersion);
    return transaction;
  }

  private TreasuryTransaction get(long id, boolean lock) {
    return jdbc
        .query(
            SELECT + " AND x.id = ?" + (lock ? " FOR UPDATE" : ""), MAPPER, access.hierarchy(), id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("transaction", id));
  }

  private boolean everBatched(long id) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_treasury_batch_item WHERE transaction_id = ?", Long.class, id)
        > 0;
  }

  private boolean liveInBatch(long id) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_treasury_batch_item WHERE active_transaction_id = ?",
            Long.class,
            id)
        > 0;
  }

  static Entry.EntryBuilder entry(TreasuryTransaction transaction, Type type) {
    return Entry.builder()
        .type(type)
        .resource(Resource.TRANSACTION)
        .resourceId(transaction.id())
        .reference(transaction.internalReference())
        .officeId(transaction.officeId());
  }
}
