/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
class InvestmentApplicationAccess {
  private static final String CREATED = "APPLICATION_CREATED";
  private final JdbcTemplate jdbc;
  private final PlatformSecurityContext security;
  private final InvestmentRateTime time;

  /** The latest servicing cycle names the native account; only an opened application has one. */
  private static final String NATIVE_ACCOUNT =
      "(SELECT c.native_account_id FROM m_investment_servicing_cycle c WHERE a.status='ACTIVE'"
          + " AND c.application_id=a.id AND c.tenant_identifier=a.tenant_identifier"
          + " ORDER BY c.cycle_number DESC LIMIT 1)";

  private static final String COLUMNS =
      "a.*,"
          + NATIVE_ACCOUNT
          + " AS native_account_id,(SELECT n.status_enum FROM m_savings_account n WHERE n.id="
          + NATIVE_ACCOUNT
          + ") AS native_status";

  record Actor(long id, String tenant, String office) {}

  record Stored(
      Application application,
      InvestmentProductData.NativeProduct nativeProduct,
      String requestFingerprint) {}

  Actor authorize(String permission) {
    AppUser user = security.authenticatedUser();
    user.validateHasPermissionTo(permission);
    var tenant = ThreadLocalContextUtil.getTenant();
    if (tenant == null
        || tenant.getTenantIdentifier() == null
        || tenant.getTenantIdentifier().isBlank()
        || user.getId() == null
        || user.getId() < 1
        || user.getOffice() == null
        || user.getOffice().getHierarchy() == null
        || user.getOffice().getHierarchy().isBlank())
      throw new AccessDeniedException("Authenticated actor, tenant and office required.");
    return new Actor(user.getId(), tenant.getTenantIdentifier(), user.getOffice().getHierarchy());
  }

  boolean activeClient(long client, Actor actor, boolean lock) {
    var rows =
        jdbc.query(
            "SELECT c.status_enum,o.hierarchy FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE c.id=?"
                + (lock ? " FOR UPDATE" : ""),
            (rs, n) -> new ClientScope(rs.getInt(1), rs.getString(2)),
            client);
    if (rows.isEmpty()
        || rows.getFirst().hierarchy() == null
        || !rows.getFirst().hierarchy().startsWith(actor.office()))
      throw new ClientNotFoundException(client);
    return rows.getFirst().status() == ClientStatus.ACTIVE.getValue();
  }

  Stored get(String id, Actor actor, boolean lock) {
    if (id == null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw notFound();
    var records =
        jdbc.query(
            "SELECT "
                + COLUMNS
                + ",o.hierarchy AS office_hierarchy FROM m_investment_application a JOIN m_client c ON c.id=a.client_id"
                + " JOIN m_office o ON o.id=c.office_id WHERE a.id=? AND a.tenant_identifier=?"
                + (lock ? " FOR UPDATE" : ""),
            (rs, n) -> {
              var office = rs.getString("office_hierarchy");
              if (office == null || !office.startsWith(actor.office())) throw notFound();
              return map(rs, n);
            },
            id,
            actor.tenant());
    if (records.isEmpty()) throw notFound();
    return records.getFirst();
  }

  private Stored byKey(Actor actor, Request request) {
    if (request.requestKey() == null) return null;
    var rows =
        jdbc.query(
            "SELECT "
                + COLUMNS
                + " FROM m_investment_application a"
                + " WHERE tenant_identifier=? AND client_id=? AND created_by=? AND request_key_hash=?",
            this::map,
            actor.tenant(),
            request.clientId(),
            actor.id(),
            hashKey(request));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Application store(Stored row, Actor actor) {
    var request = row.application().request();
    // This lock never nests a native Main Account policy lock.
    requireActive(activeClient(request.clientId(), actor, true));
    var existing = replay(actor, request, row.requestFingerprint());
    if (existing != null) return existing;
    insert(row, actor);
    audit(row, actor, CREATED, List.of());
    return row.application();
  }

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Application storeRevision(Stored row, Actor actor, long expectedRevision) {
    var current = get(row.application().applicationId(), actor, true).application();
    if (current.revision() != expectedRevision) throw new Conflict("APPLICATION_REVISION_CONFLICT");
    requireDraft(current);
    requireActive(activeClient(current.request().clientId(), actor, false));
    update(row, expectedRevision);
    audit(row, actor, "APPLICATION_UPDATED", List.of());
    return row.application();
  }

  /** Submitted and opened applications are frozen: their reviewed content can no longer change. */
  static void requireDraft(Application application) {
    if (application.applicationStatus() != Status.DRAFT)
      throw new Conflict("APPLICATION_NOT_EDITABLE");
  }

  /**
   * Locks only the application row, so a long authorization never blocks work on the customer's
   * office. The caller supplies the transaction.
   */
  Stored lock(String id, Actor actor) {
    get(id, actor, false);
    jdbc.queryForObject(
        "SELECT id FROM m_investment_application WHERE id=? AND tenant_identifier=? FOR UPDATE",
        String.class,
        id,
        actor.tenant());
    return get(id, actor, false);
  }

  /** Records a status change and its evidence. The reviewed revision itself does not change. */
  Stored transition(Stored stored, Actor actor, Status target, String event, JsonObject detail) {
    var id = stored.application().applicationId();
    var previous = stored.application().applicationStatus();
    var now = time.now().toString();
    boolean submission = target == Status.PENDING_AUTHORIZATION;
    if (jdbc.update(
            "UPDATE m_investment_application SET status=?,"
                + (submission
                    ? "submitted_by=?,submitted_at_utc=?,decided_by=NULL,decided_at_utc=NULL"
                    : "decided_by=?,decided_at_utc=?")
                + ",updated_at_utc=? WHERE id=? AND status=? AND revision=?",
            target.name(),
            actor.id(),
            now,
            now,
            id,
            previous.name(),
            stored.application().revision())
        != 1) throw new Conflict("APPLICATION_STATUS_CONFLICT");
    var changed = get(id, actor, false);
    audit(changed, actor, event, List.of(), previous, detail);
    return changed;
  }

  /** Everyone who prepared what is being authorized. None of them may authorize it. */
  boolean contributed(String id, long actor) {
    return jdbc.queryForObject(
            "SELECT (SELECT COUNT(*) FROM m_investment_application_audit WHERE application_id=? AND actor_id=?"
                + " AND event IN ('APPLICATION_CREATED','APPLICATION_UPDATED','APPLICATION_SUBMITTED',"
                + "'CONTRACT_DOCUMENT_LINKED'))"
                + "+(SELECT COUNT(*) FROM m_investment_beneficiary_revision WHERE application_id=? AND actor_id=?)"
                + "+(SELECT COUNT(*) FROM m_investment_contract_version WHERE application_id=? AND actor_id=?)",
            Long.class,
            id,
            actor,
            id,
            actor,
            id,
            actor)
        > 0;
  }

  Application replay(Actor actor, Request request, String fingerprint) {
    var previous = byKey(actor, request);
    if (previous == null) return null;
    if (!fingerprint.equals(previous.requestFingerprint()))
      throw new Conflict("REQUEST_KEY_REUSED_WITH_DIFFERENT_INPUT");
    return previous.application();
  }

  static void requireActive(boolean active) {
    if (!active) throw invalid("clientId", "An active customer is required.");
  }

  private void insert(Stored row, Actor actor) {
    var a = row.application();
    jdbc.update(
        "INSERT INTO m_investment_application (id,tenant_identifier,client_id,product_id,funding_account_id,"
            + " request_key_hash,request_fingerprint,request_json,native_product_json,investment_type,currency_code,"
            + " revision,policy_revision,rate_version,annual_rate_percent,created_by,created_at_utc,updated_at_utc)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        a.applicationId(),
        actor.tenant(),
        a.request().clientId(),
        a.request().productId(),
        a.request().fundingAccountId(),
        hashKey(a.request()),
        row.requestFingerprint(),
        JSON.toJson(a.request()),
        JSON.toJson(row.nativeProduct()),
        a.investmentType().name(),
        a.currencyCode(),
        a.revision(),
        a.policyRevision(),
        a.rateVersion(),
        a.annualRatePercent(),
        actor.id(),
        a.createdAtUtc(),
        a.updatedAtUtc());
  }

  private void update(Stored row, long expectedRevision) {
    var a = row.application();
    if (jdbc.update(
            "UPDATE m_investment_application SET product_id=?,funding_account_id=?,request_json=?,"
                + "native_product_json=?,investment_type=?,currency_code=?,revision=?,policy_revision=?,rate_version=?,"
                + "annual_rate_percent=?,updated_at_utc=? WHERE id=? AND revision=?",
            a.request().productId(),
            a.request().fundingAccountId(),
            JSON.toJson(a.request()),
            JSON.toJson(row.nativeProduct()),
            a.investmentType().name(),
            a.currencyCode(),
            a.revision(),
            a.policyRevision(),
            a.rateVersion(),
            a.annualRatePercent(),
            a.updatedAtUtc(),
            a.applicationId(),
            expectedRevision)
        != 1) throw new Conflict("APPLICATION_REVISION_CONFLICT");
  }

  void audit(Stored stored, Actor actor, String event, List<Blocker> blockers) {
    var status = stored.application().applicationStatus();
    audit(stored, actor, event, blockers, CREATED.equals(event) ? null : status, null);
  }

  void audit(
      Stored stored,
      Actor actor,
      String event,
      List<Blocker> blockers,
      Status previous,
      JsonObject detail) {
    var a = stored.application();
    jdbc.update(
        "INSERT INTO m_investment_application_audit (application_id,actor_id,tenant_identifier,event,"
            + "recorded_at_utc,business_date,application_revision,policy_revision,rate_version,blockers_json,request_snapshot,native_product_snapshot,"
            + "previous_status,status,detail_json)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        a.applicationId(),
        actor.id(),
        actor.tenant(),
        event,
        time.now().toString(),
        Objects.toString(ThreadLocalContextUtil.getBusinessDate(), null),
        a.revision(),
        a.policyRevision(),
        a.rateVersion(),
        JSON.toJson(blockers),
        JSON.toJson(a.request()),
        JSON.toJson(stored.nativeProduct()),
        previous == null ? null : previous.name(),
        a.applicationStatus().name(),
        detail == null ? null : detail.toString());
  }

  List<Audit> history(String id, long after, int limit) {
    page(after, limit);
    return jdbc.query(
        "SELECT * FROM m_investment_application_audit WHERE application_id=? AND id>? ORDER BY id LIMIT ?",
        (rs, n) ->
            new Audit(
                rs.getLong("id"),
                id,
                rs.getString("event"),
                previous(rs.getString("event"), rs.getString("previous_status")),
                Status.valueOf(rs.getString("status")),
                rs.getLong("actor_id"),
                rs.getString("tenant_identifier"),
                rs.getString("recorded_at_utc"),
                rs.getString("business_date"),
                rs.getLong("application_revision"),
                rs.getLong("policy_revision"),
                number(rs, "rate_version"),
                List.of(JSON.fromJson(rs.getString("blockers_json"), Blocker[].class)),
                rs.getString("detail_json") == null
                    ? null
                    : JsonParser.parseString(rs.getString("detail_json"))),
        id,
        after,
        limit);
  }

  /** Audit rows older than the lifecycle recorded no previous status: they all describe a draft. */
  private static Status previous(String event, String recorded) {
    if (recorded != null) return Status.valueOf(recorded);
    return CREATED.equals(event) ? null : Status.DRAFT;
  }

  static void page(long after, int limit) {
    if (after < 0 || limit < 1 || limit > 100)
      throw invalid("pagination", "A nonnegative cursor and limit between 1 and 100 are required.");
  }

  private static String hashKey(Request request) {
    return request.requestKey() == null ? null : digest(request.requestKey());
  }

  static String digest(String data) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 support is required.", e);
    }
  }

  private Stored map(ResultSet rs, int n) throws SQLException {
    var status = Status.valueOf(rs.getString("status"));
    var nativeStatus = number(rs, "native_status");
    return new Stored(
        new Application(
            rs.getString("id"),
            JSON.fromJson(rs.getString("request_json"), Request.class),
            InvestmentProductData.InvestmentType.valueOf(rs.getString("investment_type")),
            rs.getString("currency_code"),
            rs.getLong("revision"),
            status,
            number(rs, "native_account_id"),
            nativeStatus == null
                ? null
                : SavingsAccountStatusType.fromInt(nativeStatus.intValue()).name(),
            rs.getLong("policy_revision"),
            number(rs, "rate_version"),
            rs.getBigDecimal("annual_rate_percent"),
            status == Status.ACTIVE ? FundingStatus.FUNDED : FundingStatus.NOT_STARTED,
            rs.getString("created_at_utc"),
            rs.getString("updated_at_utc")),
        JSON.fromJson(
            rs.getString("native_product_json"), InvestmentProductData.NativeProduct.class),
        rs.getString("request_fingerprint"));
  }

  private static Long number(ResultSet rs, String field) throws SQLException {
    var number = (Number) rs.getObject(field);
    return number == null ? null : number.longValue();
  }

  private static AbstractPlatformResourceNotFoundException notFound() {
    return new AbstractPlatformResourceNotFoundException(
        "error.msg.investment.application.not.found", "Investment application not found.") {};
  }

  private record ClientScope(int status, String hierarchy) {}
}
