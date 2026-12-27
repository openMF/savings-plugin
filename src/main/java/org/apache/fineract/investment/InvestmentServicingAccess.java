/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import com.google.gson.JsonParser;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
class InvestmentServicingAccess {
  private final JdbcTemplate jdbc;
  private final InvestmentApplicationAccess applications;
  private final InvestmentNativeEvidence nativeEvidence;
  private final InvestmentRateTime time;

  record Context(
      InvestmentApplicationAccess.Stored draft,
      InvestmentServicingData.Cycle cycle,
      InvestmentServicingData.Account nativeAccount,
      LocalDate businessDate,
      List<String> blockers) {
    InvestmentApplicationData.Application application() {
      return draft.application();
    }
  }

  record Request(
      String applicationId,
      String permission,
      String subject,
      String action,
      String key,
      Integer expectedCycle,
      Long expectedRevision) {
    Request(String applicationId, String permission, String subject, String action, String key) {
      this(applicationId, permission, subject, action, key, null, null);
    }
  }

  Context read(String id, String permission) {
    return load(id, applications.authorize(permission), false);
  }

  private Context load(String id, InvestmentApplicationAccess.Actor actor, boolean lock) {
    var stored = applications.get(id, actor, false);
    if (lock) {
      jdbc.queryForObject(
          """
          SELECT id FROM m_investment_application WHERE id=? AND tenant_identifier=? FOR UPDATE
          """,
          String.class,
          id,
          actor.tenant());
      stored = applications.get(id, actor, false);
    }
    var a = stored.application();
    var blockers = new ArrayList<String>();
    if (!applications.activeClient(a.request().clientId(), actor, false))
      blockers.add("CUSTOMER_INACTIVE");
    var businessDate = businessDate();
    if (businessDate == null) blockers.add("BUSINESS_DATE_UNAVAILABLE");

    // InvestmentOpeningService is the only writer of cycle 0. A draft still fails eligibility.
    var cycle = cycle(id, actor.tenant());
    if (cycle != null && cycle.applicationRevision() != a.revision()) {
      blockers.add("SERVICING_APPLICATION_REVISION_MISMATCH");
      cycle = null;
    }
    if (cycle != null
        && cycle.number() == 0
        && (a.request().investmentAmount().compareTo(cycle.agreedPrincipal()) != 0
            || cycle.policyRevision() != a.policyRevision()
            || !Objects.equals(a.rateVersion(), cycle.rateVersion()))) {
      blockers.add("ORIGINAL_CYCLE_TERMS_MISMATCH");
      cycle = null;
    }
    var nativeAccount = cycle == null ? null : nativeEvidence.account(cycle, a);
    if (nativeAccount == null) {
      blockers.add("NATIVE_ACCOUNT_MISSING_OR_UNVERIFIED");
    } else {
      if (!nativeAccount.initialFundingObserved()) blockers.add("NATIVE_DEPOSIT_UNVERIFIED");
      if (!List.of("ACTIVE", "MATURED", "CLOSED").contains(nativeAccount.status()))
        blockers.add("NATIVE_ACCOUNT_STATUS_UNSUPPORTED");
      if (!Objects.equals(cycle.expectedMaturityDate(), nativeAccount.maturityDate()))
        blockers.add("NATIVE_MATURITY_DATE_CHANGED");
      if (nativeAccount.transfersInterest())
        blockers.add("NATIVE_PERIODIC_TRANSFER_ALREADY_CONFIGURED");
      if (List.of(
              "TRANSFER_TO_SAVINGS", "REINVEST_PRINCIPAL_ONLY", "REINVEST_PRINCIPAL_AND_INTEREST")
          .contains(nativeAccount.closureInstruction()))
        blockers.add("NATIVE_AUTOMATIC_MATURITY_INSTRUCTION_CONFIGURED");
    }
    if (a.applicationStatus() == InvestmentApplicationData.Status.DRAFT)
      blockers.add("APPLICATION_DRAFT");
    boolean opened = a.applicationStatus() == InvestmentApplicationData.Status.ACTIVE;
    if (!opened) blockers.add("CONTRACT_AUTHORIZATION_UNVERIFIED");
    if (!opened || nativeAccount == null || !nativeAccount.initialFundingObserved())
      blockers.add("NATIVE_ACTIVATION_FUNDING_UNVERIFIED");
    blockers.addAll(
        List.of(
            "TAX_INTEGRATION_UNVERIFIED",
            "ACCOUNTING_INTEGRATION_UNVERIFIED",
            "NATIVE_EXECUTION_COORDINATION_UNVERIFIED"));
    return new Context(stored, cycle, nativeAccount, businessDate, List.copyOf(blockers));
  }

  private InvestmentServicingData.Cycle cycle(String id, String tenant) {
    var rows =
        jdbc.query(
            """
        SELECT * FROM m_investment_servicing_cycle
        WHERE tenant_identifier=? AND application_id=?
        ORDER BY cycle_number DESC LIMIT 1
        """,
            this::cycleRow,
            tenant,
            id);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  List<InvestmentServicingData.Cycle> cycles(String id, String permission, int after, int limit) {
    var actor = applications.authorize(permission);
    applications.get(id, actor, false);
    if (after < -1) throw invalid("pagination", "The cycle cursor must be -1 or greater.");
    InvestmentApplicationAccess.page(0, limit);
    return jdbc.query(
        """
        SELECT * FROM m_investment_servicing_cycle
        WHERE tenant_identifier=? AND application_id=? AND cycle_number>?
        ORDER BY cycle_number LIMIT ?
        """,
        this::cycleRow,
        actor.tenant(),
        id,
        after,
        limit);
  }

  private InvestmentServicingData.Cycle cycleRow(ResultSet rs, int row) throws SQLException {
    return new InvestmentServicingData.Cycle(
        rs.getInt("cycle_number"), rs.getLong("native_account_id"),
        number(rs, "previous_native_account_id"), rs.getLong("main_account_id"),
        rs.getLong("application_revision"), rs.getLong("policy_revision"),
        rs.getLong("rate_version"), rs.getBigDecimal("agreed_principal"),
        rs.getString("expected_maturity_date"), rs.getString("priced_at_utc"));
  }

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED,
      propagation = Propagation.REQUIRES_NEW)
  public InvestmentServicingData.Observation observe(Request request, Function<Context, ?> assess) {
    var actor = applications.authorize(request.permission());
    String key = request.key();
    if (key == null || !key.matches("[A-Za-z0-9._:-]{1,100}"))
      throw invalid(
          "Idempotency-Key", "Use 1 to 100 letters, digits, dots, underscores, colons or hyphens.");
    var context = load(request.applicationId(), actor, true);
    var cycle = context.cycle();
    var a = context.application();
    if (request.expectedCycle() != null
        && (cycle == null
            || cycle.number() != request.expectedCycle()
            || !Objects.equals(a.revision(), request.expectedRevision()))) return null;
    var keyDigest = InvestmentApplicationAccess.digest(key);
    var existing =
        jdbc.query(
            """
        SELECT * FROM m_investment_servicing_audit
        WHERE tenant_identifier=? AND application_id=? AND subject=? AND action=? AND request_key_hash=?
        """,
            this::observation,
            actor.tenant(),
            a.applicationId(),
            request.subject(),
            request.action(),
            keyDigest);
    if (!existing.isEmpty()) {
      var previous = existing.getFirst();
      if (previous.actorId() != actor.id()
          || previous.applicationRevision() != a.revision()
          || !Objects.equals(previous.cycleNumber(), cycle == null ? null : cycle.number()))
        throw new InvestmentApplicationData.Conflict("SERVICING_REQUEST_KEY_CONFLICT");
      return previous;
    }
    jdbc.update(
        """
        INSERT INTO m_investment_servicing_audit
          (tenant_identifier,application_id,subject,action,request_key_hash,actor_id,application_revision,
           cycle_number,native_account_id,policy_revision,rate_version,business_date,recorded_at_utc,assessment)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        actor.tenant(),
        a.applicationId(),
        request.subject(),
        request.action(),
        keyDigest,
        actor.id(),
        a.revision(),
        cycle == null ? null : cycle.number(),
        cycle == null ? null : cycle.nativeAccountId(),
        cycle == null ? a.policyRevision() : cycle.policyRevision(),
        cycle == null ? a.rateVersion() : Long.valueOf(cycle.rateVersion()),
        context.businessDate() == null ? null : java.sql.Date.valueOf(context.businessDate()),
        time.now().toString(),
        JSON.toJson(assess.apply(context)));
    return jdbc.queryForObject(
        """
        SELECT * FROM m_investment_servicing_audit
        WHERE tenant_identifier=? AND application_id=? AND subject=? AND action=? AND request_key_hash=?
        """,
        this::observation,
        actor.tenant(),
        a.applicationId(),
        request.subject(),
        request.action(),
        keyDigest);
  }

  List<InvestmentServicingData.Observation> history(
      String id, String subject, String permission, long after, int limit) {
    var actor = applications.authorize(permission);
    applications.get(id, actor, false);
    InvestmentApplicationAccess.page(after, limit);
    return jdbc.query(
        """
        SELECT * FROM m_investment_servicing_audit
        WHERE tenant_identifier=? AND application_id=? AND subject=? AND id>?
        ORDER BY id LIMIT ?
        """,
        this::observation,
        actor.tenant(),
        id,
        subject,
        after,
        limit);
  }

  String tenant() {
    return ThreadLocalContextUtil.getTenant().getTenantIdentifier();
  }

  InvestmentServicingData.Observation latest(Context context, String subject) {
    if (context.cycle() == null) return null;
    var rows =
        jdbc.query(
            """
        SELECT * FROM m_investment_servicing_audit
        WHERE tenant_identifier=? AND application_id=? AND subject=? AND cycle_number=?
          AND application_revision=? AND native_account_id=?
        ORDER BY id DESC LIMIT 1
        """,
            this::observation,
            tenant(),
            context.application().applicationId(),
            subject,
            context.cycle().number(),
            context.application().revision(),
            context.cycle().nativeAccountId());
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private InvestmentServicingData.Observation observation(ResultSet rs, int row)
      throws SQLException {
    var cycle = number(rs, "cycle_number");
    return new InvestmentServicingData.Observation(
        rs.getLong("id"),
        rs.getString("application_id"),
        rs.getString("subject"),
        rs.getString("action"),
        rs.getLong("actor_id"),
        rs.getString("tenant_identifier"),
        rs.getLong("application_revision"),
        cycle == null ? null : cycle.intValue(),
        number(rs, "native_account_id"),
        rs.getLong("policy_revision"),
        number(rs, "rate_version"),
        rs.getString("business_date"),
        rs.getString("recorded_at_utc"),
        JsonParser.parseString(rs.getString("assessment")));
  }

  static LocalDate businessDate() {
    try {
      return ThreadLocalContextUtil.getBusinessDate();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  static Long number(ResultSet rs, String column) throws SQLException {
    var value = (Number) rs.getObject(column);
    return value == null ? null : value.longValue();
  }
}
