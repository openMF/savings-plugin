/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.instant;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.localDate;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.startOfDay;
import static org.apache.fineract.financialpanel.service.FinancialPanelJdbc.utcWallClock;
import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.CRM;
import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.DATE;
import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.INSTANT;
import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.MIFOS_X;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData.Event;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmTimeline;
import org.apache.fineract.financialpanel.data.FinancialPanelTransitionData;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads every recorded transition of a scope (a reporting window, one loan or one registration)
 * from the authoritative Mifos X records. Nothing is reconstructed from current snapshots: a
 * previous status is reported only when the source stores it, when it is the preceding recorded
 * event of the same stage, or when the Fineract loan state machine defines it. Retrieval is
 * bounded: a scope with more transitions than the limit is refused, never silently truncated.
 */
@Component
@RequiredArgsConstructor
class FinancialPanelTransitionReader {

  static final String RECORDED = "RECORDED";
  static final String PRIOR_RECORDED_EVENT = "PRIOR_RECORDED_EVENT";
  static final String FINERACT_LIFECYCLE = "FINERACT_LIFECYCLE";
  static final String INITIAL = "INITIAL";
  static final String NOT_RECORDED = "NOT_RECORDED";
  static final String NOT_APPLICABLE = "NOT_APPLICABLE";
  static final String NO_DELINQUENCY = "NO_DELINQUENCY";

  static final String PROSPECT_EVENTS = "m_prospect_stage_event";
  static final String ORIGINATION_EVENTS = "m_credit_origination_stage_event";
  static final String LOAN_LIFECYCLE = "m_loan";
  static final String AUDIT_LOG = "m_portfolio_command_source";
  static final String DELINQUENCY_HISTORY = "m_loan_delinquency_tag_history";

  /** Oldest first; equal instants keep a stable order by task, source and reference. */
  static final Comparator<FinancialPanelTransitionData> CHRONOLOGICAL =
      Comparator.comparing(FinancialPanelTransitionData::occurredOn)
          .thenComparing(FinancialPanelTransitionData::taskKey)
          .thenComparing(FinancialPanelTransitionData::source)
          .thenComparing(
              FinancialPanelTransitionData::sourceReference,
              Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(FinancialPanelTransitionData::type);

  private static final int PROCESSED_COMMAND = 1;

  private final NamedParameterJdbcTemplate jdbcTemplate;

  /** Prospect registration stage events, with the previous status stored on each event. */
  void registrationEvents(final Scope scope, final Bounded sink) {
    final Map<String, Object> parameters = scope.parameters();
    final StringBuilder where = new StringBuilder(" WHERE o.hierarchy LIKE :officeHierarchy");
    if (scope.officeId() != null) {
      where.append(" AND p.office_id = :officeId");
    }
    if (scope.registrationId() != null) {
      where.append(" AND p.id = :registrationId");
    }
    if (scope.clientId() != null) {
      where.append(" AND p.client_id = :clientId");
    }
    if (scope.from() != null) {
      where.append(" AND e.occurred_on_utc >= :fromTime AND e.occurred_on_utc < :toTime");
    }
    jdbcTemplate.query(
        "SELECT e.id, e.case_id, e.stage_code, e.previous_status, e.new_status,"
            + " e.occurred_on_utc, e.source, e.source_reference, e.reason,"
            + " actor.username AS actor_name, p.external_ref"
            + " FROM m_prospect_stage_event e"
            + " JOIN m_prospect_registration p ON p.id = e.case_id"
            + " JOIN m_office o ON o.id = p.office_id"
            + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
            + where
            + " ORDER BY e.occurred_on_utc, e.sequence_no, e.id"
            + sink.limit(),
        parameters,
        rs -> {
          sink.row();
          final String previous = rs.getString("previous_status");
          final String actor = rs.getString("actor_name");
          final String source = rs.getString("source");
          final long caseId = rs.getLong("case_id");
          sink.add(
              new FinancialPanelTransitionData(
                  FinancialPanelTaskAssembler.REGISTRATION_KEY + caseId,
                  null,
                  caseId,
                  null,
                  null,
                  FinancialPanelSection.PROSPECTS.name(),
                  rs.getString("stage_code"),
                  "PROSPECT_STAGE_EVENT",
                  previous,
                  previous == null ? NOT_RECORDED : RECORDED,
                  rs.getString("new_status"),
                  FinancialPanelLabels.describe(
                      "PROSPECT_STAGE_EVENT",
                      rs.getString("stage_code"),
                      null,
                      rs.getString("new_status"),
                      rs.getString("reason")),
                  actor == null ? source : actor,
                  FinancialPanelLabels.responsibleType(actor, source),
                  utcWallClock(rs, "occurred_on_utc"),
                  INSTANT,
                  PROSPECT_EVENTS,
                  PROSPECT_EVENTS + "#" + rs.getLong("id")));
        });
  }

  /**
   * Origination stage and score-component events. The previous status is the preceding recorded
   * event of the same stage (and component) over the application's whole event history.
   */
  void originationEvents(final Scope scope, final Bounded sink) {
    final Map<String, Object> parameters = scope.parameters();
    final StringBuilder where = new StringBuilder(" WHERE " + OFFICE_SCOPE);
    loanFilters(scope, where);
    if (scope.from() != null) {
      where.append(" AND e.occurred_on_utc < :toTime");
    }
    jdbcTemplate.query(
        "SELECT * FROM ("
            + " SELECT e.id, e.loan_id, e.stage_code, e.component_code, e.new_status,"
            + " e.occurred_on_utc, e.source, e.source_reference, e.reason,"
            + " actor.username AS actor_name, l.account_no,"
            + " LAG(e.new_status) OVER (PARTITION BY e.loan_id, e.stage_code, e.component_code"
            + " ORDER BY e.occurred_on_utc, e.id) AS previous_status"
            + " FROM m_credit_origination_stage_event e"
            + " JOIN m_loan l ON l.id = e.loan_id AND l.client_id = e.client_id"
            + LOAN_JOINS
            + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
            + where
            + ") x"
            + (scope.from() == null ? "" : " WHERE x.occurred_on_utc >= :fromTime")
            + " ORDER BY x.occurred_on_utc, x.id"
            + sink.limit(),
        parameters,
        rs -> {
          sink.row();
          final String stage = rs.getString("stage_code");
          final String component = rs.getString("component_code");
          final String previous = rs.getString("previous_status");
          final String actor = rs.getString("actor_name");
          final String source = rs.getString("source");
          final long loanId = rs.getLong("loan_id");
          final String type = component == null ? "STAGE_EVENT" : "SCORE_COMPONENT_EVENT";
          sink.add(
              new FinancialPanelTransitionData(
                  FinancialPanelTaskAssembler.LOAN_KEY + loanId,
                  null,
                  null,
                  loanId,
                  rs.getString("account_no"),
                  FinancialPanelSection.ofOriginationStage(stage).name(),
                  stage,
                  type,
                  previous,
                  previous == null ? NOT_RECORDED : PRIOR_RECORDED_EVENT,
                  rs.getString("new_status"),
                  FinancialPanelLabels.describe(
                      type, stage, component, rs.getString("new_status"), rs.getString("reason")),
                  actor == null ? source : actor,
                  FinancialPanelLabels.responsibleType(actor, source),
                  utcWallClock(rs, "occurred_on_utc"),
                  INSTANT,
                  ORIGINATION_EVENTS + (source == null ? "" : ":" + source),
                  ORIGINATION_EVENTS + "#" + rs.getLong("id")));
        });
  }

  /**
   * Fineract loan lifecycle transitions recorded on m_loan: submission (created_on_utc, else the
   * submitted date), approval, rejection, withdrawal, disbursement and closing dates with their
   * users. Fineract also closes a rejected or withdrawn loan, which is not a second transition.
   */
  void lifecycle(final Scope scope, final Bounded sink) {
    final Map<String, Object> parameters = scope.parameters();
    final StringBuilder where = new StringBuilder(" WHERE " + OFFICE_SCOPE);
    loanFilters(scope, where);
    if (scope.from() != null) {
      where.append(
          " AND ((l.submittedon_date >= :fromDate AND l.submittedon_date <= :toDate)"
              + " OR (l.created_on_utc >= :fromInstant AND l.created_on_utc < :toInstant)"
              + " OR (l.approvedon_date >= :fromDate AND l.approvedon_date <= :toDate)"
              + " OR (l.rejectedon_date >= :fromDate AND l.rejectedon_date <= :toDate)"
              + " OR (l.withdrawnon_date >= :fromDate AND l.withdrawnon_date <= :toDate)"
              + " OR (l.disbursedon_date >= :fromDate AND l.disbursedon_date <= :toDate)"
              + " OR (l.closedon_date >= :fromDate AND l.closedon_date <= :toDate))");
    }
    jdbcTemplate.query(
        "SELECT l.id AS loan_id, l.account_no, l.submittedon_date, l.created_on_utc,"
            + " submitted.username AS submitted_by, l.approvedon_date,"
            + " approved.username AS approved_by, l.rejectedon_date,"
            + " rejected.username AS rejected_by, l.withdrawnon_date,"
            + " withdrawn.username AS withdrawn_by, l.disbursedon_date,"
            + " disbursed.username AS disbursed_by, l.closedon_date,"
            + " closed.username AS closed_by, l.loan_status_id"
            + " FROM m_loan l"
            + LOAN_JOINS
            + " LEFT JOIN m_appuser submitted ON submitted.id = l.created_by"
            + " LEFT JOIN m_appuser approved ON approved.id = l.approvedon_userid"
            + " LEFT JOIN m_appuser rejected ON rejected.id = l.rejectedon_userid"
            + " LEFT JOIN m_appuser withdrawn ON withdrawn.id = l.withdrawnon_userid"
            + " LEFT JOIN m_appuser disbursed ON disbursed.id = l.disbursedon_userid"
            + " LEFT JOIN m_appuser closed ON closed.id = l.closedon_userid"
            + where
            + " ORDER BY l.id"
            + sink.limit(),
        parameters,
        rs -> {
          sink.row();
          final long loanId = rs.getLong("loan_id");
          final String accountNo = rs.getString("account_no");
          final OffsetDateTime created = instant(rs, "created_on_utc");
          final String pending = LoanStatus.SUBMITTED_AND_PENDING_APPROVAL.name();
          lifecycleEvent(
              scope,
              sink,
              loanId,
              accountNo,
              "LOAN_SUBMITTED",
              null,
              null,
              INITIAL,
              pending,
              "Loan application submitted",
              rs.getString("submitted_by"),
              created != null ? created : startOfDay(localDate(rs, "submittedon_date")),
              created != null ? INSTANT : DATE,
              created != null ? "m_loan.created_on_utc" : "m_loan.submittedon_date");
          lifecycleDate(
              scope,
              sink,
              rs,
              loanId,
              accountNo,
              "approvedon_date",
              "approved_by",
              "LOAN_APPROVED",
              "APPROVAL",
              pending,
              LoanStatus.APPROVED.name(),
              "Loan application approved");
          lifecycleDate(
              scope,
              sink,
              rs,
              loanId,
              accountNo,
              "rejectedon_date",
              "rejected_by",
              "LOAN_REJECTED",
              "APPROVAL",
              pending,
              LoanStatus.REJECTED.name(),
              "Loan application rejected");
          lifecycleDate(
              scope,
              sink,
              rs,
              loanId,
              accountNo,
              "withdrawnon_date",
              "withdrawn_by",
              "LOAN_WITHDRAWN",
              "APPROVAL",
              pending,
              LoanStatus.WITHDRAWN_BY_CLIENT.name(),
              "Loan application withdrawn by the client");
          lifecycleDate(
              scope,
              sink,
              rs,
              loanId,
              accountNo,
              "disbursedon_date",
              "disbursed_by",
              "LOAN_DISBURSED",
              "DISBURSEMENT",
              LoanStatus.APPROVED.name(),
              LoanStatus.ACTIVE.name(),
              "Loan disbursed");
          final LoanStatus status = LoanStatus.fromInt(rs.getInt("loan_status_id"));
          if (status.isClosed()) {
            lifecycleDate(
                scope,
                sink,
                rs,
                loanId,
                accountNo,
                "closedon_date",
                "closed_by",
                "LOAN_CLOSED",
                null,
                null,
                status.name(),
                status.isClosedObligationsMet() ? "Loan settled" : "Loan closed");
          }
        });
  }

  /** Processed collection commands of the Mifos X audit log; they change no recorded status. */
  void collectionActions(final Scope scope, final Bounded sink) {
    final Map<String, Object> parameters = scope.parameters();
    parameters.put("processed", PROCESSED_COMMAND);
    final StringBuilder where =
        new StringBuilder(
            " WHERE cs.status = :processed AND "
                + FinancialPanelPopulationReader.collectionCommands("cs", parameters)
                + " AND "
                + OFFICE_SCOPE);
    loanFilters(scope, where);
    if (scope.from() != null) {
      where.append(" AND cs.made_on_date_utc >= :fromInstant AND cs.made_on_date_utc < :toInstant");
    }
    jdbcTemplate.query(
        "SELECT cs.id, cs.loan_id, cs.entity_name, cs.action_name, cs.made_on_date_utc,"
            + " maker.username AS maker_name, l.account_no"
            + " FROM m_portfolio_command_source cs"
            + " JOIN m_loan l ON l.id = cs.loan_id"
            + LOAN_JOINS
            + " LEFT JOIN m_appuser maker ON maker.id = cs.maker_id"
            + where
            + " ORDER BY cs.made_on_date_utc, cs.id"
            + sink.limit(),
        parameters,
        rs -> {
          sink.row();
          final long loanId = rs.getLong("loan_id");
          final String maker = rs.getString("maker_name");
          sink.add(
              new FinancialPanelTransitionData(
                  FinancialPanelTaskAssembler.LOAN_KEY + loanId,
                  null,
                  null,
                  loanId,
                  rs.getString("account_no"),
                  FinancialPanelSection.COLLECTIONS.name(),
                  null,
                  "COLLECTION_ACTION",
                  null,
                  NOT_APPLICABLE,
                  null,
                  FinancialPanelLabels.command(
                      rs.getString("entity_name"), rs.getString("action_name")),
                  maker == null ? MIFOS_X : maker,
                  FinancialPanelLabels.responsibleType(maker, AUDIT_LOG),
                  instant(rs, "made_on_date_utc"),
                  INSTANT,
                  AUDIT_LOG,
                  AUDIT_LOG + "#" + rs.getLong("id")));
        });
  }

  /**
   * Fineract delinquency classification changes. A classification added on the day the previous one
   * was lifted replaces it; a lift without a replacement returns the loan to NO_DELINQUENCY. Dates
   * only: Fineract records the classification date, not its time.
   */
  void delinquency(final Scope scope, final Bounded sink) {
    final Map<String, Object> parameters = scope.parameters();
    final StringBuilder where = new StringBuilder(" WHERE " + OFFICE_SCOPE);
    loanFilters(scope, where);
    if (scope.from() != null) {
      where.append(
          " AND h.loan_id IN (SELECT changed.loan_id FROM m_loan_delinquency_tag_history changed"
              + " WHERE (changed.addedon_date >= :fromDate AND changed.addedon_date <= :toDate)"
              + " OR (changed.liftedon_date >= :fromDate AND changed.liftedon_date <= :toDate))");
    }
    final List<TagRow> rows =
        jdbcTemplate.query(
            "SELECT h.id, h.loan_id, h.addedon_date, h.liftedon_date, r.classification,"
                + " creator.username AS created_by_name, lifter.username AS lifted_by_name,"
                + " l.account_no"
                + " FROM m_loan_delinquency_tag_history h"
                + " JOIN m_delinquency_range r ON r.id = h.delinquency_range_id"
                + " JOIN m_loan l ON l.id = h.loan_id"
                + LOAN_JOINS
                + " LEFT JOIN m_appuser creator ON creator.id = h.created_by"
                + " LEFT JOIN m_appuser lifter ON lifter.id = h.last_modified_by"
                + where
                + " ORDER BY h.loan_id, h.addedon_date, h.id"
                + sink.limit(),
            parameters,
            (rs, rowNumber) ->
                new TagRow(
                    rs.getLong("id"),
                    rs.getLong("loan_id"),
                    rs.getString("account_no"),
                    localDate(rs, "addedon_date"),
                    localDate(rs, "liftedon_date"),
                    rs.getString("classification"),
                    rs.getString("created_by_name"),
                    rs.getString("lifted_by_name")));
    rows.forEach(ignored -> sink.row());
    final Map<Long, List<TagRow>> byLoan = new HashMap<>();
    rows.forEach(
        row -> byLoan.computeIfAbsent(row.loanId(), ignored -> new ArrayList<>()).add(row));
    byLoan
        .values()
        .forEach(
            tags -> {
              for (int i = 0; i < tags.size(); i++) {
                final TagRow tag = tags.get(i);
                final TagRow replaced = i > 0 ? tags.get(i - 1) : null;
                final boolean replaces =
                    replaced != null && Objects.equals(replaced.liftedOn(), tag.addedOn());
                delinquencyEvent(
                    scope,
                    sink,
                    tag,
                    tag.addedOn(),
                    replaces ? replaced.classification() : NO_DELINQUENCY,
                    replaced == null ? INITIAL : PRIOR_RECORDED_EVENT,
                    tag.classification(),
                    "Delinquency classification " + tag.classification() + " assigned",
                    tag.createdBy());
                final TagRow next = i + 1 < tags.size() ? tags.get(i + 1) : null;
                if (tag.liftedOn() != null
                    && (next == null || !tag.liftedOn().equals(next.addedOn()))) {
                  delinquencyEvent(
                      scope,
                      sink,
                      tag,
                      tag.liftedOn(),
                      tag.classification(),
                      PRIOR_RECORDED_EVENT,
                      NO_DELINQUENCY,
                      "Delinquency classification " + tag.classification() + " lifted",
                      tag.liftedBy());
                }
              }
            });
  }

  /** The verified CRM timeline events of one Opportunity, inside the scope's window. */
  void crmEvents(final Scope scope, final CrmTimeline timeline, final Bounded sink) {
    final boolean credit = "CREDIT".equals(timeline.productKind());
    final String taskKey =
        timeline.loanId() != null
            ? FinancialPanelTaskAssembler.LOAN_KEY + timeline.loanId()
            : FinancialPanelTaskAssembler.CRM_KEY + timeline.applicationId();
    for (Event event : timeline.events()) {
      if (!scope.contains(event.occurredOn())) {
        continue;
      }
      final FinancialPanelSection section = crmSection(event, credit);
      if (!scope.section(section)) {
        continue;
      }
      sink.add(
          new FinancialPanelTransitionData(
              taskKey,
              timeline.applicationId(),
              null,
              timeline.loanId(),
              null,
              section.name(),
              event.stage(),
              event.type(),
              null,
              NOT_RECORDED,
              crmStatus(event),
              FinancialPanelLabels.describe(
                  event.type(), event.stage(), event.subject(), event.status(), event.reason()),
              event.actorName() == null ? CRM : event.actorName(),
              FinancialPanelLabels.responsibleType(event.actorName(), CRM),
              event.occurredOn(),
              INSTANT,
              event.source(),
              event.sourceReference()));
    }
  }

  /** CRM stage events keep their stage's section; decisions follow the WEB-1669 departments. */
  static FinancialPanelSection crmSection(final Event event, final boolean credit) {
    if (!credit) {
      return FinancialPanelSection.PROSPECTS;
    }
    if ("CRM_HUMAN_DECISION".equals(event.type())) {
      return "AML_DECISION".equals(event.subject()) || "ONBOARDING_APPROVAL".equals(event.subject())
          ? FinancialPanelSection.PROSPECTS
          : FinancialPanelSection.CREDITS;
    }
    return FinancialPanelSection.ofOriginationStage(event.stage());
  }

  private static String crmStatus(final Event event) {
    return switch (event.type()) {
      case "CRM_STAGE_ENTERED" -> "ENTERED";
      case "CRM_STAGE_COMPLETED" -> "COMPLETED";
      default -> event.status();
    };
  }

  private static void lifecycleDate(
      final Scope scope,
      final Bounded sink,
      final ResultSet rs,
      final long loanId,
      final String accountNo,
      final String dateColumn,
      final String actorColumn,
      final String type,
      final String stage,
      final String previous,
      final String next,
      final String description)
      throws SQLException {
    final LocalDate date = localDate(rs, dateColumn);
    if (date == null) {
      return;
    }
    lifecycleEvent(
        scope,
        sink,
        loanId,
        accountNo,
        type,
        stage,
        previous,
        previous == null ? NOT_RECORDED : FINERACT_LIFECYCLE,
        next,
        description,
        rs.getString(actorColumn),
        startOfDay(date),
        DATE,
        "m_loan." + dateColumn);
  }

  private static void lifecycleEvent(
      final Scope scope,
      final Bounded sink,
      final long loanId,
      final String accountNo,
      final String type,
      final String stage,
      final String previous,
      final String evidence,
      final String next,
      final String description,
      final String actor,
      final OffsetDateTime occurredOn,
      final String precision,
      final String source) {
    if (occurredOn == null || !scope.contains(occurredOn)) {
      return;
    }
    sink.add(
        new FinancialPanelTransitionData(
            FinancialPanelTaskAssembler.LOAN_KEY + loanId,
            null,
            null,
            loanId,
            accountNo,
            FinancialPanelSection.CREDITS.name(),
            stage,
            type,
            previous,
            evidence,
            next,
            description,
            actor == null ? MIFOS_X : actor,
            FinancialPanelLabels.responsibleType(actor, LOAN_LIFECYCLE),
            occurredOn,
            precision,
            source,
            LOAN_LIFECYCLE + "#" + loanId));
  }

  private static void delinquencyEvent(
      final Scope scope,
      final Bounded sink,
      final TagRow tag,
      final LocalDate date,
      final String previous,
      final String evidence,
      final String next,
      final String description,
      final String actor) {
    final OffsetDateTime occurredOn = startOfDay(date);
    if (occurredOn == null || !scope.contains(occurredOn)) {
      return;
    }
    sink.add(
        new FinancialPanelTransitionData(
            FinancialPanelTaskAssembler.LOAN_KEY + tag.loanId(),
            null,
            null,
            tag.loanId(),
            tag.accountNo(),
            FinancialPanelSection.COLLECTIONS.name(),
            null,
            "DELINQUENCY_CLASSIFICATION",
            previous,
            evidence,
            next,
            description,
            actor == null ? MIFOS_X : actor,
            FinancialPanelLabels.responsibleType(actor, DELINQUENCY_HISTORY),
            occurredOn,
            DATE,
            DELINQUENCY_HISTORY,
            DELINQUENCY_HISTORY + "#" + tag.id()));
  }

  private static void loanFilters(final Scope scope, final StringBuilder where) {
    if (scope.officeId() != null) {
      where.append(" AND c.office_id = :officeId");
    }
    if (scope.loanId() != null) {
      where.append(" AND l.id = :loanId");
    }
  }

  private static final String LOAN_JOINS =
      " JOIN m_client c ON c.id = l.client_id"
          + " JOIN m_office o ON o.id = c.office_id"
          + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id";

  private static final String OFFICE_SCOPE =
      "(o.hierarchy LIKE :officeHierarchy OR transfer_o.hierarchy LIKE :officeHierarchy)";

  private record TagRow(
      long id,
      long loanId,
      String accountNo,
      LocalDate addedOn,
      LocalDate liftedOn,
      String classification,
      String createdBy,
      String liftedBy) {}

  /**
   * One retrieval scope. from/to are an inclusive UTC event-date window (null for a whole task
   * history); loanId, registrationId and clientId narrow it to one task; section, when set, keeps
   * only that section's transitions.
   */
  record Scope(
      String officeHierarchy,
      Long officeId,
      LocalDate from,
      LocalDate to,
      Long loanId,
      Long registrationId,
      Long clientId,
      FinancialPanelSection onlySection) {

    boolean contains(final OffsetDateTime occurredOn) {
      if (occurredOn == null) {
        return false;
      }
      if (from == null) {
        return true;
      }
      final LocalDate date = occurredOn.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
      return !date.isBefore(from) && !date.isAfter(to);
    }

    boolean section(final FinancialPanelSection section) {
      return onlySection == null || onlySection == section;
    }

    Map<String, Object> parameters() {
      final Map<String, Object> parameters = new HashMap<>();
      parameters.put("officeHierarchy", officeHierarchy);
      if (officeId != null) {
        parameters.put("officeId", officeId);
      }
      if (loanId != null) {
        parameters.put("loanId", loanId);
      }
      if (registrationId != null) {
        parameters.put("registrationId", registrationId);
      }
      if (clientId != null) {
        parameters.put("clientId", clientId);
      }
      if (from != null) {
        parameters.put("fromDate", from);
        parameters.put("toDate", to);
        parameters.put("fromTime", from.atStartOfDay());
        parameters.put("toTime", to.plusDays(1).atStartOfDay());
        parameters.put("fromInstant", from.atStartOfDay().atOffset(ZoneOffset.UTC));
        parameters.put("toInstant", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
      }
      return parameters;
    }
  }

  /** Collects transitions and refuses a scope holding more than max of them. */
  static final class Bounded {

    private final int max;
    private final Predicate<FinancialPanelTransitionData> accepts;
    private final List<FinancialPanelTransitionData> items = new ArrayList<>();
    private int rows;

    Bounded(final int max, final Predicate<FinancialPanelTransitionData> accepts) {
      this.max = max;
      this.accepts = accepts;
    }

    /**
     * Counts one source row across every query of the scope. Each query fetches at most max + 1
     * rows, so more than max source rows refuses the scope before any filtering could hide a cut;
     * the bound is therefore conservative and never truncates.
     */
    void row() {
      if (++rows > max) {
        throw tooLarge(max);
      }
    }

    void add(final FinancialPanelTransitionData transition) {
      if (!accepts.test(transition)) {
        return;
      }
      if (items.size() >= max) {
        throw tooLarge(max);
      }
      items.add(transition);
    }

    private static PlatformApiDataValidationException tooLarge(final int max) {
      return new PlatformApiDataValidationException(
          List.of(
              ApiParameterError.generalError(
                  "validation.msg.financialPanel.scope.too.large",
                  "The requested scope holds more than "
                      + max
                      + " recorded transitions; narrow the dates, section or branch.")));
    }

    /** Fetch one row beyond the bound so an oversized scope is detected without loading it. */
    String limit() {
      return " LIMIT " + (max + 1);
    }

    List<FinancialPanelTransitionData> sorted() {
      final List<FinancialPanelTransitionData> sorted = new ArrayList<>(items);
      sorted.sort(CHRONOLOGICAL);
      return List.copyOf(sorted);
    }

    int size() {
      return items.size();
    }
  }
}
