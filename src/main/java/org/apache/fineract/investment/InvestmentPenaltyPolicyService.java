/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InvestmentPenaltyPolicyService {
  static final String NON_RENEWAL = "NON_RENEWAL";
  private final JdbcTemplate jdbc;
  private final InvestmentProductAccess products;
  private final InvestmentApplicationAccess access;
  private final InvestmentProductValidation validation;
  private final InvestmentRateTime time;

  public enum Convention {
    ACTUAL_CALENDAR_DAYS_FROM_ACTIVATION,
    CALENDAR_DAYS_BEFORE_MATURITY
  }

  public enum PenaltyBasis {
    ORIGINAL_CYCLE_PRINCIPAL_AND_GROSS_EARNED_INTEREST
  }

  public record Band(
      int firstDay, int lastDay, BigDecimal interestPercent, BigDecimal principalPercent) {}

  public record Definition(
      String effectiveFrom,
      String effectiveThrough,
      Convention convention,
      PenaltyBasis basis,
      Integer termDays,
      List<Band> bands,
      Integer noticeDays,
      String approvalReference) {}

  public record Revision(
      String code,
      long version,
      Definition definition,
      long author,
      Long approver,
      String createdAt,
      String approvedAt) {}

  record Components(BigDecimal interest, BigDecimal principal) {}

  @Transactional(transactionManager = "jdbcTransactionManager")
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','MANAGE_INVESTMENT_CANCELLATION_POLICY')")
  public Revision propose(long product, String code, long revision, String json) {
    var actor = access.authorize("MANAGE_INVESTMENT_CANCELLATION_POLICY");
    code(code, revision);
    products.product(product, true);
    var definition = parse(json);
    validate(code, definition, InvestmentServicingAccess.businessDate());
    requireSupportedTerm(product, definition);
    var current =
        jdbc.queryForObject(
            """
        SELECT MAX(revision) FROM m_investment_cancellation_policy
        WHERE tenant_identifier=? AND product_id=? AND policy_code=?
        """,
            Long.class,
            actor.tenant(),
            product,
            code);
    if (revision != (current == null ? 1L : current + 1))
      throw new InvestmentApplicationData.Conflict("CANCELLATION_POLICY_REVISION_CONFLICT");
    String now = time.now().toString();
    jdbc.update(
        """
        INSERT INTO m_investment_cancellation_policy
        (tenant_identifier,product_id,policy_code,revision,effective_from,effective_through,definition,author_id,created_at)
        VALUES (?,?,?,?,?,?,?,?,?)
        """,
        actor.tenant(),
        product,
        code,
        revision,
        date(definition.effectiveFrom()),
        date(definition.effectiveThrough()),
        JSON.toJson(definition),
        actor.id(),
        now);
    return new Revision(code, revision, definition, actor.id(), null, now, null);
  }

  @Transactional(transactionManager = "jdbcTransactionManager")
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','APPROVE_INVESTMENT_CANCELLATION_POLICY')")
  public Revision approve(long product, String code, long revision) {
    var actor = access.authorize("APPROVE_INVESTMENT_CANCELLATION_POLICY");
    code(code, revision);
    products.product(product, true);
    var rows = lookup(actor.tenant(), product, code, revision, null);
    if (rows.isEmpty())
      throw new InvestmentApplicationData.Conflict("CANCELLATION_POLICY_UNAVAILABLE");
    var proposed = rows.getFirst();
    if (proposed.approver() != null) {
      if (proposed.approver() == actor.id()) return proposed;
      throw new InvestmentApplicationData.Conflict("CANCELLATION_POLICY_ALREADY_APPROVED");
    }
    if (proposed.author() == actor.id())
      throw new org.springframework.security.access.AccessDeniedException(
          "A separate policy approver is required.");
    var d = proposed.definition();
    validate(code, d, InvestmentServicingAccess.businessDate());
    requireSupportedTerm(product, d);
    if (jdbc.queryForObject(
            """
        SELECT COUNT(*) FROM m_investment_cancellation_policy p
        JOIN m_investment_cancellation_approval a ON a.tenant_identifier=p.tenant_identifier
          AND a.product_id=p.product_id AND a.policy_code=p.policy_code AND a.revision=p.revision
        WHERE p.tenant_identifier=? AND p.product_id=? AND p.policy_code=?
          AND p.effective_from<=? AND p.effective_through>=?
        """,
            Long.class,
            actor.tenant(),
            product,
            code,
            date(d.effectiveThrough()),
            date(d.effectiveFrom()))
        != 0) throw invalid("effectiveFrom", "Approved policy validity periods must not overlap.");
    String now = time.now().toString();
    jdbc.update(
        """
        INSERT INTO m_investment_cancellation_approval
          (approver_id,approved_at,tenant_identifier,product_id,policy_code,revision)
        VALUES (?,?,?,?,?,?)
        """,
        actor.id(),
        now,
        actor.tenant(),
        product,
        code,
        revision);
    return new Revision(
        code, revision, d, proposed.author(), actor.id(), proposed.createdAt(), now);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CANCELLATION')")
  public Revision get(long product, String code, long revision) {
    var actor = access.authorize("READ_INVESTMENT_CANCELLATION");
    code(code, revision);
    products.product(product, false);
    var rows = lookup(actor.tenant(), product, code, revision, null);
    if (rows.isEmpty())
      throw new InvestmentApplicationData.Conflict("CANCELLATION_POLICY_UNAVAILABLE");
    return rows.getFirst();
  }

  Revision effective(String tenant, long product, String code, Long revision, LocalDate day) {
    if (day == null || code == null || (revision == null && !NON_RENEWAL.equals(code))) return null;
    var rows = lookup(tenant, product, code, revision, day);
    return rows.size() == 1 ? rows.getFirst() : null;
  }

  private List<Revision> lookup(
      String tenant, long product, String code, Long revision, LocalDate day) {
    var args = new java.util.ArrayList<Object>(List.of(tenant, product, code));
    String sql =
        """
        SELECT p.*,a.approver_id,a.approved_at FROM m_investment_cancellation_policy p
        LEFT JOIN m_investment_cancellation_approval a ON a.tenant_identifier=p.tenant_identifier
          AND a.product_id=p.product_id AND a.policy_code=p.policy_code AND a.revision=p.revision
        WHERE p.tenant_identifier=? AND p.product_id=? AND p.policy_code=?
        """;
    if (revision != null) {
      sql += " AND p.revision=?";
      args.add(revision);
    }
    if (day != null) {
      sql += " AND a.approver_id IS NOT NULL AND p.effective_from<=? AND p.effective_through>=?";
      args.add(Date.valueOf(day));
      args.add(Date.valueOf(day));
    }
    return jdbc.query(
        sql,
        (rs, index) ->
            new Revision(
                code,
                rs.getLong("revision"),
                JSON.fromJson(rs.getString("definition"), Definition.class),
                rs.getLong("author_id"),
                InvestmentServicingAccess.number(rs, "approver_id"),
                rs.getString("created_at"),
                rs.getString("approved_at")),
        args.toArray());
  }

  static void validate(String code, Definition d, LocalDate businessDate) {
    if (d == null
        || businessDate == null
        || d.convention() == null
        || d.approvalReference() == null
        || d.approvalReference().isBlank()
        || d.approvalReference().length() > 250)
      throw invalid(
          "definition", "Business date, supported convention and approval reference are required.");
    var from = date(d.effectiveFrom());
    if (from.toLocalDate().isBefore(businessDate) || date(d.effectiveThrough()).before(from))
      throw invalid("effectiveFrom", "Use ordered, nonretroactive effective dates.");
    if (NON_RENEWAL.equals(code)) {
      if (d.convention() != Convention.CALENDAR_DAYS_BEFORE_MATURITY
          || d.termDays() != null
          || d.basis() != null
          || (d.bands() != null && !d.bands().isEmpty())
          || d.noticeDays() == null
          || d.noticeDays() < 1
          || d.noticeDays() > 2)
        throw invalid("noticeDays", "Configure one or two calendar days without penalty bands.");
      return;
    }
    if (d.convention() != Convention.ACTUAL_CALENDAR_DAYS_FROM_ACTIVATION
        || d.termDays() == null
        || d.termDays() < 2
        || d.basis() == null
        || d.noticeDays() != null
        || d.bands() == null
        || d.bands().isEmpty()
        || d.bands().size() > 3660)
      throw invalid("bands", "An exact term, supported basis and penalty bands are required.");
    int expected = 1;
    for (var band : d.bands()) {
      if (band == null
          || band.firstDay() != expected
          || band.lastDay() < expected
          || band.lastDay() >= d.termDays()
          || !percentage(band.interestPercent())
          || !percentage(band.principalPercent()))
        throw invalid("bands", "Use ordered, contiguous early days and percentages from 0 to 100.");
      expected = band.lastDay() + 1;
    }
    if (expected != d.termDays())
      throw invalid("bands", "Every day before maturity must be covered.");
  }

  private void requireSupportedTerm(long product, Definition definition) {
    if (definition.termDays() == null) return;
    var policies =
        jdbc.queryForList(
            "SELECT policy_json FROM m_investment_product_policy WHERE product_id=?",
            String.class,
            product);
    if (policies.size() != 1)
      throw invalid(
          "termDays", "Configure the investment product before proposing a penalty term.");
    validation.validateTerm(
        JSON.fromJson(policies.getFirst(), InvestmentProductData.Policy.class),
        definition.termDays());
  }

  static Components calculate(
      Definition definition,
      long days,
      BigDecimal principal,
      BigDecimal grossInterest,
      MonetaryCurrency currency) {
    var band =
        definition.bands().stream()
            .filter(b -> days >= b.firstDay() && days <= b.lastDay())
            .findFirst()
            .orElseThrow();
    return new Components(
        component(grossInterest, band.interestPercent(), currency),
        component(principal, band.principalPercent(), currency));
  }

  private static BigDecimal component(
      BigDecimal basis, BigDecimal percent, MonetaryCurrency currency) {
    if (percent.signum() == 0) return Money.zero(currency).getAmount();
    if (basis == null) return null;
    return Money.of(currency, basis.multiply(percent).movePointLeft(2)).getAmount();
  }

  private static boolean percentage(BigDecimal value) {
    return value != null
        && value.scale() >= -2
        && value.scale() <= 8
        && value.signum() >= 0
        && value.compareTo(BigDecimal.valueOf(100)) <= 0;
  }

  private static void code(String code, long revision) {
    if (code == null || !code.matches("[A-Za-z0-9._-]{1,100}") || revision < 1)
      throw invalid("policyCode", "A supported policy code and positive revision are required.");
  }

  private static Date date(String date) {
    if (date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
      throw invalid("effectiveDate", "Use an ISO calendar date.");
    try {
      return Date.valueOf(LocalDate.parse(date));
    } catch (java.time.DateTimeException e) {
      throw invalid("effectiveDate", "Use a valid ISO calendar date.");
    }
  }

  private static Definition parse(String json) {
    if (json == null || json.length() > 500_000)
      throw invalid("definition", "A bounded policy definition is required.");
    try {
      return JSON.fromJson(json, Definition.class);
    } catch (com.google.gson.JsonParseException e) {
      throw invalid("definition", "A valid policy definition is required.");
    }
  }
}
