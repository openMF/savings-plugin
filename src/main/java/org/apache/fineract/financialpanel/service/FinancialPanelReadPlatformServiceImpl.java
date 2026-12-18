/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmTimeline;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmTimelines;
import org.apache.fineract.financialpanel.data.FinancialPanelCompletenessData;
import org.apache.fineract.financialpanel.data.FinancialPanelHistoryData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelSourceData;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.Deduplication;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.SectionSummary;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.TenDayTarget;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.Totals;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.References;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelTransitionData;
import org.apache.fineract.financialpanel.exception.FinancialPanelTaskNotFoundException;
import org.apache.fineract.financialpanel.service.FinancialPanelAggregator.Criteria;
import org.apache.fineract.financialpanel.service.FinancialPanelAggregator.SectionCounter;
import org.apache.fineract.financialpanel.service.FinancialPanelTransitionReader.Bounded;
import org.apache.fineract.financialpanel.service.FinancialPanelTransitionReader.Scope;
import org.apache.fineract.financialpanel.service.FinancialPanelValidation.TaskKey;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Consolidated, read-only lifecycle view: prospects (Twenty CRM and Mifos registrations), credits
 * (the WEB-1669/WEB-1670 origination fold) and collections (Fineract arrears and the Mifos X audit
 * log). Every count covers the complete authorized population; every timeline lists only recorded
 * evidence and names the sources that are partial or unavailable.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FinancialPanelReadPlatformServiceImpl implements FinancialPanelReadPlatformService {

  static final int MAX_REPORT_TRANSITIONS = 20_000;
  static final int MAX_HISTORY_TRANSITIONS = 5_000;

  static final String COMPLETE = "COMPLETE";
  static final String PARTIAL = "PARTIAL";
  static final String UNAVAILABLE = "UNAVAILABLE";
  static final String NOT_AUTHORIZED = "NOT_AUTHORIZED";

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final FinancialPanelPopulationReader populationReader;
  private final FinancialPanelTransitionReader transitionReader;
  private final CreditOriginationPanelReader originationReader;

  @Override
  public FinancialPanelSummaryData summary(final Long officeId) {
    final AppUser user = context.authenticatedUser();
    final FinancialPanelAccess access = FinancialPanelAccess.of(user);
    requireAny(access);
    FinancialPanelValidation.summaryOffice(officeId);
    final String officeHierarchy = hierarchy(user);
    authorizeOffice(officeId, officeHierarchy);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();

    final FinancialPanelAggregator aggregator =
        new FinancialPanelAggregator(Criteria.summary(officeId));
    final FinancialPanelPopulationReader.Result result =
        populationReader.read(access, officeHierarchy, officeId, businessDate, aggregator::accept);

    final List<SectionSummary> sections = new ArrayList<>();
    long pending = 0;
    long yellow = 0;
    long orange = 0;
    long red = 0;
    long unknown = 0;
    for (FinancialPanelSection section : FinancialPanelSection.values()) {
      final List<String> coverage = result.coverage().getOrDefault(section, List.of());
      if (!access.section(section)) {
        sections.add(new SectionSummary(section.name(), false, null, null, null, null, coverage));
        continue;
      }
      final SectionCounter counter = aggregator.section(section);
      sections.add(
          new SectionSummary(
              section.name(),
              true,
              counter.population,
              counter.pending,
              counter.aging(),
              counter.red,
              List.copyOf(coverage)));
      pending += counter.pending;
      yellow += counter.yellow;
      orange += counter.orange;
      red += counter.red;
      unknown += counter.unknown;
    }
    final Long overTen =
        access.prospects() ? aggregator.section(FinancialPanelSection.PROSPECTS).red : null;
    return new FinancialPanelSummaryData(
        businessDate,
        now(),
        officeId,
        FinancialPanelAging.UNIT,
        FinancialPanelAging.INACTIVE_THRESHOLD_DAYS,
        List.copyOf(sections),
        new Totals(pending, yellow, orange, red, unknown),
        new TenDayTarget(
            FinancialPanelAging.INACTIVE_THRESHOLD_DAYS,
            0,
            overTen,
            overTen == null ? null : overTen == 0),
        new Deduplication(
            result.folded(),
            List.of(
                FinancialPanelPopulationReader.DEDUPLICATION_RULE_LOAN,
                FinancialPanelPopulationReader.DEDUPLICATION_RULE_DISBURSED,
                FinancialPanelPopulationReader.DEDUPLICATION_RULE_REGISTRATION,
                FinancialPanelPopulationReader.DEDUPLICATION_RULE_UNVERIFIED)),
        result.sources());
  }

  @Override
  public FinancialPanelTasksData tasks(final FinancialPanelTasksRequest request) {
    final AppUser user = context.authenticatedUser();
    final FinancialPanelAccess access = FinancialPanelAccess.of(user);
    final FinancialPanelValidation.Validated validated = FinancialPanelValidation.tasks(request);
    final Criteria criteria = validated.criteria();
    requireAny(access);
    if (criteria.section() != null) {
      access.require(criteria.section());
    }
    final String officeHierarchy = hierarchy(user);
    authorizeOffice(criteria.officeId(), officeHierarchy);
    authorizeStaff(criteria.responsibleStaffId(), officeHierarchy);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();

    final FinancialPanelAggregator aggregator = new FinancialPanelAggregator(criteria);
    final FinancialPanelPopulationReader.Result result =
        populationReader.read(
            access, officeHierarchy, criteria.officeId(), businessDate, aggregator::accept);
    return new FinancialPanelTasksData(
        businessDate,
        now(),
        validated.filters(),
        FinancialPanelAging.UNIT,
        aggregator.filtered(),
        aggregator.facets(),
        aggregator.page(),
        access.describe(),
        result.sources());
  }

  @Override
  public FinancialPanelHistoryData history(final String taskKey) {
    final AppUser user = context.authenticatedUser();
    final FinancialPanelAccess access = FinancialPanelAccess.of(user);
    final TaskKey key = FinancialPanelValidation.taskKey(taskKey);
    final String officeHierarchy = hierarchy(user);
    return switch (key.type()) {
      case LOAN -> loanHistory(key.value(), key.id(), access, officeHierarchy, null);
      case REGISTRATION -> registrationHistory(key, access, officeHierarchy);
      case CRM -> crmHistory(key, access, officeHierarchy);
    };
  }

  @Override
  public FinancialPanelReportData timeAndMotionReport(final FinancialPanelReportRequest request) {
    final AppUser user = context.authenticatedUser();
    final FinancialPanelAccess access = FinancialPanelAccess.of(user);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final FinancialPanelReportData.Scope reportScope =
        FinancialPanelValidation.report(request, businessDate);
    requireAny(access);
    final FinancialPanelSection only = FinancialPanelSection.parse(reportScope.section());
    if (only != null) {
      access.require(only);
    }
    final String officeHierarchy = hierarchy(user);
    authorizeOffice(reportScope.officeId(), officeHierarchy);

    final Scope scope =
        new Scope(
            officeHierarchy,
            reportScope.officeId(),
            reportScope.from(),
            reportScope.to(),
            null,
            null,
            null,
            only);
    final Bounded sink =
        new Bounded(
            MAX_REPORT_TRANSITIONS,
            transition -> allowed(access, transition) && scope.section(section(transition)));
    final List<FinancialPanelCompletenessData> completeness = new ArrayList<>();
    if (wants(only, FinancialPanelSection.PROSPECTS)) {
      if (access.prospects()) {
        transitionReader.registrationEvents(scope, sink);
        completeness.add(registrationCompleteness());
      } else {
        completeness.add(notAuthorized(FinancialPanelTransitionReader.PROSPECT_EVENTS));
      }
    }
    if (wants(only, FinancialPanelSection.PROSPECTS)
        || wants(only, FinancialPanelSection.CREDITS)) {
      if (access.loans()) {
        transitionReader.originationEvents(scope, sink);
        completeness.add(originationCompleteness());
        if (wants(only, FinancialPanelSection.CREDITS)) {
          transitionReader.lifecycle(scope, sink);
          completeness.add(lifecycleCompleteness());
        }
      } else {
        completeness.add(notAuthorized(FinancialPanelTransitionReader.ORIGINATION_EVENTS));
      }
    }
    if (wants(only, FinancialPanelSection.COLLECTIONS)) {
      collections(access, scope, sink, completeness);
    }
    final List<FinancialPanelSourceData> sources = new ArrayList<>();
    final CrmTimelines timelines =
        originationReader.readCrmTimelines(officeHierarchy, reportScope.officeId());
    for (CrmTimeline timeline : timelines.timelines()) {
      if (crmAllowed(access, timeline)) {
        transitionReader.crmEvents(scope, timeline, sink);
      }
    }
    crmCompleteness(timelines, completeness, sources);
    sources.add(mifos());
    return new FinancialPanelReportData(
        now(),
        reportScope,
        "UTC",
        MAX_REPORT_TRANSITIONS,
        sink.size(),
        sink.sorted(),
        completeness.stream().allMatch(item -> COMPLETE.equals(item.status())),
        List.copyOf(completeness),
        List.copyOf(sources));
  }

  private FinancialPanelHistoryData loanHistory(
      final String taskKey,
      final Long loanId,
      final FinancialPanelAccess access,
      final String officeHierarchy,
      final CrmTimelines knownTimelines) {
    if (!access.loans()) {
      throw new NoAuthorizationException("User has no authority to read loans");
    }
    final List<VisibleLoan> loans =
        jdbcTemplate.query(
            "SELECT l.id, l.client_id, l.account_no, c.display_name"
                + " FROM m_loan l JOIN m_client c ON c.id = l.client_id"
                + " JOIN m_office o ON o.id = c.office_id"
                + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
                + " WHERE l.id = :loanId AND (o.hierarchy LIKE :officeHierarchy"
                + " OR transfer_o.hierarchy LIKE :officeHierarchy)",
            Map.of("loanId", loanId, "officeHierarchy", officeHierarchy),
            (rs, rowNumber) ->
                new VisibleLoan(
                    rs.getLong("id"),
                    FinancialPanelJdbc.nullableLong(rs, "client_id"),
                    rs.getString("account_no"),
                    rs.getString("display_name")));
    if (loans.isEmpty()) {
      // Office scoping makes an invisible loan indistinguishable from an absent one.
      throw new FinancialPanelTaskNotFoundException(taskKey);
    }
    final VisibleLoan loan = loans.getFirst();
    final Scope scope =
        new Scope(officeHierarchy, null, null, null, loan.id(), null, loan.clientId(), null);
    final Bounded sink =
        new Bounded(MAX_HISTORY_TRANSITIONS, transition -> allowed(access, transition));
    final List<FinancialPanelCompletenessData> completeness = new ArrayList<>();
    if (access.prospects() && loan.clientId() != null) {
      transitionReader.registrationEvents(scope, sink);
      completeness.add(registrationCompleteness());
    } else if (!access.prospects()) {
      completeness.add(notAuthorized(FinancialPanelTransitionReader.PROSPECT_EVENTS));
    }
    transitionReader.originationEvents(scope, sink);
    completeness.add(originationCompleteness());
    transitionReader.lifecycle(scope, sink);
    completeness.add(lifecycleCompleteness());
    collections(access, scope, sink, completeness);

    final CrmTimelines timelines =
        knownTimelines == null
            ? originationReader.readCrmTimelines(officeHierarchy, null)
            : knownTimelines;
    String applicationId = null;
    for (CrmTimeline timeline : timelines.timelines()) {
      if (loan.id().equals(timeline.loanId())) {
        applicationId = timeline.applicationId();
        transitionReader.crmEvents(scope, timeline, sink);
      }
    }
    final List<FinancialPanelSourceData> sources = new ArrayList<>();
    crmCompleteness(timelines, completeness, sources);
    sources.add(mifos());
    return history(
        taskKey,
        applicationId,
        new References(null, null, loan.clientId(), loan.id(), loan.accountNo()),
        loan.clientName(),
        sink,
        completeness,
        sources);
  }

  private FinancialPanelHistoryData registrationHistory(
      final TaskKey key, final FinancialPanelAccess access, final String officeHierarchy) {
    if (!access.prospects()) {
      throw new NoAuthorizationException("User has no authority to read prospects");
    }
    final List<VisibleRegistration> registrations =
        jdbcTemplate.query(
            "SELECT p.id, p.external_ref, p.client_id, p.display_name"
                + " FROM m_prospect_registration p JOIN m_office o ON o.id = p.office_id"
                + " WHERE p.id = :id AND o.hierarchy LIKE :officeHierarchy",
            Map.of("id", key.id(), "officeHierarchy", officeHierarchy),
            (rs, rowNumber) ->
                new VisibleRegistration(
                    new References(
                        rs.getLong("id"),
                        rs.getString("external_ref"),
                        FinancialPanelJdbc.nullableLong(rs, "client_id"),
                        null,
                        null),
                    rs.getString("display_name")));
    if (registrations.isEmpty()) {
      throw new FinancialPanelTaskNotFoundException(key.value());
    }
    final Scope scope = new Scope(officeHierarchy, null, null, null, null, key.id(), null, null);
    final Bounded sink =
        new Bounded(MAX_HISTORY_TRANSITIONS, transition -> allowed(access, transition));
    transitionReader.registrationEvents(scope, sink);
    return history(
        key.value(),
        null,
        registrations.getFirst().references(),
        registrations.getFirst().displayName(),
        sink,
        List.of(registrationCompleteness()),
        List.of(mifos()));
  }

  private FinancialPanelHistoryData crmHistory(
      final TaskKey key, final FinancialPanelAccess access, final String officeHierarchy) {
    requireAny(access);
    final CrmTimelines timelines = originationReader.readCrmTimelines(officeHierarchy, null);
    final CrmTimeline timeline =
        timelines.timelines().stream()
            .filter(item -> key.applicationId().equals(item.applicationId()))
            .findFirst()
            .orElse(null);
    if (timeline == null) {
      if (!available(timelines.creditSync()) || !available(timelines.prospectSync())) {
        throw new PlatformServiceUnavailableException(
            "error.msg.financial.panel.crm.unavailable",
            "The Twenty CRM projection is unavailable or older than one minute, so the"
                + " Opportunity cannot be verified.",
            key.applicationId());
      }
      throw new FinancialPanelTaskNotFoundException(key.value());
    }
    if (!crmAllowed(access, timeline)) {
      throw new NoAuthorizationException(
          "User has no authority to read this Opportunity's section of the financial panel");
    }
    if (timeline.loanId() != null) {
      // Fineract is authoritative once the loan exists; never key a loan by the Application ID.
      return loanHistory(
          FinancialPanelTaskAssembler.LOAN_KEY + timeline.loanId(),
          timeline.loanId(),
          access,
          officeHierarchy,
          timelines);
    }
    final Scope scope =
        new Scope(officeHierarchy, null, null, null, null, null, timeline.clientId(), null);
    final Bounded sink =
        new Bounded(MAX_HISTORY_TRANSITIONS, transition -> allowed(access, transition));
    final List<FinancialPanelCompletenessData> completeness = new ArrayList<>();
    if (access.prospects() && timeline.clientId() != null) {
      transitionReader.registrationEvents(scope, sink);
      completeness.add(registrationCompleteness());
    }
    transitionReader.crmEvents(scope, timeline, sink);
    final List<FinancialPanelSourceData> sources = new ArrayList<>();
    crmCompleteness(timelines, completeness, sources);
    sources.add(mifos());
    return history(
        key.value(),
        timeline.applicationId(),
        new References(null, null, timeline.clientId(), null, null),
        timeline.customerName(),
        sink,
        completeness,
        sources);
  }

  private static FinancialPanelHistoryData history(
      final String taskKey,
      final String applicationId,
      final References references,
      final String customerName,
      final Bounded sink,
      final List<FinancialPanelCompletenessData> completeness,
      final List<FinancialPanelSourceData> sources) {
    return new FinancialPanelHistoryData(
        taskKey,
        applicationId,
        references,
        customerName,
        sink.sorted(),
        completeness.stream().allMatch(item -> COMPLETE.equals(item.status())),
        List.copyOf(completeness),
        List.copyOf(sources));
  }

  private void collections(
      final FinancialPanelAccess access,
      final Scope scope,
      final Bounded sink,
      final List<FinancialPanelCompletenessData> completeness) {
    if (!access.section(FinancialPanelSection.COLLECTIONS)) {
      completeness.add(notAuthorized(FinancialPanelTransitionReader.AUDIT_LOG));
      return;
    }
    transitionReader.collectionActions(scope, sink);
    completeness.add(
        new FinancialPanelCompletenessData(
            FinancialPanelTransitionReader.AUDIT_LOG,
            COMPLETE,
            "Processed collection commands of the Mifos X audit log. Commands record actions,"
                + " not status changes, so their previous and new status are not applicable."));
    transitionReader.delinquency(scope, sink);
    completeness.add(
        new FinancialPanelCompletenessData(
            FinancialPanelTransitionReader.DELINQUENCY_HISTORY,
            PARTIAL,
            "Fineract records delinquency classification changes by date, not time."));
  }

  private static void crmCompleteness(
      final CrmTimelines timelines,
      final List<FinancialPanelCompletenessData> completeness,
      final List<FinancialPanelSourceData> sources) {
    crmCompleteness("CREDIT_PIPELINE", timelines.creditSync(), completeness, sources);
    crmCompleteness(
        "DEPOSIT_INVESTMENT_PROSPECTS", timelines.prospectSync(), completeness, sources);
  }

  private static void crmCompleteness(
      final String scope,
      final CreditOriginationSyncData sync,
      final List<FinancialPanelCompletenessData> completeness,
      final List<FinancialPanelSourceData> sources) {
    sources.add(FinancialPanelPopulationReader.crm(scope, sync));
    final String source = FinancialPanelLabels.CRM + ":" + scope;
    if (!available(sync)) {
      completeness.add(
          new FinancialPanelCompletenessData(
              source,
              UNAVAILABLE,
              "The Twenty CRM projection is "
                  + sync.status()
                  + "; its timeline transitions are not included."));
      return;
    }
    completeness.add(
        new FinancialPanelCompletenessData(
            source,
            PARTIAL,
            "The verified CRM projection exposes each stage's entry, completion and latest action"
                + " and the recorded human decisions, not every intermediate transition; previous"
                + " statuses are not recorded."
                + (sync.staleCount() > 0
                    ? " " + sync.staleCount() + " snapshot(s) older than one minute were left out."
                    : "")));
  }

  private static FinancialPanelCompletenessData registrationCompleteness() {
    return new FinancialPanelCompletenessData(
        FinancialPanelTransitionReader.PROSPECT_EVENTS,
        COMPLETE,
        "Every recorded prospect stage event with its stored previous status.");
  }

  private static FinancialPanelCompletenessData originationCompleteness() {
    return new FinancialPanelCompletenessData(
        FinancialPanelTransitionReader.ORIGINATION_EVENTS,
        COMPLETE,
        "Every published origination stage and score-component event; the previous status is"
            + " the preceding recorded event of the same stage.");
  }

  private static FinancialPanelCompletenessData lifecycleCompleteness() {
    return new FinancialPanelCompletenessData(
        FinancialPanelTransitionReader.LOAN_LIFECYCLE,
        PARTIAL,
        "Fineract keeps the current submission, approval, rejection, withdrawal and disbursement"
            + " dates (approval and later without a time); undone approvals or disbursements are"
            + " not kept on the loan.");
  }

  private static FinancialPanelCompletenessData notAuthorized(final String source) {
    return new FinancialPanelCompletenessData(
        source, NOT_AUTHORIZED, "The user may not read this source; its transitions are omitted.");
  }

  /** A transition is visible when the user may read its section. */
  private static boolean allowed(
      final FinancialPanelAccess access, final FinancialPanelTransitionData transition) {
    return access.section(section(transition));
  }

  private static FinancialPanelSection section(final FinancialPanelTransitionData transition) {
    return FinancialPanelSection.valueOf(transition.section());
  }

  /** Credit Opportunities need READ_LOAN; deposit and investment prospects READ_PROSPECT. */
  private static boolean crmAllowed(final FinancialPanelAccess access, final CrmTimeline timeline) {
    return FinancialPanelTaskAssembler.CREDIT.equals(timeline.productKind())
        ? access.loans()
        : access.prospects();
  }

  private static boolean wants(
      final FinancialPanelSection only, final FinancialPanelSection section) {
    return only == null || only == section;
  }

  private static boolean available(final CreditOriginationSyncData sync) {
    return sync != null && "AVAILABLE".equals(sync.status());
  }

  private static void requireAny(final FinancialPanelAccess access) {
    if (!access.any()) {
      throw new NoAuthorizationException(
          "User has no authority to read any section of the financial panel");
    }
  }

  private static FinancialPanelSourceData mifos() {
    return new FinancialPanelSourceData(
        FinancialPanelLabels.MIFOS_X,
        FinancialPanelLabels.MIFOS_X,
        FinancialPanelTaskAssembler.LIVE,
        null,
        null,
        null);
  }

  private static String hierarchy(final AppUser user) {
    return user.getOffice().getHierarchy() + "%";
  }

  private static OffsetDateTime now() {
    return OffsetDateTime.now(ZoneOffset.UTC);
  }

  /**
   * A branch outside the user's office hierarchy is refused, whether or not it exists, so the
   * response never reveals another hierarchy's offices.
   */
  private void authorizeOffice(final Long officeId, final String officeHierarchy) {
    if (officeId == null) {
      return;
    }
    final Integer visible =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_office o WHERE o.id = :id"
                + " AND o.hierarchy LIKE :officeHierarchy",
            Map.of("id", officeId, "officeHierarchy", officeHierarchy),
            Integer.class);
    if (visible == null || visible == 0) {
      throw new NoAuthorizationException(
          "The branch filter is outside the user's office hierarchy.");
    }
  }

  private void authorizeStaff(final Long staffId, final String officeHierarchy) {
    if (staffId == null) {
      return;
    }
    final Integer visible =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_staff s JOIN m_office o ON o.id = s.office_id"
                + " WHERE s.id = :id AND o.hierarchy LIKE :officeHierarchy",
            Map.of("id", staffId, "officeHierarchy", officeHierarchy),
            Integer.class);
    if (visible == null || visible == 0) {
      throw new NoAuthorizationException(
          "The responsible staff filter is outside the user's office hierarchy.");
    }
  }

  private record VisibleLoan(Long id, Long clientId, String accountNo, String clientName) {}

  private record VisibleRegistration(References references, String displayName) {}
}
