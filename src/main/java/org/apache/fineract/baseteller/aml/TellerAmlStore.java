package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
class TellerAmlStore {
  private final JdbcTemplate jdbc;

  Policy policy(LocalDate date) {
    var rows =
        jdbc.query(
            """
        SELECT version,individual_threshold,entity_threshold,max_age_seconds,allow_alerts,
          institution,form_version,form_wording FROM m_teller_aml_policy
        WHERE effective_from<=? AND (effective_to IS NULL OR effective_to>?)
        AND approved_by IS NOT NULL AND approved_at <= CURRENT_TIMESTAMP
        ORDER BY effective_from DESC LIMIT 2
        """,
            (rs, row) ->
                new Policy(
                    rs.getString(1),
                    rs.getBigDecimal(2),
                    rs.getBigDecimal(3),
                    rs.getInt(4),
                    rs.getBoolean(5),
                    rs.getString(6),
                    rs.getString(7),
                    rs.getString(8),
                    Map.of(),
                    Set.of()),
            date,
            date);
    if (rows.size() != 1) return null;
    Policy row = rows.getFirst();
    Map<String, Decision> rules = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT source_code,confirmed_decision FROM m_teller_aml_policy_source WHERE policy_version=?
        ORDER BY source_code
        """,
        rs -> {
          rules.put(rs.getString(1), Decision.valueOf(rs.getString(2)));
        },
        row.version());
    var checks =
        jdbc.queryForList(
            "SELECT payment_type_id FROM m_teller_aml_policy_check WHERE policy_version=?",
            Long.class,
            row.version());
    if (rules.get(BLOCKED_PERSONS) != Decision.BLOCK
        || !rules.containsKey(SAT_69_B)
        || rules.values().stream().anyMatch(d -> d == Decision.ALLOW || d == Decision.UNAVAILABLE)
        || row.maxAgeSeconds() < 1
        || row.maxAgeSeconds() > 86400
        || row.individualThreshold().signum() <= 0
        || row.entityThreshold().signum() <= 0
        || row.institution().isBlank()
        || row.formVersion().isBlank()
        || row.formWording().isBlank()) {
      return null;
    }
    return new Policy(
        row.version(),
        row.individualThreshold(),
        row.entityThreshold(),
        row.maxAgeSeconds(),
        row.allowAlerts(),
        row.institution(),
        row.formVersion(),
        row.formWording(),
        Map.copyOf(rules),
        Set.copyOf(checks));
  }

  List<String> sourcesToRefresh() {
    return jdbc.queryForList(
        """
        SELECT DISTINCT s.source_code FROM m_teller_aml_policy_source s
        JOIN m_teller_aml_policy p ON p.version=s.policy_version
        WHERE p.approved_by IS NOT NULL AND p.approved_at IS NOT NULL
        ORDER BY s.source_code
        """,
        String.class);
  }

  SourceStatus source(String code) {
    return jdbc
        .query(
            """
        SELECT a.source_code,a.attempted_at,a.failure,b.list_version,b.success_at,b.expires_at
        FROM m_teller_aml_sync a LEFT JOIN m_teller_aml_sync b ON b.id=(
          SELECT id FROM m_teller_aml_sync WHERE source_code=a.source_code AND success_at IS NOT NULL
          ORDER BY attempted_at DESC,id DESC LIMIT 1)
        WHERE a.source_code=? ORDER BY a.attempted_at DESC,a.id DESC LIMIT 1
        """,
            (rs, row) ->
                new SourceStatus(
                    rs.getString(1),
                    rs.getString(4),
                    instant(rs, 2),
                    instant(rs, 5),
                    instant(rs, 6),
                    rs.getString(3)),
            code)
        .stream()
        .findFirst()
        .orElse(new SourceStatus(code, null, null, null, null, "NEVER_SYNCHRONIZED"));
  }

  void saveRefresh(
      String source, Instant attempt, Instant success, SourceVersion version, String failure) {
    jdbc.update(
        """
        INSERT INTO m_teller_aml_sync(id,source_code,attempted_at,success_at,list_version,expires_at,failure)
        VALUES (?,?,?,?,?,?,?)
        """,
        UUID.randomUUID().toString(),
        source,
        time(attempt),
        time(success),
        version == null ? null : version.version(),
        version == null ? null : time(version.expiresAt()),
        failure);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Status record(
      String correlation,
      Scope scope,
      Transaction t,
      CustomerType type,
      String binding,
      Policy policy,
      Set<Subject> subjects,
      Assessment assessment,
      String phase,
      String fingerprint) {
    jdbc.update(
        "INSERT INTO m_teller_aml_intent(binding) VALUES (?) ON CONFLICT DO NOTHING", binding);
    String previous =
        jdbc.queryForObject(
            "SELECT last_decision FROM m_teller_aml_intent WHERE binding=? FOR UPDATE",
            String.class,
            binding);
    String policyVersion = policy == null ? null : policy.version();
    jdbc.update(
        """
        INSERT INTO m_teller_aml_decision(id,binding,tenant_id,operator_id,office_id,teller_id,cashier_id,
          operation,client_id,account_id,method,payment_type_id,amount,currency_code,transaction_date,customer_type,
          decision,reason,policy_version,provider_ref,screened_at,expires_at,threshold_amount)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        correlation,
        binding,
        scope.tenant(),
        scope.operatorId(),
        scope.officeId(),
        scope.tellerId(),
        scope.cashierId(),
        t.operation().name(),
        t.clientId(),
        t.accountId(),
        t.method().name(),
        t.paymentTypeId(),
        t.amount(),
        t.currency(),
        t.transactionDate(),
        type.name(),
        assessment.decision().name(),
        assessment.reason(),
        policyVersion,
        assessment.providerReference(),
        time(assessment.screenedAt()),
        time(assessment.expiresAt()),
        assessment.escalationThreshold());
    for (Subject subject : subjects) {
      jdbc.update(
          "INSERT INTO m_teller_aml_subject(decision_id,client_id,party_role) VALUES (?,?,?)",
          correlation,
          subject.clientId(),
          subject.role().name());
    }
    for (Evidence evidence : assessment.evidence()) {
      jdbc.update(
          """
          INSERT INTO m_teller_aml_evidence(decision_id,client_id,party_role,source_code,list_version,match_class)
          VALUES (?,?,?,?,?,?)
          """,
          correlation,
          evidence.subject().clientId(),
          evidence.subject().role().name(),
          evidence.source(),
          evidence.version(),
          evidence.match().name());
    }
    event(correlation, phase, scope.operatorId(), fingerprint);
    boolean changed = previous != null && !previous.equals(assessment.decision().name());
    if (changed) {
      event(correlation, "SCREENING_STATUS_CHANGED", scope.operatorId(), previous);
      notify(correlation, "SCREENING_STATUS_CHANGED");
    }
    if (previous == null || changed) {
      switch (assessment.decision()) {
        case BLOCK -> notify(correlation, "BLOCKED_MATCH");
        case REVIEW_REQUIRED -> notify(correlation, "COMPLIANCE_REVIEW_REQUIRED");
        case ALERT -> notify(correlation, "WATCHLIST_ALERT");
        case UNAVAILABLE -> notify(correlation, "SCREENING_FAILURE");
        default -> {}
      }
    }
    if (assessment.escalationThreshold() != null) {
      int created =
          jdbc.update(
              """
          INSERT INTO m_teller_aml_escalation(id,binding,policy_version,decision_id,threshold_amount,
            institution,form_version,form_wording)
          VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (binding,policy_version) DO NOTHING
          """,
              UUID.randomUUID().toString(),
              binding,
              policyVersion,
              correlation,
              assessment.escalationThreshold(),
              policy.institution(),
              policy.formVersion(),
              policy.formWording());
      if (created == 1) notify(correlation, "THRESHOLD_ESCALATION");
    }
    jdbc.update(
        "UPDATE m_teller_aml_intent SET last_decision=?,latest_id=? WHERE binding=?",
        assessment.decision().name(),
        correlation,
        binding);
    return new Status(
        correlation,
        assessment.decision(),
        assessment.reason(),
        policyVersion,
        assessment.screenedAt(),
        assessment.expiresAt(),
        assessment.escalationThreshold() != null);
  }

  Recorded find(String id, String tenant, boolean latest) {
    String sql =
        latest
            ? """
        SELECT d.* FROM m_teller_aml_decision d
        JOIN m_teller_aml_intent i ON i.latest_id=d.id
        JOIN m_teller_aml_decision original ON original.binding=i.binding
        WHERE original.id=? AND original.tenant_id=? AND d.tenant_id=original.tenant_id
        """
            : "SELECT * FROM m_teller_aml_decision WHERE id=? AND tenant_id=?";
    return jdbc.query(sql, this::recorded, id, tenant).stream()
        .findFirst()
        .orElseThrow(TellerAmlAccess.NotFound::new);
  }

  List<Subject> subjects(String id) {
    return jdbc.query(
        """
        SELECT client_id,party_role FROM m_teller_aml_subject WHERE decision_id=? ORDER BY client_id,party_role
        """,
        (rs, row) -> new Subject(rs.getLong(1), Role.valueOf(rs.getString(2))),
        id);
  }

  List<Evidence> evidence(String id) {
    return jdbc.query(
        """
        SELECT client_id,party_role,source_code,list_version,match_class FROM m_teller_aml_evidence
        WHERE decision_id=? ORDER BY source_code,client_id,party_role,match_class
        """,
        (rs, row) ->
            new Evidence(
                new Subject(rs.getLong(1), Role.valueOf(rs.getString(2))),
                rs.getString(3),
                rs.getString(4),
                Match.valueOf(rs.getString(5))),
        id);
  }

  List<AuditEvent> events(String id) {
    return jdbc.query(
        """
        SELECT event_type,actor_id,occurred_at,event_ref FROM m_teller_aml_audit WHERE decision_id=?
        ORDER BY occurred_at,id
        """,
        (rs, row) ->
            new AuditEvent(rs.getString(1), rs.getLong(2), instant(rs, 3), rs.getString(4)),
        id);
  }

  void event(String correlation, String type, long operator, String reference) {
    jdbc.update(
        """
        INSERT INTO m_teller_aml_audit(id,decision_id,event_type,actor_id,occurred_at,event_ref)
        VALUES (?,?,?,?,CURRENT_TIMESTAMP,?)
        """,
        UUID.randomUUID().toString(),
        correlation,
        type,
        operator,
        reference);
  }

  void notify(String correlation, String type) {
    jdbc.update(
        """
        INSERT INTO m_teller_aml_outbox(id,decision_id,event_type,next_attempt_at) VALUES (?,?,?,CURRENT_TIMESTAMP)
        ON CONFLICT (decision_id,event_type) DO NOTHING
        """,
        UUID.randomUUID().toString(),
        correlation,
        type);
  }

  @Transactional
  public boolean recordSignature(
      String formId,
      String correlation,
      String evidenceRef,
      long verifier,
      Instant signedAt,
      String sha256) {
    int updated =
        jdbc.update(
            """
        UPDATE m_teller_aml_escalation SET signature_ref=?,verified_by=?,signed_at=?,verified_at=CURRENT_TIMESTAMP
        WHERE id=? AND signature_ref IS NULL AND document_sha256=?
        """,
            evidenceRef,
            verifier,
            time(signedAt),
            formId,
            sha256);
    if (updated == 1) {
      event(correlation, "FORM_SIGNATURE_VERIFIED", verifier, formId);
      notify(correlation, "FORM_SIGNATURE_VERIFIED");
      return true;
    }
    return false;
  }

  private Recorded recorded(ResultSet rs, int row) throws SQLException {
    var status =
        new Status(
            rs.getString("id"),
            Decision.valueOf(rs.getString("decision")),
            rs.getString("reason"),
            rs.getString("policy_version"),
            instant(rs, "screened_at"),
            instant(rs, "expires_at"),
            rs.getBigDecimal("threshold_amount") != null);
    var transaction =
        new Transaction(
            Operation.valueOf(rs.getString("operation")),
            rs.getLong("client_id"),
            rs.getLong("account_id"),
            Method.valueOf(rs.getString("method")),
            rs.getLong("payment_type_id"),
            rs.getBigDecimal("amount"),
            rs.getString("currency_code"),
            rs.getObject("transaction_date", LocalDate.class));
    return new Recorded(
        status,
        transaction,
        CustomerType.valueOf(rs.getString("customer_type")),
        rs.getLong("operator_id"),
        rs.getLong("office_id"),
        rs.getString("binding"),
        rs.getString("provider_ref"));
  }

  static OffsetDateTime time(Instant value) {
    return value == null ? null : value.atOffset(ZoneOffset.UTC);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    return instant(rs, rs.findColumn(column));
  }

  static Instant instant(ResultSet rs, int column) throws SQLException {
    var time = rs.getObject(column, OffsetDateTime.class);
    return time == null ? null : time.toInstant();
  }
}
