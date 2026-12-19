/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.data.CashAllocationCustodianData;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationSignatureData;
import org.apache.fineract.baseteller.data.CashAllocationSignerData;
import org.apache.fineract.baseteller.data.CashAllocationType;
import org.apache.fineract.baseteller.validation.CashAllocationValidator;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dual control of cash allocations (WEB-1747). The second person signs from their own authenticated
 * session: the second custodian of a vault opening, or the cashier who receives a drawer supply. A
 * signature is a single-use number, stored only as a hash and bound to the request's fingerprint,
 * the initiator, the office and the business date; it expires after {@link #VALIDITY}.
 *
 * <p>Signatures are required only when the {@code base-teller-cash-allocation-dual-control} global
 * configuration is enabled; when it is not, an allocation may still carry one and records it.
 */
@Service
@RequiredArgsConstructor
public class CashAllocationSignatureService {

  public static final String SIGN_PERMISSION = "SIGN_BASE_TELLER_CASH_ALLOCATION";

  /** Signing happens on the cash allocation page, so a signer must also be able to read it. */
  public static final String READ_PERMISSION = "READ_BASE_TELLER_CASH_ALLOCATION";

  public static final String CONFIGURATION = "base-teller-cash-allocation-dual-control";

  public static final String CUSTODIAN = "CUSTODIAN";
  public static final String RECEIVER = "RECEIVER";
  public static final String DELIVERER = "DELIVERER";

  static final Duration VALIDITY = Duration.ofMinutes(15);

  private static final SecureRandom RANDOM = new SecureRandom();

  /** An enabled, unlocked, unexpired and undeleted user. */
  private static final String ACTIVE_USER =
      "u.enabled=true AND u.nonlocked=true AND u.nonexpired=true"
          + " AND u.nonexpired_credentials=true AND u.is_deleted=false";

  /**
   * An active user holding, through active roles, the sign permission and the read permission: a
   * signer sees the request on the cash allocation page, which needs read.
   */
  private static final String ELIGIBLE_USER =
      ACTIVE_USER
          + holds("'" + SIGN_PERMISSION + "','ALL_FUNCTIONS'")
          + holds("'" + READ_PERMISSION + "','ALL_FUNCTIONS_READ','ALL_FUNCTIONS'");

  /** The staff display name, else the user's first and last name, else the username. */
  private static final String DISPLAY_NAME =
      "COALESCE(s.display_name,NULLIF(TRIM(CONCAT(COALESCE(u.firstname,''),' ',"
          + "COALESCE(u.lastname,''))),''),u.username)";

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;
  private final CashAllocationValidator validator;

  /** Whether an administrator has enabled dual control. */
  public boolean required() {
    final List<Boolean> rows =
        jdbc.query(
            "SELECT enabled FROM c_configuration WHERE name=:name",
            Map.of("name", CONFIGURATION),
            (rs, row) -> rs.getBoolean(1));
    return !rows.isEmpty() && rows.getFirst();
  }

  /** Who gives the second signature of an operation. */
  public static String role(final CashAllocationType type) {
    return type == CashAllocationType.SAFE_VAULT_OPENING ? CUSTODIAN : RECEIVER;
  }

  /** The role of the person who starts an operation. */
  public static String initiatorRole(final CashAllocationType type) {
    return type == CashAllocationType.SAFE_VAULT_OPENING ? CUSTODIAN : DELIVERER;
  }

  /**
   * Signs the request as the authenticated user. The signer must hold the sign and read
   * permissions, be a
   * different person from the initiator, and cover the office; for a drawer supply the signer must
   * be the destination cashier. The request is otherwise checked again when it is allocated.
   */
  @Transactional
  public CashAllocationSignatureData sign(
      final CashAllocationRequest request, final Long initiatorUserId) {
    final AppUser signer = context.authenticatedUser();
    checkCanSign(signer);
    checkRequest(request);
    final Person initiator = activeInitiator(initiatorUserId);
    checkSigner(request, signer.getId(), signer.getStaffId(), initiator);
    final String role = role(request.operationType());
    final Issued issued = issue(request, initiator.id(), signer.getId(), role);
    final Person signerPerson = person(signer.getId());
    return new CashAllocationSignatureData(
        issued.number(),
        role,
        signer.getId(),
        signerPerson == null ? signer.getDisplayName() : signerPerson.displayName(),
        issued.expiresOn().atOffset(ZoneOffset.UTC));
  }

  /** The request is valid and for today's business date. */
  void checkRequest(final CashAllocationRequest request) {
    validator.validate(request);
    if (!DateUtils.getBusinessLocalDate().equals(request.businessDate())) {
      throw invalid(
          "business.date.invalid", "businessDate must equal the current Fineract business date.");
    }
  }

  /** The user who will submit the allocation, who must have an active account. */
  Person activeInitiator(final Long initiatorUserId) {
    final Person initiator = person(initiatorUserId);
    if (initiator == null || !initiator.active()) {
      throw invalid("signature.initiator.invalid", "initiatorUserId must be an active user.");
    }
    return initiator;
  }

  /**
   * The signer is another person than the initiator, covers the office, and for a drawer supply is
   * the destination cashier. Whether the signer may sign at all is checked by the caller.
   */
  /** The authenticated user may sign: they hold the sign permission and can read the page. */
  static void checkCanSign(final AppUser user) {
    user.validateHasPermissionTo(SIGN_PERMISSION);
    if (user.hasNotPermissionForAnyOf("ALL_FUNCTIONS", "ALL_FUNCTIONS_READ", READ_PERMISSION)) {
      throw new NoAuthorizationException(
          "User needs " + READ_PERMISSION + " to sign cash allocations");
    }
  }

  private static String holds(final String codes) {
    return " AND EXISTS (SELECT 1 FROM m_appuser_role ur JOIN m_role r ON r.id=ur.role_id"
        + " AND r.is_disabled=false JOIN m_role_permission rp ON rp.role_id=r.id"
        + " JOIN m_permission p ON p.id=rp.permission_id WHERE ur.appuser_id=u.id"
        + " AND p.code IN ("
        + codes
        + "))";
  }

  void checkSigner(
      final CashAllocationRequest request,
      final Long signerId,
      final Long signerStaffId,
      final Person initiator) {
    if (samePerson(signerId, signerStaffId, initiator)) {
      throw invalid("signature.self", "A different person must sign the cash allocation.");
    }
    if (!covers(signerId, request.officeId())) {
      throw invalid("signature.scope", "The office is outside the signer's hierarchy.");
    }
    if (RECEIVER.equals(role(request.operationType()))
        && !receives(signerStaffId, request.destinationCashierId(), request.officeId())) {
      throw invalid(
          "signature.receiver.invalid", "Only the receiving cashier can sign this cash supply.");
    }
  }

  /** Stores a new signature of the request and returns its number, which is kept only hashed. */
  Issued issue(
      final CashAllocationRequest request,
      final Long initiatorId,
      final Long signerId,
      final String role) {
    final byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    final String number = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    final Instant expires = now.plus(VALIDITY);
    final MapSqlParameterSource values =
        new MapSqlParameterSource()
            .addValue("hash", CashAllocationFingerprint.sha256(number))
            .addValue("fingerprint", CashAllocationFingerprint.of(request))
            .addValue("operation", request.operationType().name())
            .addValue("officeId", request.officeId())
            .addValue("date", request.businessDate())
            .addValue("initiator", initiatorId)
            .addValue("signer", signerId)
            .addValue("role", role)
            .addValue("created", Timestamp.from(now))
            .addValue("expires", Timestamp.from(expires));
    final KeyHolder key = new GeneratedKeyHolder();
    jdbc.update(
        "INSERT INTO m_cash_allocation_signature (token_hash,request_fingerprint,operation_type,"
            + "office_id,business_date,initiator_id,signer_id,signer_role,created_on_utc,"
            + "expires_on_utc) VALUES (:hash,:fingerprint,:operation,:officeId,:date,:initiator,"
            + ":signer,:role,:created,:expires)",
        values,
        key,
        new String[] {"id"});
    return new Issued(Objects.requireNonNull(key.getKey()).longValue(), number, expires);
  }

  /** Whether the request carries a second signature, as a number or an approved request. */
  public static boolean signed(final CashAllocationRequest request) {
    return StringUtils.isNotBlank(request.signatureNumber())
        || request.signatureRequestId() != null;
  }

  /**
   * The valid, unused signature the request carries: a signature number, or a signature request
   * the signer approved (WEB-1747). Rejected when it carries none, both, or one that does not hold.
   */
  public Signature verify(final CashAllocationRequest request, final AppUser initiator) {
    return verify(request, initiator, true);
  }

  /**
   * As {@link #verify(CashAllocationRequest, AppUser)}. {@code lock} holds an approved request
   * until the allocation uses it; a preview, which runs read-only and uses nothing, passes false.
   */
  public Signature verify(
      final CashAllocationRequest request, final AppUser initiator, final boolean lock) {
    if (request.signatureRequestId() == null) {
      return verify(request, request.signatureNumber(), initiator);
    }
    if (StringUtils.isNotBlank(request.signatureNumber())) {
      throw invalid("signature.invalid", "Send either a signatureNumber or a signatureRequestId.");
    }
    final List<Long> approved =
        jdbc.query(
            "SELECT signature_id FROM m_cash_allocation_signature_request WHERE id=:id"
                + " AND initiator_id=:initiator AND status='APPROVED'"
                + " AND request_fingerprint=:fingerprint"
                + (lock ? " FOR UPDATE" : ""),
            Map.of(
                "id", request.signatureRequestId(),
                "initiator", initiator.getId(),
                "fingerprint", CashAllocationFingerprint.of(request)),
            (rs, row) -> rs.getLong(1));
    if (approved.isEmpty()) {
      throw invalid(
          "signature.invalid",
          "The signature request is not approved, or was approved for a different request.");
    }
    return checked(
        request, signatures("id=:id", "id", approved.getFirst(), request, initiator), initiator);
  }

  /**
   * The valid, unused signature of this request for this initiator, or a rejection. The signer must
   * still be eligible: an account disabled or a cashier reassigned since signing voids it.
   */
  public Signature verify(
      final CashAllocationRequest request, final String number, final AppUser initiator) {
    if (StringUtils.isBlank(number)) {
      throw invalid("signature.required", "A second signature is required for this allocation.");
    }
    return checked(
        request,
        signatures(
            "token_hash=:hash",
            "hash",
            CashAllocationFingerprint.sha256(number),
            request,
            initiator),
        initiator);
  }

  /** Unused signatures of this request and initiator, found by the given key. */
  private List<Signature> signatures(
      final String condition,
      final String name,
      final Object value,
      final CashAllocationRequest request,
      final AppUser initiator) {
    return jdbc.query(
        "SELECT id,signer_id,signer_role,created_on_utc,expires_on_utc FROM"
            + " m_cash_allocation_signature WHERE "
            + condition
            + " AND request_fingerprint=:fingerprint AND operation_type=:operation"
            + " AND office_id=:officeId AND business_date=:date AND initiator_id=:initiator"
            + " AND consumed_on_utc IS NULL",
        Map.of(
            name, value,
            "fingerprint", CashAllocationFingerprint.of(request),
            "operation", request.operationType().name(),
            "officeId", request.officeId(),
            "date", request.businessDate(),
            "initiator", initiator.getId()),
        (rs, row) ->
            new Signature(
                rs.getLong("id"),
                rs.getLong("signer_id"),
                rs.getString("signer_role"),
                rs.getTimestamp("created_on_utc").toInstant(),
                rs.getTimestamp("expires_on_utc").toInstant(),
                null));
  }

  /**
   * The one unexpired signature found, with its signer's name, when the signer is still eligible:
   * an account disabled or a cashier reassigned since signing voids it.
   */
  private Signature checked(
      final CashAllocationRequest request, final List<Signature> rows, final AppUser initiator) {
    if (rows.isEmpty() || !rows.getFirst().expiresOn().isAfter(Instant.now())) {
      throw invalid(
          "signature.invalid",
          "The signature is invalid, expired, already used, or was given for a different request.");
    }
    final Signature signature = rows.getFirst();
    final Person signer = person(signature.signerId());
    final boolean stillEligible =
        signer != null
            && signer.eligible()
            && !samePerson(initiator.getId(), initiator.getStaffId(), signer)
            && covers(signer.id(), request.officeId())
            && (!RECEIVER.equals(signature.role())
                || receives(
                    signer.staffId(), request.destinationCashierId(), request.officeId()));
    if (!stillEligible) {
      throw invalid("signature.invalid", "The signer is no longer eligible to sign.");
    }
    return new Signature(
        signature.id(),
        signature.signerId(),
        signature.role(),
        signature.signedOn(),
        signature.expiresOn(),
        signer.displayName());
  }

  /** Uses the signature up for the allocation; a concurrent use of the same number fails. */
  public void consume(final Signature signature, final Long allocationId) {
    final int updated =
        jdbc.update(
            "UPDATE m_cash_allocation_signature SET consumed_on_utc=:now,allocation_id=:allocation"
                + " WHERE id=:id AND consumed_on_utc IS NULL",
            Map.of(
                "now", Timestamp.from(Instant.now()),
                "allocation", allocationId,
                "id", signature.id()));
    if (updated != 1) {
      throw invalid("signature.invalid", "The signature was already used.");
    }
    // A signature issued for a request is used only while that request is still approved: a
    // request withdrawn before this point voids the allocation, which then rolls back.
    final int requested =
        jdbc.update(
            "UPDATE m_cash_allocation_signature_request SET status='USED',allocation_id=:allocation"
                + " WHERE signature_id=:id AND status='APPROVED'",
            Map.of("allocation", allocationId, "id", signature.id()));
    if (requested == 0 && fromRequest(signature.id())) {
      throw invalid("signature.invalid", "The signature request was withdrawn.");
    }
  }

  private boolean fromRequest(final Long signatureId) {
    final Integer count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_cash_allocation_signature_request WHERE signature_id=:id",
            Map.of("id", signatureId),
            Integer.class);
    return count != null && count > 0;
  }

  /** Users who can sign a vault opening of the office as second custodian, except the given one. */
  public List<CashAllocationCustodianData> custodians(final Long officeId, final AppUser except) {
    final Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("except", except.getId());
    String sameStaff = "";
    if (except.getStaffId() != null) {
      sameStaff = " AND (u.staff_id IS NULL OR u.staff_id<>:exceptStaff)";
      params.put("exceptStaff", except.getStaffId());
    }
    return jdbc.query(
        "SELECT u.id," + DISPLAY_NAME + " display_name FROM m_appuser u"
            + " JOIN m_office uo ON uo.id=u.office_id LEFT JOIN m_staff s ON s.id=u.staff_id"
            + " JOIN m_office o ON o.id=:officeId"
            + " WHERE " + ELIGIBLE_USER
            + " AND o.hierarchy LIKE CONCAT(uo.hierarchy,'%') AND u.id<>:except"
            + sameStaff
            + " ORDER BY display_name,u.id",
        params,
        (rs, row) -> new CashAllocationCustodianData(rs.getLong("id"), rs.getString("display_name")));
  }

  /** The user's name as the receipt shows it, or null when the user does not exist. */
  public String displayName(final Long userId) {
    final Person person = person(userId);
    return person == null ? null : person.displayName();
  }

  Person person(final Long userId) {
    if (userId == null) return null;
    final List<Person> rows =
        jdbc.query(
            "SELECT u.id,u.staff_id," + DISPLAY_NAME + " display_name,"
                + " CASE WHEN " + ACTIVE_USER + " THEN 1 ELSE 0 END active,"
                + " CASE WHEN " + ELIGIBLE_USER + " THEN 1 ELSE 0 END eligible"
                + " FROM m_appuser u LEFT JOIN m_staff s ON s.id=u.staff_id WHERE u.id=:id",
            Map.of("id", userId),
            (rs, row) ->
                new Person(
                    rs.getLong("id"),
                    rs.getObject("staff_id") == null ? null : rs.getLong("staff_id"),
                    rs.getString("display_name"),
                    rs.getInt("active") == 1,
                    rs.getInt("eligible") == 1));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  /** Whether the user's office hierarchy covers the office. */
  boolean covers(final Long userId, final Long officeId) {
    final Integer count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_appuser u JOIN m_office uo ON uo.id=u.office_id"
                + " JOIN m_office o ON o.id=:officeId"
                + " WHERE u.id=:userId AND o.hierarchy LIKE CONCAT(uo.hierarchy,'%')",
            Map.of("userId", userId, "officeId", officeId),
            Integer.class);
    return count != null && count > 0;
  }

  /** Whether the staff member is the cashier of the destination drawer in the office. */
  /**
   * The user who signs a supply as its receiving cashier: the one active user holding the sign and
   * read permissions who is linked to the staff member assigned to the destination drawer. Null for
   * a vault opening, and when no user or more than one qualifies.
   */
  Long receiver(final CashAllocationRequest request) {
    if (!RECEIVER.equals(role(request.operationType())) || request.destinationCashierId() == null) {
      return null;
    }
    final List<Long> users =
        jdbc.queryForList(
            "SELECT u.id FROM m_appuser u JOIN m_cashiers c ON c.staff_id=u.staff_id"
                + " JOIN m_tellers t ON t.id=c.teller_id JOIN m_office uo ON uo.id=u.office_id"
                + " JOIN m_office o ON o.id=t.office_id"
                + " WHERE c.id=:cashierId AND t.office_id=:officeId"
                + " AND o.hierarchy LIKE CONCAT(uo.hierarchy,'%') AND "
                + ELIGIBLE_USER,
            Map.of("cashierId", request.destinationCashierId(), "officeId", request.officeId()),
            Long.class);
    return users.size() == 1 ? users.getFirst() : null;
  }

  private boolean receives(final Long staffId, final Long cashierId, final Long officeId) {
    if (staffId == null || cashierId == null) return false;
    final Integer count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id"
                + " WHERE c.id=:cashierId AND c.staff_id=:staffId AND t.office_id=:officeId",
            Map.of("cashierId", cashierId, "staffId", staffId, "officeId", officeId),
            Integer.class);
    return count != null && count > 0;
  }

  /** Two accounts of the same staff member are the same person. */
  private static boolean samePerson(final Long userId, final Long staffId, final Person other) {
    return Objects.equals(userId, other.id())
        || (staffId != null && Objects.equals(staffId, other.staffId()));
  }

  static GeneralPlatformDomainRuleException invalid(
      final String code, final String message) {
    return new GeneralPlatformDomainRuleException(
        "error.msg.base.teller.cash.allocation." + code, message);
  }

  /** A stored signature's id, its number, and when it expires. */
  record Issued(Long id, String number, Instant expiresOn) {}

  /** A verified signature and who gave it. */
  public record Signature(
      Long id,
      Long signerId,
      String role,
      Instant signedOn,
      Instant expiresOn,
      String signerName) {

    public CashAllocationSignerData signer() {
      return new CashAllocationSignerData(
          role, signerId, signerName, signedOn.atOffset(ZoneOffset.UTC));
    }
  }

  /** {@code active}: the account can be used; {@code eligible}: it is active and may sign. */
  record Person(
      Long id, Long staffId, String displayName, boolean active, boolean eligible) {}
}
