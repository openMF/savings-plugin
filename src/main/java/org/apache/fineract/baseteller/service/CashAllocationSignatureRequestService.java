/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationSignatureRequestData;
import org.apache.fineract.baseteller.service.CashAllocationSignatureService.Issued;
import org.apache.fineract.baseteller.service.CashAllocationSignatureService.Person;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Signature requests (WEB-1747). The initiator asks a chosen person for the second signature of a
 * cash allocation; that person sees the request in their own session and approves or rejects it.
 * An approval stores a signature that only this request can use, so the allocation names the
 * request instead of a signature number. A request expires after the signature's validity.
 */
@Service
@RequiredArgsConstructor
public class CashAllocationSignatureRequestService {

  public static final String PENDING = "PENDING";
  public static final String APPROVED = "APPROVED";
  public static final String REJECTED = "REJECTED";
  public static final String CANCELLED = "CANCELLED";
  public static final String USED = "USED";
  /** Reported, never stored: a pending or approved request whose time ran out. */
  public static final String EXPIRED = "EXPIRED";

  private static final Gson GSON =
      new GsonBuilder().registerTypeAdapter(LocalDate.class, new DateAdapter()).create();

  private static final String SELECT =
      "SELECT r.id,r.request_json,r.status,r.office_id,o.name office_name,r.initiator_id,"
          + "r.signer_id,r.signer_role,r.created_on_utc,r.expires_on_utc,r.decided_on_utc,"
          + "s.expires_on_utc signature_expires_on_utc FROM m_cash_allocation_signature_request r"
          + " JOIN m_office o ON o.id=r.office_id"
          + " LEFT JOIN m_cash_allocation_signature s ON s.id=r.signature_id";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;
  private final CashAllocationSignatureService signatures;

  /**
   * Asks the given user to sign the request. The signer must be able to sign it as the signature
   * flow requires; a pending request of the same initiator for the same allocation is replaced. A
   * supply may leave the signer out: its receiving cashier is asked.
   */
  @Transactional
  public CashAllocationSignatureRequestData create(
      final CashAllocationRequest request, final Long signerUserId) {
    final AppUser user = context.authenticatedUser();
    final CashAllocationRequest unsigned = unsigned(request);
    signatures.checkRequest(unsigned);
    final Person initiator = signatures.activeInitiator(user.getId());
    if (!signatures.covers(initiator.id(), unsigned.officeId())) {
      throw CashAllocationSignatureService.invalid(
          "office.forbidden", "Office is outside the authenticated user's hierarchy.");
    }
    final Person signer =
        signatures.person(signerUserId != null ? signerUserId : signatures.receiver(unsigned));
    if (signer == null || !signer.eligible()) {
      throw CashAllocationSignatureService.invalid(
          "signature.signer.invalid",
          "signerUserId must be an active user who can sign cash allocations.");
    }
    signatures.checkSigner(unsigned, signer.id(), signer.staffId(), initiator);
    // Only an active source, as the allocation context lists it: asking reveals no other names.
    if (unsigned.fundingSourceId() != null && !activeFundingSource(unsigned.fundingSourceId())) {
      throw CashAllocationSignatureService.invalid(
          "funding.source.invalid", "fundingSourceId must identify an active funding source.");
    }

    final String fingerprint = CashAllocationFingerprint.of(unsigned);
    // One open request per initiator and allocation: concurrent asks by the same initiator wait
    // here, so the later one replaces the earlier instead of both staying pending.
    lockUsers(initiator.id(), signer.id());
    final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    jdbc.update(
        "UPDATE m_cash_allocation_signature_request SET status='CANCELLED',decided_on_utc=:now"
            + " WHERE initiator_id=:initiator AND request_fingerprint=:fingerprint"
            + " AND status='PENDING'",
        Map.of(
            "now", Timestamp.from(now), "initiator", initiator.id(), "fingerprint", fingerprint));
    final KeyHolder key = new GeneratedKeyHolder();
    jdbc.update(
        "INSERT INTO m_cash_allocation_signature_request (request_json,request_fingerprint,"
            + "operation_type,office_id,business_date,currency_code,amount,initiator_id,signer_id,"
            + "signer_role,status,created_on_utc,expires_on_utc) VALUES (:json,:fingerprint,"
            + ":operation,:officeId,:date,:currency,:amount,:initiator,:signer,:role,'PENDING',"
            + ":created,:expires)",
        new MapSqlParameterSource()
            .addValue("json", GSON.toJson(unsigned))
            .addValue("fingerprint", fingerprint)
            .addValue("operation", unsigned.operationType().name())
            .addValue("officeId", unsigned.officeId())
            .addValue("date", unsigned.businessDate())
            .addValue("currency", unsigned.currencyCode().trim().toUpperCase(Locale.ROOT))
            .addValue("amount", unsigned.amount())
            .addValue("initiator", initiator.id())
            .addValue("signer", signer.id())
            .addValue("role", CashAllocationSignatureService.role(unsigned.operationType()))
            .addValue("created", Timestamp.from(now))
            .addValue("expires", Timestamp.from(now.plus(CashAllocationSignatureService.VALIDITY))),
        key,
        new String[] {"id"});
    return find(Objects.requireNonNull(key.getKey()).longValue(), user);
  }

  /** The open requests waiting for the authenticated user's signature, oldest first. */
  public List<CashAllocationSignatureRequestData> assignedToMe() {
    final AppUser user = context.authenticatedUser();
    user.validateHasPermissionTo(CashAllocationSignatureService.SIGN_PERMISSION);
    // One instant for the filter and each row's status: a listed request never reads expired.
    final Instant now = Instant.now();
    return jdbc
        .query(
            SELECT
                + " WHERE r.signer_id=:me AND r.status='PENDING' AND r.expires_on_utc>:now"
                + " ORDER BY r.created_on_utc,r.id",
            Map.of("me", user.getId(), "now", Timestamp.from(now)),
            this::row)
        .stream()
        .map(row -> data(row, now))
        .toList();
  }

  /** A request the authenticated user started or was asked to sign. */
  public CashAllocationSignatureRequestData retrieve(final Long id) {
    return find(id, context.authenticatedUser());
  }

  /** Signs the request as the authenticated user, who must be its signer and still eligible. */
  @Transactional
  public CashAllocationSignatureRequestData approve(final Long id) {
    final AppUser user = context.authenticatedUser();
    CashAllocationSignatureService.checkCanSign(user);
    // Users before the request, as create takes them: the signature issued below references both
    // users, and a re-ask replacing this request holds them while it waits for the request row.
    lockUsers(openInitiatorOf(id, user.getId()), user.getId());
    final Row row = lock(id, "signer_id", user.getId());
    open(row);
    final CashAllocationRequest request = GSON.fromJson(row.json(), CashAllocationRequest.class);
    signatures.checkRequest(request);
    final Person initiator = signatures.activeInitiator(row.initiatorId());
    signatures.checkSigner(request, user.getId(), user.getStaffId(), initiator);
    final Issued issued = signatures.issue(request, initiator.id(), user.getId(), row.signerRole());
    decide(row.id(), APPROVED, issued.id());
    return find(id, user);
  }

  /** Declines the request as its signer; the initiator can then ask someone else. */
  @Transactional
  public CashAllocationSignatureRequestData reject(final Long id) {
    final AppUser user = context.authenticatedUser();
    CashAllocationSignatureService.checkCanSign(user);
    final Row row = lock(id, "signer_id", user.getId());
    open(row);
    decide(row.id(), REJECTED, null);
    return find(id, user);
  }

  /** Withdraws the request as its initiator, before or after approval but before it is used. */
  @Transactional
  public CashAllocationSignatureRequestData cancel(final Long id) {
    final AppUser user = context.authenticatedUser();
    final Row row = lock(id, "initiator_id", user.getId());
    if (!PENDING.equals(row.status()) && !APPROVED.equals(row.status())) {
      throw closed();
    }
    jdbc.update(
        "UPDATE m_cash_allocation_signature_request SET status='CANCELLED',decided_on_utc=:now"
            + " WHERE id=:id",
        Map.of("now", Timestamp.from(Instant.now()), "id", row.id()));
    return find(id, user);
  }

  private static CashAllocationRequest unsigned(final CashAllocationRequest request) {
    return new CashAllocationRequest(
        request.idempotencyKey(),
        request.operationType(),
        request.officeId(),
        request.sourceCashierId(),
        request.destinationCashierId(),
        request.businessDate(),
        request.currencyCode(),
        request.amount(),
        request.denominations(),
        request.note(),
        request.fundingSourceId(),
        null,
        null);
  }

  private CashAllocationSignatureRequestData find(final Long id, final AppUser user) {
    final List<Row> rows =
        jdbc.query(
            SELECT + " WHERE r.id=:id AND (r.initiator_id=:me OR r.signer_id=:me)",
            Map.of("id", id, "me", user.getId()),
            this::row);
    if (rows.isEmpty()) throw new SignatureRequestNotFoundException(id);
    return data(rows.getFirst());
  }

  /**
   * Locks both users' rows, lowest id first, so that every path that needs the pair takes them in
   * the same order and two of them can only wait for each other in turn.
   */
  private void lockUsers(final Long first, final Long second) {
    jdbc.queryForList(
        "SELECT id FROM m_appuser WHERE id IN (:ids) ORDER BY id FOR UPDATE",
        Map.of("ids", List.of(first, second)),
        Long.class);
  }

  /**
   * Who asked, read before the locks: an initiator never changes for a request. A request no longer
   * pending is refused here, before any lock: an approval repeated while the allocation posts would
   * otherwise hold the users that the posting needs while it waits for the request row the posting
   * holds. The request is checked again once it is locked.
   */
  private Long openInitiatorOf(final Long id, final Long signerId) {
    final List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT initiator_id,status,expires_on_utc FROM m_cash_allocation_signature_request"
                + " WHERE id=:id AND signer_id=:signer",
            Map.of("id", id, "signer", signerId));
    if (rows.isEmpty()) throw new SignatureRequestNotFoundException(id);
    final Map<String, Object> row = rows.getFirst();
    if (!PENDING.equals(row.get("status"))
        || !((Timestamp) row.get("expires_on_utc")).toInstant().isAfter(Instant.now())) {
      throw closed();
    }
    return ((Number) row.get("initiator_id")).longValue();
  }

  /** Locks the request for a decision by the user in the given column. */
  private Row lock(final Long id, final String column, final Long userId) {
    final List<Row> rows =
        jdbc.query(
            "SELECT r.id,r.request_json,r.status,r.office_id,NULL office_name,r.initiator_id,"
                + "r.signer_id,r.signer_role,r.created_on_utc,r.expires_on_utc,r.decided_on_utc,"
                + "NULL signature_expires_on_utc FROM m_cash_allocation_signature_request r"
                + " WHERE r.id=:id AND r."
                + column
                + "=:user FOR UPDATE",
            Map.of("id", id, "user", userId),
            this::row);
    if (rows.isEmpty()) throw new SignatureRequestNotFoundException(id);
    return rows.getFirst();
  }

  /** Only a pending request within its time can be decided. */
  private static void open(final Row row) {
    if (!PENDING.equals(row.status()) || !row.expiresOn().isAfter(Instant.now())) {
      throw closed();
    }
  }

  private void decide(final Long id, final String status, final Long signatureId) {
    final MapSqlParameterSource values =
        new MapSqlParameterSource()
            .addValue("status", status)
            .addValue("now", Timestamp.from(Instant.now()))
            .addValue("signature", signatureId)
            .addValue("id", id);
    final int updated =
        jdbc.update(
            "UPDATE m_cash_allocation_signature_request SET status=:status,decided_on_utc=:now,"
                + "signature_id=:signature WHERE id=:id AND status='PENDING'",
            values);
    if (updated != 1) throw closed();
  }

  private static RuntimeException closed() {
    return CashAllocationSignatureService.invalid(
        "signature.request.closed",
        "The signature request is no longer pending: it was decided, cancelled, used or expired.");
  }

  private Row row(final ResultSet rs, final int index) throws SQLException {
    final Timestamp decided = rs.getTimestamp("decided_on_utc");
    final Timestamp signatureExpires = rs.getTimestamp("signature_expires_on_utc");
    return new Row(
        rs.getLong("id"),
        rs.getString("request_json"),
        rs.getString("status"),
        rs.getString("office_name"),
        rs.getLong("initiator_id"),
        rs.getLong("signer_id"),
        rs.getString("signer_role"),
        rs.getTimestamp("created_on_utc").toInstant(),
        rs.getTimestamp("expires_on_utc").toInstant(),
        decided == null ? null : decided.toInstant(),
        signatureExpires == null ? null : signatureExpires.toInstant());
  }

  private CashAllocationSignatureRequestData data(final Row row) {
    return data(row, Instant.now());
  }

  private CashAllocationSignatureRequestData data(final Row row, final Instant now) {
    final CashAllocationRequest request = GSON.fromJson(row.json(), CashAllocationRequest.class);
    final boolean expired =
        (PENDING.equals(row.status()) && !row.expiresOn().isAfter(now))
            || (APPROVED.equals(row.status())
                && row.signatureExpiresOn() != null
                && !row.signatureExpiresOn().isAfter(now));
    final Instant expiresOn =
        APPROVED.equals(row.status()) && row.signatureExpiresOn() != null
            ? row.signatureExpiresOn()
            : row.expiresOn();
    return new CashAllocationSignatureRequestData(
        row.id(),
        expired ? EXPIRED : row.status(),
        request.operationType(),
        request.officeId(),
        row.officeName(),
        request.businessDate(),
        request.currencyCode(),
        request.amount(),
        request.sourceCashierId(),
        request.destinationCashierId(),
        request.note(),
        request.fundingSourceId(),
        fundingSourceName(request.fundingSourceId()),
        request.denominations() == null
            ? List.of()
            : request.denominations().stream()
                .map(
                    line ->
                        new CashAllocationHoldingData(
                            line.denominationId(), line.quantity() == null ? 0 : line.quantity()))
                .toList(),
        row.initiatorId(),
        signatures.displayName(row.initiatorId()),
        row.signerId(),
        signatures.displayName(row.signerId()),
        row.signerRole(),
        offset(row.createdOn()),
        offset(expiresOn),
        offset(row.decidedOn()));
  }

  /** The vault opening's funding source, so the signer sees which account they approve. */
  private String fundingSourceName(final Long id) {
    if (id == null) return null;
    return jdbc
        .queryForList(
            "SELECT name FROM m_cash_allocation_funding_source WHERE id=:id",
            Map.of("id", id),
            String.class)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private boolean activeFundingSource(final Long id) {
    final Integer count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_cash_allocation_funding_source WHERE id=:id AND active=true",
            Map.of("id", id),
            Integer.class);
    return count != null && count > 0;
  }

  private static OffsetDateTime offset(final Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }

  private record Row(
      Long id,
      String json,
      String status,
      String officeName,
      Long initiatorId,
      Long signerId,
      String signerRole,
      Instant createdOn,
      Instant expiresOn,
      Instant decidedOn,
      Instant signatureExpiresOn) {}

  /** A request that does not exist, or that the user neither started nor was asked to sign. */
  public static class SignatureRequestNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    public SignatureRequestNotFoundException(final Long id) {
      super(
          "error.msg.base.teller.cash.allocation.signature.request.not.found",
          "Signature request " + id + " was not found.",
          id);
    }
  }

  private static final class DateAdapter extends TypeAdapter<LocalDate> {
    @Override
    public void write(final JsonWriter out, final LocalDate value) throws IOException {
      if (value == null) out.nullValue();
      else out.value(value.toString());
    }

    @Override
    public LocalDate read(final JsonReader in) throws IOException {
      return LocalDate.parse(in.nextString());
    }
  }
}
