/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.instant;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.localDate;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.nullableLong;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.utcWallClock;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmProspect;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmProspects;
import org.apache.fineract.financialpanel.data.FinancialPanelSourceData;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData;
import org.apache.fineract.financialpanel.service.FinancialPanelTaskAssembler.CollectionRow;
import org.apache.fineract.financialpanel.service.FinancialPanelTaskAssembler.RegistrationRow;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Streams the authorized task population of the three sections. Each source is read once, in bulk
 * and office-scoped: the WEB-1670 origination population, the deposit and investment CRM prospects,
 * pending Mifos prospect registrations and active disbursed loans. Identities are correlated only
 * through verified references, so a record is never counted twice: a CRM write-back enriches its
 * Fineract loan, an undisbursed application stays in origination and a disbursed one moves to
 * collections, and a registration already used as an application's onboarding evidence is folded
 * into that application.
 */
@Component
@RequiredArgsConstructor
class FinancialPanelPopulationReader {

  static final String DEDUPLICATION_RULE_LOAN =
      "CRM_OPPORTUNITY_WRITTEN_BACK_WITH_LOAN_AND_CLIENT_IS_THE_LOAN";
  static final String DEDUPLICATION_RULE_DISBURSED =
      "FINERACT_DISBURSEMENT_MOVES_A_LOAN_FROM_CREDITS_TO_COLLECTIONS";
  static final String DEDUPLICATION_RULE_REGISTRATION =
      "REGISTRATION_USED_AS_ONBOARDING_EVIDENCE_IS_THE_APPLICATION";
  static final String DEDUPLICATION_RULE_UNVERIFIED =
      "RECORDS_WITHOUT_A_SHARED_VERIFIED_IDENTITY_ARE_LISTED_SEPARATELY";

  static final List<String> PENDING_REGISTRATION_STATUSES =
      List.of("PENDING", "IN_PROGRESS", "SUBMITTED");

  private static final int PROCESSED_COMMAND = 1;

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final CreditOriginationPanelReader originationReader;

  /** Streams every authorized task to the sink and reports sources, coverage and folds. */
  Result read(
      final FinancialPanelAccess access,
      final String officeHierarchy,
      final Long officeId,
      final LocalDate businessDate,
      final Consumer<FinancialPanelTaskData> sink) {
    final List<FinancialPanelSourceData> sources = new ArrayList<>();
    final Map<FinancialPanelSection, List<String>> coverage = new HashMap<>();
    final Set<Long> foldedRegistrations = new HashSet<>();
    long folded = 0;

    if (access.loans()) {
      final CreditOriginationSyncData sync =
          originationReader.streamOrigination(
              officeHierarchy,
              officeId,
              businessDate,
              item -> {
                final FinancialPanelTaskData task = FinancialPanelTaskAssembler.origination(item);
                if (item.application().references().prospectId() != null) {
                  foldedRegistrations.add(item.application().references().prospectId());
                }
                if (FinancialPanelSection.PROSPECTS.name().equals(task.section())
                    && !access.prospects()) {
                  return;
                }
                sink.accept(task);
              });
      sources.add(crm("CREDIT_PIPELINE", sync));
    } else if (access.prospects()) {
      coverage
          .computeIfAbsent(FinancialPanelSection.PROSPECTS, ignored -> new ArrayList<>())
          .add("CREDIT_PROSPECTS_REQUIRE_READ_LOAN");
    }

    if (access.prospects()) {
      final CrmProspects prospects = originationReader.readCrmProspects(officeHierarchy, officeId);
      for (CrmProspect prospect : prospects.prospects()) {
        final FinancialPanelTaskData task =
            FinancialPanelTaskAssembler.crmProspect(prospect, businessDate);
        if (task != null) {
          sink.accept(task);
        }
      }
      sources.add(crm("DEPOSIT_INVESTMENT_PROSPECTS", prospects.sync()));
      if (!"AVAILABLE".equals(prospects.sync().status())) {
        coverage
            .computeIfAbsent(FinancialPanelSection.PROSPECTS, ignored -> new ArrayList<>())
            .add("DEPOSIT_INVESTMENT_PROSPECTS_" + prospects.sync().status());
      }
      for (RegistrationRow row : registrations(officeHierarchy, officeId)) {
        if (foldedRegistrations.contains(row.prospectId())) {
          folded++;
          continue;
        }
        sink.accept(FinancialPanelTaskAssembler.registration(row, businessDate));
      }
    }

    if (access.section(FinancialPanelSection.COLLECTIONS)) {
      for (CollectionRow row : collections(officeHierarchy, officeId, businessDate)) {
        sink.accept(FinancialPanelTaskAssembler.collection(row, businessDate));
      }
    } else if (access.loans()) {
      coverage
          .computeIfAbsent(FinancialPanelSection.COLLECTIONS, ignored -> new ArrayList<>())
          .add("COLLECTIONS_REQUIRE_READ_AUDIT");
    }
    sources.add(
        new FinancialPanelSourceData(
            FinancialPanelLabels.MIFOS_X,
            FinancialPanelLabels.MIFOS_X,
            FinancialPanelTaskAssembler.LIVE,
            null,
            null,
            null));
    return new Result(List.copyOf(sources), coverage, folded);
  }

  static FinancialPanelSourceData crm(final String scope, final CreditOriginationSyncData sync) {
    return new FinancialPanelSourceData(
        sync.source(),
        scope,
        sync.status(),
        sync.observedAt(),
        sync.maxAgeSeconds(),
        sync.staleCount());
  }

  /** Pending registrations with their current stage (by sequence) and latest recorded action. */
  List<RegistrationRow> registrations(final String officeHierarchy, final Long officeId) {
    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", officeHierarchy);
    parameters.put("pendingStatuses", PENDING_REGISTRATION_STATUSES);
    String branch = "";
    if (officeId != null) {
      branch = " AND p.office_id = :officeId";
      parameters.put("officeId", officeId);
    }
    final String sql =
        "WITH reg AS ("
            + " SELECT p.id, p.external_ref, p.display_name, p.office_id, o.name AS office_name,"
            + " p.client_id, p.registration_status, p.assigned_user_id,"
            + " au.username AS assigned_username, ast.id AS assigned_staff_id,"
            + " ast.display_name AS assigned_staff_name"
            + " FROM m_prospect_registration p"
            + " JOIN m_office o ON o.id = p.office_id"
            + " LEFT JOIN m_appuser au ON au.id = p.assigned_user_id"
            + " LEFT JOIN m_staff ast ON ast.id = au.staff_id"
            + " WHERE o.hierarchy LIKE :officeHierarchy"
            + " AND p.registration_status IN (:pendingStatuses)"
            + branch
            + "), current_stage AS ("
            + " SELECT e.case_id, e.stage_code, e.new_status, e.reason, e.occurred_on_utc,"
            + " ROW_NUMBER() OVER (PARTITION BY e.case_id"
            + " ORDER BY e.sequence_no DESC, e.recorded_on_utc DESC, e.id DESC) AS rn"
            + " FROM m_prospect_stage_event e WHERE e.case_id IN (SELECT reg.id FROM reg)"
            + "), last_action AS ("
            + " SELECT e.case_id, e.stage_code, e.new_status, e.reason, e.occurred_on_utc,"
            + " e.source, e.source_reference, actor.username AS actor_name,"
            + " ROW_NUMBER() OVER (PARTITION BY e.case_id"
            + " ORDER BY e.occurred_on_utc DESC, e.sequence_no DESC, e.id DESC) AS rn"
            + " FROM m_prospect_stage_event e"
            + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
            + " WHERE e.case_id IN (SELECT reg.id FROM reg)"
            + ")"
            + " SELECT reg.*, cs.stage_code AS current_stage, cs.new_status AS current_status,"
            + " cs.reason AS current_reason, cs.occurred_on_utc AS current_on,"
            + " la.stage_code AS action_stage, la.new_status AS action_status,"
            + " la.reason AS action_reason, la.occurred_on_utc AS action_on,"
            + " la.actor_name AS action_actor, la.source AS action_source,"
            + " la.source_reference AS action_reference"
            + " FROM reg"
            + " LEFT JOIN current_stage cs ON cs.case_id = reg.id AND cs.rn = 1"
            + " LEFT JOIN last_action la ON la.case_id = reg.id AND la.rn = 1"
            + " ORDER BY reg.id";
    return jdbcTemplate.query(
        sql,
        parameters,
        (rs, rowNumber) ->
            new RegistrationRow(
                rs.getLong("id"),
                rs.getString("external_ref"),
                rs.getString("display_name"),
                rs.getLong("office_id"),
                rs.getString("office_name"),
                nullableLong(rs, "client_id"),
                rs.getString("registration_status"),
                nullableLong(rs, "assigned_user_id"),
                rs.getString("assigned_username"),
                nullableLong(rs, "assigned_staff_id"),
                rs.getString("assigned_staff_name"),
                rs.getString("current_stage"),
                rs.getString("current_status"),
                rs.getString("current_reason"),
                utcWallClock(rs, "current_on"),
                rs.getString("action_stage"),
                rs.getString("action_status"),
                rs.getString("action_reason"),
                utcWallClock(rs, "action_on"),
                rs.getString("action_actor"),
                rs.getString("action_source"),
                rs.getString("action_reference")));
  }

  /**
   * Active disbursed loans with Fineract arrears aging, the open delinquency classification, an
   * active delinquency pause and the latest processed collection command of the audit log.
   */
  List<CollectionRow> collections(
      final String officeHierarchy, final Long officeId, final LocalDate businessDate) {
    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", officeHierarchy);
    parameters.put("active", LoanStatus.ACTIVE.getValue());
    parameters.put("businessDate", businessDate);
    parameters.put("processed", PROCESSED_COMMAND);
    String branch = "";
    if (officeId != null) {
      branch = " AND c.office_id = :officeId";
      parameters.put("officeId", officeId);
    }
    final String sql =
        "WITH loan_scope AS ("
            + " SELECT l.id AS loan_id, l.account_no, l.client_id, c.display_name AS client_name,"
            + " c.office_id, o.name AS office_name, l.product_id, product.name AS product_name,"
            + " l.currency_code, l.disbursedon_date, l.loan_officer_id,"
            + " officer.display_name AS loan_officer_name"
            + " FROM m_loan l"
            + " JOIN m_client c ON c.id = l.client_id"
            + " JOIN m_office o ON o.id = c.office_id"
            + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
            + " LEFT JOIN m_staff officer ON officer.id = l.loan_officer_id"
            + " LEFT JOIN m_product_loan product ON product.id = l.product_id"
            + " WHERE l.loan_status_id = :active AND l.disbursedon_date IS NOT NULL"
            + " AND (o.hierarchy LIKE :officeHierarchy"
            + " OR transfer_o.hierarchy LIKE :officeHierarchy)"
            + branch
            + "), last_action AS ("
            + " SELECT cs.loan_id, cs.id AS command_id, cs.entity_name, cs.action_name,"
            + " cs.made_on_date_utc, maker.username AS maker_name,"
            + " ROW_NUMBER() OVER (PARTITION BY cs.loan_id"
            + " ORDER BY cs.made_on_date_utc DESC, cs.id DESC) AS rn"
            + " FROM m_portfolio_command_source cs"
            + " LEFT JOIN m_appuser maker ON maker.id = cs.maker_id"
            + " WHERE cs.loan_id IN (SELECT ls.loan_id FROM loan_scope ls)"
            + " AND cs.status = :processed AND "
            + collectionCommands("cs", parameters)
            + "), tag AS ("
            + " SELECT h.loan_id, r.classification, h.addedon_date,"
            + " ROW_NUMBER() OVER (PARTITION BY h.loan_id"
            + " ORDER BY h.addedon_date DESC, h.id DESC) AS rn"
            + " FROM m_loan_delinquency_tag_history h"
            + " JOIN m_delinquency_range r ON r.id = h.delinquency_range_id"
            + " WHERE h.loan_id IN (SELECT ls.loan_id FROM loan_scope ls)"
            + " AND h.liftedon_date IS NULL"
            + ")"
            + " SELECT s.*, a.total_overdue_derived, a.overdue_since_date_derived,"
            + " la.command_id, la.entity_name, la.action_name, la.made_on_date_utc,"
            + " la.maker_name, t.classification, t.addedon_date AS classified_on,"
            + " CASE WHEN EXISTS (SELECT 1 FROM m_loan_delinquency_action p"
            + " WHERE p.loan_id = s.loan_id AND p.action = 'PAUSE'"
            + " AND p.start_date <= :businessDate AND p.end_date >= :businessDate"
            + " AND NOT EXISTS (SELECT 1 FROM m_loan_delinquency_action r"
            + " WHERE r.loan_id = p.loan_id AND r.action = 'RESUME'"
            + " AND r.start_date >= p.start_date AND r.start_date <= :businessDate))"
            + " THEN 1 ELSE 0 END AS delinquency_paused"
            + " FROM loan_scope s"
            + " LEFT JOIN m_loan_arrears_aging a ON a.loan_id = s.loan_id"
            + " LEFT JOIN last_action la ON la.loan_id = s.loan_id AND la.rn = 1"
            + " LEFT JOIN tag t ON t.loan_id = s.loan_id AND t.rn = 1"
            + " ORDER BY s.loan_id";
    return jdbcTemplate.query(
        sql,
        parameters,
        (rs, rowNumber) ->
            new CollectionRow(
                rs.getLong("loan_id"),
                rs.getString("account_no"),
                nullableLong(rs, "client_id"),
                rs.getString("client_name"),
                nullableLong(rs, "office_id"),
                rs.getString("office_name"),
                nullableLong(rs, "product_id"),
                rs.getString("product_name"),
                rs.getString("currency_code"),
                localDate(rs, "disbursedon_date"),
                nullableLong(rs, "loan_officer_id"),
                rs.getString("loan_officer_name"),
                rs.getBigDecimal("total_overdue_derived"),
                localDate(rs, "overdue_since_date_derived"),
                rs.getString("classification"),
                localDate(rs, "classified_on"),
                rs.getInt("delinquency_paused") == 1,
                nullableLong(rs, "command_id"),
                rs.getString("entity_name"),
                rs.getString("action_name"),
                instant(rs, "made_on_date_utc"),
                rs.getString("maker_name")));
  }

  /** The audit-log predicate for collection commands, with its entity/action parameters bound. */
  static String collectionCommands(final String alias, final Map<String, Object> parameters) {
    final StringBuilder sql = new StringBuilder("(");
    int index = 0;
    for (var entry : FinancialPanelLabels.COLLECTION_COMMANDS.entrySet()) {
      if (index > 0) {
        sql.append(" OR ");
      }
      sql.append("(")
          .append(alias)
          .append(".entity_name = :collectionEntity")
          .append(index)
          .append(" AND ")
          .append(alias)
          .append(".action_name IN (:collectionActions")
          .append(index)
          .append("))");
      parameters.put("collectionEntity" + index, entry.getKey());
      parameters.put("collectionActions" + index, entry.getValue());
      index++;
    }
    return sql.append(")").toString();
  }

  /**
   * sources are the synchronization status of every source read; coverage lists, per section, the
   * parts the user may not read or that are unavailable; folded counts registrations counted as
   * their application.
   */
  record Result(
      List<FinancialPanelSourceData> sources,
      Map<FinancialPanelSection, List<String>> coverage,
      long folded) {}
}
