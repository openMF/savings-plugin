/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import com.google.gson.JsonParser;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuthorization;
import org.apache.fineract.treasury.domain.TreasuryAuthorization.Requirement;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfigurationVersion;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.JdbcTreasuryBatchStore.Staleness;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Action;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Detail;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Event;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Line;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Person;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Problem;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Request;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Signature;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.TypeTotal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side of the signatures: pages of requests and their detail, limited to the user's offices.
 * The actions it offers follow the same rules that the commands enforce, which decide again.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TreasuryAuthorizationInbox {
  static final String READ_CLIENT = "READ_CLIENT";
  private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9._:-]{1,100}");
  private static final String FROM =
      " FROM m_treasury_authorization a JOIN m_treasury_batch x ON x.id = a.batch_id JOIN m_office"
          + " f ON f.id = x.office_id WHERE"
          + TreasuryAccess.VISIBLE;

  private static final Map<String, String> ORDER =
      Map.of(
          "submittedAt", "a.submitted_at",
          "businessDate", "x.business_date",
          "reference", "x.internal_reference",
          "amount", "x.total_amount",
          "transactionCount", "x.transaction_count",
          "currencyCode", "x.currency_code",
          "classification", "x.classification",
          "serviceCode", "x.service_code",
          "officeName", "f.name",
          "status", "a.status");

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryAuthorizationService authorizations;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryLimits limits;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  /**
   * Null filters match everything.
   *
   * @param transactionType matches batches that contain a movement of this type
   * @param reference part of the reference of a batch or of one of its movements
   * @param submittedByMe only requests of the current user
   * @param orderBy one of the documented fields; {@code submittedAt} when null
   * @param sortOrder {@code ASC} or {@code DESC}; {@code DESC} when null
   */
  public record Query(
      LocalDate businessDate,
      TreasuryTransactionType transactionType,
      TreasuryClassification classification,
      TreasuryChannel channel,
      String currencyCode,
      Long officeId,
      TreasuryAuthorizationStatus status,
      String reference,
      boolean submittedByMe,
      int offset,
      int limit,
      String orderBy,
      String sortOrder) {}

  /** Submitted batches of the user's offices. */
  public Page<Request> requests(Query query) {
    access.authorize(TreasuryAccess.READ);
    return page(query, "");
  }

  /** Batches over a limit that a checker referred for exception approval. */
  public Page<Request> exceptions(Query query) {
    access.authorize(TreasuryAccess.APPROVE_EXCEPTION);
    return page(query, " AND a.requirement = 'EXCEPTION' AND a.checker_decision = 'APPROVED'");
  }

  /** The batch of a visible request. */
  public long batchOf(long requestId) {
    access.authorize(TreasuryAccess.READ);
    return jdbc
        .queryForList(
            "SELECT a.batch_id" + FROM + " AND a.id = ?", Long.class, access.hierarchy(), requestId)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("authorization", requestId));
  }

  public Detail detail(long batchId) {
    var authorization = authorizations.find(batchId);
    var batch = batches.get(batchId, false);
    var recorded = limits.recorded(batchId);
    var staleness = open(authorization, batch) ? batches.staleness(batch) : null;
    var request =
        requests(
                List.of(authorization),
                staleness == null ? Map.of() : Map.of(batchId, staleness),
                access.actor())
            .getFirst();
    var people =
        people(
            Stream.of(authorization.checker(), authorization.exceptionApprover())
                .filter(Objects::nonNull)
                .map(TreasuryAuthorization.Signature::userId)
                .toList());
    return new Detail(
        request,
        batch.contentHash(),
        batch.accountReference(),
        batch.layoutVersion(),
        batch.version(),
        totals(batchId),
        recorded.map(r -> r.evaluation().checks()).orElse(List.of()),
        authorization.status() == TreasuryAuthorizationStatus.AUTHORIZED
            ? recorded.map(TreasuryLimits.Recorded::amount).orElse(null)
            : null,
        signature(authorization.checker(), people),
        signature(authorization.exceptionApprover(), people));
  }

  /** Movements of a submitted batch, in file order. */
  public Page<Line> lines(long batchId, int offset, int limit) {
    access.authorize(TreasuryAccess.READ);
    page(offset, limit);
    var batch = batches.get(batchId, false);
    boolean masked = !access.can(READ_CLIENT);
    var lines =
        jdbc.query(
            "SELECT i.line_number, i.processing_status, i.amount, i.currency_code, t.id,"
                + " t.internal_reference, t.transaction_type, t.client_id, t.loan_id,"
                + " t.destination_account_reference, c.folio FROM m_treasury_batch_item i JOIN"
                + " m_treasury_transaction t ON t.id = i.transaction_id LEFT JOIN"
                + " m_treasury_credit_accessory c ON c.id = t.accessory_id WHERE i.batch_id = ?"
                + " ORDER BY i.line_number LIMIT ? OFFSET ?",
            (rs, row) ->
                new Line(
                    rs.getInt("line_number"),
                    rs.getLong("id"),
                    rs.getString("internal_reference"),
                    TreasuryTransactionType.valueOf(rs.getString("transaction_type")),
                    rs.getString("currency_code"),
                    rs.getBigDecimal("amount"),
                    TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                    masked ? null : TreasuryJdbc.nullableLong(rs, "client_id"),
                    masked ? null : TreasuryJdbc.nullableLong(rs, "loan_id"),
                    masked ? null : rs.getString("folio"),
                    masked ? null : rs.getString("destination_account_reference"),
                    masked),
            batchId,
            limit,
            offset);
    return new Page<>(lines, batch.transactionCount());
  }

  /** Every submission, decision and blocked attempt of a batch, oldest first. */
  public List<Event> history(long batchId, long afterId, int limit) {
    access.authorize(TreasuryAccess.READ);
    batches.get(batchId, false);
    return events(Resource.BATCH, batchId, afterId, limit);
  }

  /** Everything that happened to one movement, oldest first. */
  public List<Event> movementHistory(long transactionId, long afterId, int limit) {
    return events(Resource.TRANSACTION, transactionId, afterId, limit);
  }

  /** Every decision about one entry of a bank statement, oldest first. */
  List<Event> statementHistory(long recordId, long afterId, int limit) {
    return events(Resource.STATEMENT_RECORD, recordId, afterId, limit);
  }

  private List<Event> events(Resource resource, long id, long afterId, int limit) {
    var events = audit.history(resource, id, afterId, limit);
    var people = people(events.stream().map(TreasuryAuditEvent::actorId).toList());
    return events.stream()
        .map(
            e ->
                new Event(
                    e.id(),
                    e.type(),
                    e.dimension(),
                    e.fromStatus(),
                    e.toStatus(),
                    people.get(e.actorId()),
                    e.clientIp(),
                    e.businessDate(),
                    e.recordedAt(),
                    e.reason(),
                    e.contentHash(),
                    e.detailsJson() == null ? null : JsonParser.parseString(e.detailsJson())))
        .toList();
  }

  /**
   * The movement without its customer, loan and destination, for users who may not read clients.
   */
  public TreasuryTransaction masked(TreasuryTransaction t) {
    if (access.can(READ_CLIENT)) return t;
    return new TreasuryTransaction(
        t.id(),
        t.internalReference(),
        t.sourceSystem(),
        t.sourceCategory(),
        t.officeId(),
        t.businessDate(),
        t.type(),
        t.classification(),
        t.direction(),
        t.channel(),
        t.executionMode(),
        t.currencyCode(),
        t.amount(),
        null,
        null,
        null,
        t.sourceAccountReference(),
        null,
        t.externalReference(),
        t.processingStatus(),
        t.authorizationStatus(),
        t.reconciliationStatus(),
        t.createdBy(),
        t.updatedBy(),
        t.createdAt(),
        t.updatedAt(),
        t.version());
  }

  private Page<Request> page(Query query, String condition) {
    page(query.offset(), query.limit());
    var where = new StringBuilder(FROM).append(condition);
    List<Object> arguments = new ArrayList<>(List.of(access.hierarchy()));
    filter(where, arguments, " AND x.business_date = ?", query.businessDate());
    filter(
        where, arguments, " AND x.classification = ?", TreasuryJdbc.name(query.classification()));
    filter(where, arguments, " AND x.channel = ?", TreasuryJdbc.name(query.channel()));
    filter(where, arguments, " AND x.currency_code = ?", query.currencyCode());
    filter(where, arguments, " AND x.office_id = ?", query.officeId());
    filter(where, arguments, " AND a.status = ?", TreasuryJdbc.name(query.status()));
    filter(
        where,
        arguments,
        " AND EXISTS (SELECT 1 FROM m_treasury_batch_item i JOIN m_treasury_transaction t ON t.id"
            + " = i.transaction_id WHERE i.batch_id = x.id AND t.transaction_type = ?)",
        TreasuryJdbc.name(query.transactionType()));
    if (query.submittedByMe()) filter(where, arguments, " AND a.maker_id = ?", access.actor());
    if (query.reference() != null) {
      TreasuryInput.matching("reference", query.reference(), REFERENCE);
      // The underscore is the only allowed character that LIKE would treat as a wildcard.
      String part = "%" + query.reference().toUpperCase(Locale.ROOT).replace("_", "!_") + "%";
      where.append(
          " AND (UPPER(x.internal_reference) LIKE ? ESCAPE '!' OR EXISTS (SELECT 1 FROM"
              + " m_treasury_batch_item i JOIN m_treasury_transaction t ON t.id = i.transaction_id"
              + " WHERE i.batch_id = x.id AND UPPER(t.internal_reference) LIKE ? ESCAPE '!'))");
      arguments.add(part);
      arguments.add(part);
    }
    int total = jdbc.queryForObject("SELECT COUNT(*)" + where, Integer.class, arguments.toArray());
    String order = order(query);
    arguments.add(query.limit());
    arguments.add(query.offset());
    var rows =
        jdbc.query(
            "SELECT a.*" + where + order + " LIMIT ? OFFSET ?",
            TreasuryAuthorizationService.MAPPER,
            arguments.toArray());
    return new Page<>(requests(rows, null, access.actor()), total);
  }

  private static void filter(
      StringBuilder where, List<Object> arguments, String condition, Object value) {
    if (value == null) return;
    where.append(condition);
    arguments.add(value);
  }

  private static String order(Query query) {
    String column = ORDER.get(query.orderBy() == null ? "submittedAt" : query.orderBy());
    if (column == null)
      throw invalid("orderBy", "Use one of " + ORDER.keySet().stream().sorted().toList() + ".");
    String direction =
        query.sortOrder() == null ? "DESC" : query.sortOrder().toUpperCase(Locale.ROOT);
    if (!direction.equals("ASC") && !direction.equals("DESC"))
      throw invalid("sortOrder", "Use ASC or DESC.");
    // The id makes the order total, so that no request is repeated or skipped between pages.
    return " ORDER BY " + column + " " + direction + ", a.id " + direction;
  }

  private static void page(int offset, int limit) {
    if (offset < 0 || limit < 1 || limit > TreasuryInput.MAXIMUM_PAGE)
      throw invalid(
          "pagination", "Use offset >= 0 and limit 1-" + TreasuryInput.MAXIMUM_PAGE + ".");
  }

  /**
   * @param known staleness already determined from the content, by batch. When null, only the day
   *     and the configuration are compared
   */
  private List<Request> requests(
      List<TreasuryAuthorization> rows, Map<Long, Staleness> known, long user) {
    var ids = rows.stream().map(TreasuryAuthorization::batchId).toList();
    var found = batches.byIds(ids);
    var recorded = limits.recorded(ids);
    var prepared = batches.preparedBy(user, ids);
    var makers = people(rows.stream().map(TreasuryAuthorization::makerId).toList());
    var offices = offices(found.values());
    var active =
        configurations
            .active()
            .filter(version -> version.configuration().treasuryEnabled())
            .map(TreasuryConfigurationVersion::version)
            .orElse(null);
    var rights =
        new Rights(
            access.can(TreasuryAccess.APPROVE_BATCH),
            access.can(TreasuryAccess.APPROVE_EXCEPTION),
            access.can(TreasuryAccess.CREATE_BATCH));

    List<Request> requests = new ArrayList<>();
    for (var row : rows) {
      var batch = found.get(row.batchId());
      var limit = recorded.get(row.batchId());
      List<Problem> problems = new ArrayList<>();
      if (open(row, batch)) {
        var staleness =
            known != null
                ? known.get(batch.id())
                : JdbcTreasuryBatchStore.staleness(
                    batch.businessDate(), batch.configurationVersion(), active);
        if (staleness != null) problems.add(Problem.valueOf(staleness.name()));
        if (limit == null) problems.add(Problem.LIMITS_NOT_EVALUATED);
      }
      boolean involved = row.makerId() == user || prepared.contains(batch.id());
      requests.add(
          new Request(
              row.id(),
              batch.id(),
              batch.internalReference(),
              batch.businessDate(),
              batch.serviceCode(),
              batch.channel(),
              batch.classification(),
              batch.currencyCode(),
              batch.totalAmount(),
              batch.transactionCount(),
              batch.officeId(),
              offices.get(batch.officeId()),
              makers.get(row.makerId()),
              row.submittedAt(),
              row.status(),
              batch.processingStatus(),
              risk(limit, problems),
              row.requirement(),
              limit == null ? List.of() : limit.evaluation().reasons(),
              row.requirement() == Requirement.EXCEPTION,
              limit == null ? null : limit.exceptionReason(),
              row.policyReference(),
              row.configurationVersion(),
              problems,
              actions(row, batch, rights, user, involved, problems.isEmpty())));
    }
    return requests;
  }

  private static TreasuryRisk risk(TreasuryLimits.Recorded limit, List<Problem> problems) {
    if (limit == null) return TreasuryRisk.UNAVAILABLE;
    return problems.isEmpty() ? limit.evaluation().risk() : TreasuryRisk.RED;
  }

  private record Rights(boolean check, boolean approveException, boolean create) {}

  private static List<Action> actions(
      TreasuryAuthorization request,
      TreasuryBatch batch,
      Rights rights,
      long user,
      boolean involved,
      boolean approvable) {
    List<Action> actions = new ArrayList<>();
    if (request.status() == TreasuryAuthorizationStatus.PENDING_CHECKER
        && rights.check()
        && !involved) {
      if (approvable)
        actions.add(request.requirement() == Requirement.EXCEPTION ? Action.REFER : Action.APPROVE);
      actions.add(Action.REJECT);
    }
    if (request.status() == TreasuryAuthorizationStatus.PENDING_EXCEPTION
        && rights.approveException()
        && !involved
        && request.checker().userId() != user) {
      if (approvable) actions.add(Action.APPROVE_EXCEPTION);
      actions.add(Action.REJECT_EXCEPTION);
    }
    if (open(request, batch) && rights.create()) actions.add(Action.WITHDRAW);
    return actions;
  }

  /** Whether signatures still matter: the batch was neither closed nor handed over to be sent. */
  private static boolean open(TreasuryAuthorization request, TreasuryBatch batch) {
    return switch (request.status()) {
      case PENDING_CHECKER, PENDING_EXCEPTION -> true;
      case AUTHORIZED ->
          batch.processingStatus() == TreasuryProcessingStatus.DRAFT
              || batch.processingStatus() == TreasuryProcessingStatus.READY_FOR_TRANSMISSION;
      default -> false;
    };
  }

  private List<TypeTotal> totals(long batchId) {
    return jdbc.query(
        "SELECT t.transaction_type, COUNT(*) AS lines_count, SUM(i.amount) AS amount FROM"
            + " m_treasury_batch_item i JOIN m_treasury_transaction t ON t.id = i.transaction_id"
            + " WHERE i.batch_id = ? GROUP BY t.transaction_type ORDER BY t.transaction_type",
        (rs, row) ->
            new TypeTotal(
                TreasuryTransactionType.valueOf(rs.getString("transaction_type")),
                rs.getInt("lines_count"),
                rs.getBigDecimal("amount")),
        batchId);
  }

  private static Signature signature(
      TreasuryAuthorization.Signature signature, Map<Long, Person> people) {
    return signature == null
        ? null
        : new Signature(
            people.get(signature.userId()),
            signature.decision(),
            signature.reason(),
            signature.decidedAt());
  }

  private Map<Long, Person> people(Collection<Long> ids) {
    Map<Long, Person> people = new HashMap<>();
    var unique = new HashSet<>(ids);
    if (unique.isEmpty()) return people;
    jdbc.query(
        "SELECT id, username, firstname, lastname FROM m_appuser WHERE id IN " + in(unique),
        rs -> {
          String name =
              (Objects.toString(rs.getString("firstname"), "")
                      + " "
                      + Objects.toString(rs.getString("lastname"), ""))
                  .trim();
          people.put(
              rs.getLong("id"),
              new Person(rs.getLong("id"), rs.getString("username"), name.isEmpty() ? null : name));
        },
        unique.toArray());
    return people;
  }

  private Map<Long, String> offices(Collection<TreasuryBatch> found) {
    Map<Long, String> offices = new HashMap<>();
    Set<Long> ids = new HashSet<>();
    found.forEach(batch -> ids.add(batch.officeId()));
    if (ids.isEmpty()) return offices;
    jdbc.query(
        "SELECT id, name FROM m_office WHERE id IN " + in(ids),
        rs -> {
          offices.put(rs.getLong("id"), rs.getString("name"));
        },
        ids.toArray());
    return offices;
  }

  private static String in(Collection<?> values) {
    return "(" + String.join(", ", Collections.nCopies(values.size(), "?")) + ")";
  }
}
