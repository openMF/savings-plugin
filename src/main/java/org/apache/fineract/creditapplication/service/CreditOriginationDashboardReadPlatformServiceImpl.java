/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.AGING_STALLED;
import static org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.AGING_UNKNOWN;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationAgingData;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.InactivityRule;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.ScoreDistribution;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.StageDistribution;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.StalledApplication;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData.Summary;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.ApplicationContext;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ComplianceRecord;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Global origination dashboard. A single office-scoped query streams one row per stage event
 * (ordered by client, application, newest event first); each application is folded through the same
 * derivation and assembler as the individual board, so the two can never disagree. The Twenty CRM
 * pipeline is read once per request: snapshots written back with a Fineract loan enrich that loan,
 * and fresh credit prospects without a loan are authorized by office in one batch and folded the
 * same way. Metrics cover the whole authorized, filtered population; only per-customer flags and a
 * heap bounded by offset + limit are retained besides the CRM pipeline itself.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditOriginationDashboardReadPlatformServiceImpl
    implements CreditOriginationDashboardReadPlatformService {

  static final int DEFAULT_LIMIT = 50;
  static final int MAX_LIMIT = 200;
  static final int MAX_OFFSET = 10_000;

  private static final String LOAN_RESOURCE = "LOAN";
  private static final List<Integer> ACTIVE_LOAN_STATUSES =
      Stream.of(
              LoanStatus.SUBMITTED_AND_PENDING_APPROVAL,
              LoanStatus.APPROVED,
              LoanStatus.ACTIVE,
              LoanStatus.TRANSFER_IN_PROGRESS,
              LoanStatus.TRANSFER_ON_HOLD)
          .map(LoanStatus::getValue)
          .toList();

  /**
   * Longest inactivity first, then lowest Fineract application id, then CRM Application ID, so the
   * order is total and deterministic across Fineract applications and CRM-only prospects.
   */
  private static final Comparator<StalledApplication> STALLED_ORDER =
      Comparator.comparingLong(StalledApplication::daysSinceLastAction)
          .reversed()
          .thenComparing(
              StalledApplication::creditApplicationId,
              Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(
              StalledApplication::applicationId, Comparator.nullsLast(Comparator.naturalOrder()));

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditOriginationDashboardData retrieve(final CreditOriginationDashboardRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    final Criteria criteria = validate(request);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final String officeHierarchy = user.getOffice().getHierarchy() + "%";

    final Pipeline pipeline = crmProjectionService.pipeline();
    final Map<Long, CrmProjection> byLoan = new HashMap<>();
    final List<CrmProjection> prospects = new ArrayList<>();
    for (CrmProjection projection : pipeline.projections()) {
      final Long loanId = projection.snapshot().linkedLoanId();
      if (loanId == null) {
        prospects.add(projection);
      } else {
        byLoan.merge(loanId, projection, CreditOriginationDashboardReadPlatformServiceImpl::newer);
      }
    }

    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", officeHierarchy);
    parameters.put("activeLoanStatuses", ACTIVE_LOAN_STATUSES);
    final StringBuilder filters = new StringBuilder();
    if (criteria.officeId() != null) {
      filters.append(" AND c.office_id = :officeId");
      parameters.put("officeId", criteria.officeId());
    }
    if (criteria.productId() != null) {
      filters.append(" AND l.product_id = :productId");
      parameters.put("productId", criteria.productId());
    }

    final Aggregator aggregator =
        new Aggregator(businessDate, criteria, byLoan, criteria.offset() + criteria.limit());
    jdbcTemplate.query(sql(filters.toString()), parameters, aggregator::accept);
    aggregator.finishLoans();
    CreditOriginationProspectAccess.authorize(jdbcTemplate, prospects, officeHierarchy)
        .forEach(aggregator::acceptProspect);
    return aggregator.result(pipeline.sync());
  }

  private static CrmProjection newer(final CrmProjection a, final CrmProjection b) {
    return b.snapshot().observedAt().isAfter(a.snapshot().observedAt()) ? b : a;
  }

  private static String sql(final String filters) {
    return "WITH app AS ("
        + " SELECT "
        + CreditOriginationStageDerivation.LOAN_COLUMNS
        + ", c.display_name AS client_name"
        + CreditOriginationStageDerivation.LOAN_JOINS
        + " WHERE l.loan_status_id IN (:activeLoanStatuses) AND "
        + CreditOriginationStageDerivation.OFFICE_SCOPE
        + filters
        + "), prospect AS ("
        + " SELECT p.id AS prospect_id, p.client_id, p.registration_status AS prospect_status,"
        + " p.created_on_utc AS prospect_created_on,"
        + " p.last_modified_on_utc AS prospect_modified_on,"
        + " ROW_NUMBER() OVER (PARTITION BY p.client_id"
        + " ORDER BY p.created_on_utc DESC, p.id DESC) AS rn"
        + " FROM m_prospect_registration p"
        + " WHERE p.client_id IN (SELECT a.client_id FROM app a)"
        + "), kyc AS ("
        + " SELECT v.id AS kyc_id, v.client_id, v.kyc_status,"
        + " d.decision_status AS kyc_decision_status, v.kyc_timestamp,"
        + " v.last_modified_on_utc AS kyc_modified_on,"
        + " ROW_NUMBER() OVER (PARTITION BY v.client_id"
        + " ORDER BY v.created_on_utc DESC, v.id DESC) AS rn"
        + " FROM m_client_kyc_verification v"
        + " LEFT JOIN m_client_kyc_decision d ON d.kyc_verification_id = v.id"
        + " WHERE v.client_id IN (SELECT a.client_id FROM app a)"
        + ")"
        + " SELECT app.*, pr.prospect_id, pr.prospect_status, pr.prospect_created_on,"
        + " pr.prospect_modified_on, k.kyc_id, k.kyc_status, k.kyc_decision_status,"
        + " k.kyc_timestamp, k.kyc_modified_on, "
        + CreditOriginationStageDerivation.EVENT_COLUMNS
        + " FROM app"
        + " LEFT JOIN prospect pr ON pr.client_id = app.client_id AND pr.rn = 1"
        + " LEFT JOIN kyc k ON k.client_id = app.client_id AND k.rn = 1"
        + " LEFT JOIN m_credit_origination_stage_event e"
        + " ON e.loan_id = app.loan_id AND e.client_id = app.client_id"
        + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
        + " ORDER BY app.client_id, app.loan_id, "
        + CreditOriginationStageDerivation.EVENT_ORDER;
  }

  private static Criteria validate(final CreditOriginationDashboardRequest request) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final Long officeId = request == null ? null : request.getOfficeId();
    final Long productId = request == null ? null : request.getProductId();
    final String profileValue = request == null ? null : request.getCustomerProfile();
    final int offset = request == null || request.getOffset() == null ? 0 : request.getOffset();
    final int limit =
        request == null || request.getLimit() == null ? DEFAULT_LIMIT : request.getLimit();
    if (officeId != null && officeId <= 0) {
      addError(errors, "officeId", officeId, "Identifier must be greater than zero.");
    }
    if (productId != null && productId <= 0) {
      addError(errors, "productId", productId, "Identifier must be greater than zero.");
    }
    CreditCustomerProfile profile = null;
    try {
      profile = CreditCustomerProfile.parse(profileValue);
    } catch (IllegalArgumentException e) {
      addError(
          errors,
          "customerProfile",
          profileValue,
          "Customer profile must be NATURAL_PERSON, SOLE_PROPRIETORSHIP or LEGAL_ENTITY.");
    }
    if (offset < 0 || offset > MAX_OFFSET) {
      addError(errors, "offset", offset, "Offset must be between 0 and " + MAX_OFFSET + ".");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      addError(errors, "limit", limit, "Limit must be between 1 and " + MAX_LIMIT + ".");
    }
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
    return new Criteria(officeId, productId, profile, offset, limit);
  }

  private static void addError(
      final List<ApiParameterError> errors,
      final String parameter,
      final Object value,
      final String message) {
    errors.add(
        ApiParameterError.parameterError(
            "validation.msg.creditOriginationDashboard." + parameter + ".invalid",
            message,
            parameter,
            value));
  }

  private record Criteria(
      Long officeId, Long productId, CreditCustomerProfile profile, int offset, int limit) {}

  /** Per-customer flags: a customer counts once per stage and takes its worst inactivity. */
  private static final class CustomerFlags {
    private final Set<CreditOriginationStageCode> stages =
        EnumSet.noneOf(CreditOriginationStageCode.class);
    private final Set<CreditOriginationStageCode> stalledStages =
        EnumSet.noneOf(CreditOriginationStageCode.class);
    private boolean scoring;
    private boolean orange;
    private boolean red;
  }

  /** Folds the ordered row stream and the CRM prospects into dashboard counters. */
  private static final class Aggregator {

    private static final int STAGES = CreditOriginationStageCode.values().length;

    private final LocalDate businessDate;
    private final Criteria criteria;
    private final Map<Long, CrmProjection> crmByLoan;
    private final int retained;
    private final PriorityQueue<StalledApplication> stalled;
    private final Map<Object, CustomerFlags> customers = new HashMap<>();

    private final long[] stageApplications = new long[STAGES];
    private final long[] stageStalledApplications = new long[STAGES];
    private final long[] stageOrangeApplications = new long[STAGES];
    private final long[] stageRedApplications = new long[STAGES];
    private final long[] stageUnknownAging = new long[STAGES];
    private long activeApplications;
    private long stalledApplications;
    private long orangeApplications;
    private long redApplications;
    private long unknownAgingApplications;
    private long scoringApplications;
    private long preApproved;
    private long humanReview;
    private long rejected;
    private long notFinalized;
    private long measuredAging;
    private long withinInactivityThreshold;

    private LoanLifecycle loan;
    private ProspectRegistration prospect;
    private ComplianceRecord compliance;
    private String clientName;
    private EventHistory events;

    Aggregator(
        final LocalDate businessDate,
        final Criteria criteria,
        final Map<Long, CrmProjection> crmByLoan,
        final int retained) {
      this.businessDate = businessDate;
      this.criteria = criteria;
      this.crmByLoan = crmByLoan;
      this.retained = retained;
      // Head is the lowest-ranked retained entry, evicted first once the heap is full.
      this.stalled = new PriorityQueue<>(STALLED_ORDER.reversed());
    }

    void accept(final ResultSet rs) throws SQLException {
      final long loanId = rs.getLong("loan_id");
      if (loan == null || loan.loanId() != loanId) {
        flushApplication();
        loan = CreditOriginationStageDerivation.readLoan(rs);
        prospect = CreditOriginationStageDerivation.readProspect(rs);
        compliance = CreditOriginationStageDerivation.readCompliance(rs);
        clientName = rs.getString("client_name");
        events = new EventHistory();
      }
      final EventRow row = CreditOriginationStageDerivation.readEvent(rs);
      if (row != null) {
        events.accept(row);
      }
    }

    void finishLoans() {
      flushApplication();
    }

    /** A CRM prospect without a Fineract loan, already authorized by office. */
    void acceptProspect(final CrmProjection crm, final Scope scope) {
      if (criteria.officeId() != null && !criteria.officeId().equals(scope.officeId())) {
        return;
      }
      if (criteria.productId() != null
          && !criteria.productId().equals(crm.snapshot().productId())) {
        return;
      }
      final ApplicationContext application =
          CreditOriginationStageDerivation.prospectContext(
              crm, scope.officeId(), scope.legalForm());
      if (!matchesProfile(application)) {
        return;
      }
      final CreditOriginationBoardData board =
          CreditOriginationBoardAssembler.assemble(
              application,
              CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
              new EventHistory(),
              crm,
              null,
              businessDate);
      final Object key =
          crm.snapshot().linkedClientId() != null
              ? crm.snapshot().linkedClientId()
              : "idHash:" + crm.snapshot().idHash();
      classify(board, key, crm.snapshot().customerName());
    }

    CreditOriginationDashboardData result(final CreditOriginationSyncData sync) {
      long activeProspects = 0;
      long stalledProspects = 0;
      long orangeProspects = 0;
      long redProspects = 0;
      long scoringProspects = 0;
      final long[] stageProspects = new long[STAGES];
      final long[] stageStalledProspects = new long[STAGES];
      for (CustomerFlags flags : customers.values()) {
        activeProspects++;
        stalledProspects += flags.orange || flags.red ? 1 : 0;
        redProspects += flags.red ? 1 : 0;
        orangeProspects += flags.orange && !flags.red ? 1 : 0;
        scoringProspects += flags.scoring ? 1 : 0;
        flags.stages.forEach(code -> stageProspects[code.ordinal()]++);
        flags.stalledStages.forEach(code -> stageStalledProspects[code.ordinal()]++);
      }
      final List<StageDistribution> stages = new ArrayList<>(STAGES);
      for (CreditOriginationStageCode code : CreditOriginationStageCode.values()) {
        final int index = code.ordinal();
        stages.add(
            new StageDistribution(
                code.name(),
                code.getDisplayName(),
                index + 1,
                stageProspects[index],
                stageApplications[index],
                stageStalledProspects[index],
                stageStalledApplications[index],
                stageUnknownAging[index],
                code.isEventsOnly() ? "EVENTS_ONLY" : "DERIVED",
                stageOrangeApplications[index],
                stageRedApplications[index]));
      }
      final List<StalledApplication> ranked = new ArrayList<>(stalled);
      ranked.sort(STALLED_ORDER);
      final List<StalledApplication> page =
          criteria.offset() >= ranked.size()
              ? List.of()
              : List.copyOf(ranked.subList(criteria.offset(), ranked.size()));
      return new CreditOriginationDashboardData(
          businessDate,
          CreditOriginationBoardAssembler.STALLED_THRESHOLD_DAYS,
          CreditOriginationBoardAssembler.AGING_UNIT,
          criteria.officeId(),
          criteria.productId(),
          new Summary(
              activeProspects,
              activeApplications,
              stalledProspects,
              stalledApplications,
              unknownAgingApplications,
              scoringProspects,
              scoringApplications,
              null,
              "UNDEFINED",
              orangeProspects,
              redProspects,
              orangeApplications,
              redApplications,
              new ScoreDistribution(preApproved, humanReview, rejected, notFinalized),
              null,
              "UNDEFINED",
              new InactivityRule(
                  CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS,
                  withinInactivityThreshold,
                  measuredAging)),
          List.copyOf(stages),
          new Page<>(page, Math.toIntExact(redApplications)),
          CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS,
          criteria.profile() == null ? null : criteria.profile().name(),
          sync);
    }

    private void flushApplication() {
      if (loan == null) {
        return;
      }
      final CrmProjection candidate = crmByLoan.get(loan.loanId());
      final CrmProjection crm =
          candidate != null
                  && Objects.equals(candidate.snapshot().linkedClientId(), loan.clientId())
              ? candidate
              : null;
      final ApplicationContext application =
          CreditOriginationStageDerivation.context(loan, prospect, clientName, crm);
      if (matchesProfile(application)) {
        final CreditOriginationBoardData board =
            CreditOriginationBoardAssembler.assemble(
                application,
                CreditOriginationBoardAssembler.withCrmStages(
                    CreditOriginationStageDerivation.derive(
                        loan, prospect, compliance, events, null),
                    crm),
                events,
                crm,
                null,
                businessDate);
        classify(board, loan.clientId(), clientName);
      }
      loan = null;
    }

    private boolean matchesProfile(final ApplicationContext application) {
      return criteria.profile() == null || criteria.profile() == application.customerProfile();
    }

    private void classify(
        final CreditOriginationBoardData board, final Object customer, final String name) {
      if (board.currentStage() == null) {
        return;
      }
      final CreditOriginationStageCode current =
          CreditOriginationStageCode.valueOf(board.currentStage());
      final CreditOriginationStageData stage = board.stages().get(current.ordinal());
      if (CreditOriginationBoardAssembler.INACTIVE_STATUSES.contains(stage.status())) {
        return;
      }
      final int index = current.ordinal();
      final CreditOriginationAgingData aging = board.currentStageAging();
      final CustomerFlags flags =
          customers.computeIfAbsent(customer, ignored -> new CustomerFlags());
      activeApplications++;
      stageApplications[index]++;
      flags.stages.add(current);
      if (current == CreditOriginationStageCode.PARAMETRIC_SCORE) {
        scoringApplications++;
        flags.scoring = true;
      }
      final String outcome = board.parametricScore().outcome();
      if (outcome == null) {
        notFinalized++;
      } else {
        switch (CreditParametricScoreEvaluator.Outcome.valueOf(outcome)) {
          case PRE_APPROVED -> preApproved++;
          case HUMAN_REVIEW -> humanReview++;
          case REJECTED -> rejected++;
        }
      }
      if (AGING_UNKNOWN.equals(aging.status())) {
        unknownAgingApplications++;
        stageUnknownAging[index]++;
        return;
      }
      if (aging.daysSinceLastAction() != null
          && !CreditOriginationBoardAssembler.AGING_NOT_APPLICABLE.equals(aging.status())) {
        measuredAging++;
        if (aging.daysSinceLastAction()
            <= CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS) {
          withinInactivityThreshold++;
        }
      }
      if (!AGING_STALLED.equals(aging.status())) {
        return;
      }
      stalledApplications++;
      stageStalledApplications[index]++;
      flags.stalledStages.add(current);
      if (!CreditOriginationBoardAssembler.LIGHT_RED.equals(aging.trafficLight())) {
        orangeApplications++;
        stageOrangeApplications[index]++;
        flags.orange = true;
        return;
      }
      redApplications++;
      stageRedApplications[index]++;
      flags.red = true;
      retain(
          new StalledApplication(
              board.prospectId(),
              board.creditApplicationId(),
              board.clientId(),
              name,
              current.name(),
              stage.status(),
              aging.enteredOn(),
              aging.daysInStage(),
              board.responsibleStaffId(),
              board.responsibleStaffName(),
              board.officeId(),
              board.productId(),
              board.applicationId(),
              board.customerProfile(),
              aging.lastActionOn(),
              aging.daysSinceLastAction(),
              aging.trafficLight(),
              board.responsibleParty(),
              outcome));
    }

    private void retain(final StalledApplication candidate) {
      stalled.offer(candidate);
      if (stalled.size() > retained) {
        stalled.poll();
      }
    }
  }
}
