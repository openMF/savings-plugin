/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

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
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
class InvestmentApplicationAccess {
  private final JdbcTemplate jdbc;
  private final PlatformSecurityContext security;
  private final InvestmentRateTime time;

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
            "SELECT a.*,o.hierarchy AS office_hierarchy FROM m_investment_application a JOIN m_client c ON c.id=a.client_id"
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
            "SELECT * FROM m_investment_application"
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
    audit(row, actor, "APPLICATION_CREATED", List.of());
    return row.application();
  }

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Application storeRevision(Stored row, Actor actor, long expectedRevision) {
    var current = get(row.application().applicationId(), actor, true).application();
    if (current.revision() != expectedRevision) throw new Conflict("APPLICATION_REVISION_CONFLICT");
    requireActive(activeClient(current.request().clientId(), actor, false));
    update(row, expectedRevision);
    audit(row, actor, "APPLICATION_UPDATED", List.of());
    return row.application();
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
            + " revision,policy_revision,rate_version,created_by,created_at_utc,updated_at_utc)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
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
        actor.id(),
        a.createdAtUtc(),
        a.updatedAtUtc());
  }

  private void update(Stored row, long expectedRevision) {
    var a = row.application();
    if (jdbc.update(
            "UPDATE m_investment_application SET product_id=?,funding_account_id=?,request_json=?,"
                + "native_product_json=?,investment_type=?,currency_code=?,revision=?,policy_revision=?,rate_version=?,"
                + "updated_at_utc=? WHERE id=? AND revision=?",
            a.request().productId(),
            a.request().fundingAccountId(),
            JSON.toJson(a.request()),
            JSON.toJson(row.nativeProduct()),
            a.investmentType().name(),
            a.currencyCode(),
            a.revision(),
            a.policyRevision(),
            a.rateVersion(),
            a.updatedAtUtc(),
            a.applicationId(),
            expectedRevision)
        != 1) throw new Conflict("APPLICATION_REVISION_CONFLICT");
  }

  void audit(Stored stored, Actor actor, String event, List<Blocker> blockers) {
    var a = stored.application();
    jdbc.update(
        "INSERT INTO m_investment_application_audit (application_id,actor_id,tenant_identifier,event,"
            + "recorded_at_utc,business_date,application_revision,policy_revision,rate_version,blockers_json,request_snapshot,native_product_snapshot)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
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
        JSON.toJson(stored.nativeProduct()));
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
                "APPLICATION_CREATED".equals(rs.getString("event")) ? null : Status.DRAFT,
                Status.DRAFT,
                rs.getLong("actor_id"),
                rs.getString("tenant_identifier"),
                rs.getString("recorded_at_utc"),
                rs.getString("business_date"),
                rs.getLong("application_revision"),
                rs.getLong("policy_revision"),
                number(rs, "rate_version"),
                List.of(JSON.fromJson(rs.getString("blockers_json"), Blocker[].class))),
        id,
        after,
        limit);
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
    return new Stored(
        new Application(
            rs.getString("id"),
            JSON.fromJson(rs.getString("request_json"), Request.class),
            InvestmentProductData.InvestmentType.valueOf(rs.getString("investment_type")),
            rs.getString("currency_code"),
            rs.getLong("revision"),
            Status.DRAFT,
            null,
            null,
            rs.getLong("policy_revision"),
            number(rs, "rate_version"),
            FundingStatus.NOT_STARTED,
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
