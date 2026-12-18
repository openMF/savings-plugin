/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ApplicationSync;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.AppliedFilters;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ReportingPeriod;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioAggregator.Criteria;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Source;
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
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Eight-stage commercial portfolio over the WEB-1669 origination projections. One office-scoped
 * query streams one row per stage event of every Fineract application still in origination or
 * disbursed in the reporting period; each application is folded through the same derivation and
 * board assembly as the individual board. The Twenty CRM pipeline is read once: snapshots written
 * back with a loan enrich that loan, and CRM applications without a loan are authorized by office
 * in one batch. Names for those prospects are resolved in bounded batches, never per row.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditCommercialPortfolioReadPlatformServiceImpl
    implements CreditCommercialPortfolioReadPlatformService {

  static final int DEFAULT_LIMIT = 50;
  static final int MAX_LIMIT = 200;
  static final int MAX_OFFSET = 10_000;
  static final int MAX_QUERY_LENGTH = 100;
  static final int MAX_PERIOD_DAYS = 366;
  static final String ORDER_BY_DAYS = "daysSinceLastAction";

  static final String LOAN_OFFICER_SOURCE = "m_loan.loan_officer_id";
  static final String CLIENT_STAFF_SOURCE = "m_client.staff_id";

  private static final String LOAN_RESOURCE = "LOAN";
  private static final int CHUNK = 500;
  private static final Set<String> AGING_VALUES =
      Set.of(
          CreditOriginationBoardAssembler.LIGHT_NONE,
          CreditOriginationBoardAssembler.LIGHT_YELLOW,
          CreditOriginationBoardAssembler.LIGHT_ORANGE,
          CreditOriginationBoardAssembler.LIGHT_RED,
          CreditOriginationBoardAssembler.AGING_UNKNOWN,
          CreditOriginationBoardAssembler.AGING_NOT_APPLICABLE);

  /** Fineract statuses of an undisbursed application that is still in origination. */
  private static final List<Integer> ORIGINATION_LOAN_STATUSES =
      Stream.of(
              LoanStatus.SUBMITTED_AND_PENDING_APPROVAL,
              LoanStatus.APPROVED,
              LoanStatus.ACTIVE,
              LoanStatus.TRANSFER_IN_PROGRESS,
              LoanStatus.TRANSFER_ON_HOLD)
          .map(LoanStatus::getValue)
          .toList();

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditCommercialPortfolioData retrieve(final CreditCommercialPortfolioRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final Validated validated = validate(request, businessDate);
    final Criteria criteria = validated.criteria();
    final String officeHierarchy = user.getOffice().getHierarchy() + "%";
    authorizeFilters(criteria, officeHierarchy);

    final Pipeline pipeline = crmProjectionService.pipeline();
    final boolean crmAvailable =
        CreditOriginationCrmProjectionService.AVAILABLE.equals(pipeline.sync().status());
    final Map<Long, CrmProjection> byLoan = new HashMap<>();
    final Map<String, CrmProjection> prospects = new LinkedHashMap<>();
    for (CrmProjection projection : pipeline.projections()) {
      final Long loanId = projection.snapshot().linkedLoanId();
      if (loanId == null) {
        prospects.merge(
            projection.snapshot().applicationId(),
            projection,
            CreditCommercialPortfolioReadPlatformServiceImpl::newer);
      } else {
        byLoan.merge(loanId, projection, CreditCommercialPortfolioReadPlatformServiceImpl::newer);
      }
    }

    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", officeHierarchy);
    parameters.put("originationLoanStatuses", ORIGINATION_LOAN_STATUSES);
    parameters.put("periodFrom", validated.period().from());
    parameters.put("periodTo", validated.period().to());
    final StringBuilder filters = new StringBuilder();
    if (criteria.officeId() != null) {
      filters.append(" AND c.office_id = :officeId");
      parameters.put("officeId", criteria.officeId());
    }
    if (criteria.productId() != null) {
      filters.append(" AND l.product_id = :productId");
      parameters.put("productId", criteria.productId());
    }
    if (criteria.executiveId() != null) {
      filters.append(" AND COALESCE(l.loan_officer_id, c.staff_id) = :executiveId");
      parameters.put("executiveId", criteria.executiveId());
    }

    final CreditCommercialPortfolioAggregator aggregator =
        new CreditCommercialPortfolioAggregator(criteria);
    final LoanFold fold =
        new LoanFold(
            aggregator,
            byLoan,
            pipeline.staleLoanIds(),
            crmAvailable,
            validated.period(),
            businessDate);
    jdbcTemplate.query(sql(filters.toString()), parameters, fold::accept);
    fold.finish();
    foldProspects(
        prospects.values(), officeHierarchy, aggregator, validated.period(), businessDate);

    return new CreditCommercialPortfolioData(
        businessDate,
        validated.period(),
        validated.filters(),
        CreditOriginationBoardAssembler.AGING_UNIT,
        CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS,
        aggregator.metrics(),
        aggregator.stages(),
        aggregator.page(),
        pipeline.sync());
  }

  /** CRM applications without a Fineract loan, authorized by office in one batch. */
  private void foldProspects(
      final Collection<CrmProjection> prospects,
      final String officeHierarchy,
      final CreditCommercialPortfolioAggregator aggregator,
      final ReportingPeriod period,
      final LocalDate businessDate) {
    final Map<CrmProjection, Scope> authorized =
        CreditOriginationProspectAccess.authorize(jdbcTemplate, prospects, officeHierarchy);
    if (authorized.isEmpty()) {
      return;
    }
    final Set<Long> officeIds = new TreeSet<>();
    final Set<Long> productIds = new TreeSet<>();
    final Set<Long> clientIds = new TreeSet<>();
    authorized.forEach(
        (crm, scope) -> {
          officeIds.add(scope.officeId());
          if (crm.snapshot().productId() != null) {
            productIds.add(crm.snapshot().productId());
          }
          if (crm.snapshot().linkedClientId() != null) {
            clientIds.add(crm.snapshot().linkedClientId());
          }
        });
    final Map<Long, String> offices = names("SELECT id, name FROM m_office", officeIds);
    final Map<Long, String> products = names("SELECT id, name FROM m_product_loan", productIds);
    final Map<Long, Executive> clientStaff = clientStaff(clientIds);
    authorized.forEach(
        (crm, scope) -> {
          final CreditOriginationBoardData board =
              CreditOriginationBoardAssembler.assemble(
                  CreditOriginationStageDerivation.prospectContext(
                      crm, scope.officeId(), scope.legalForm()),
                  CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
                  new EventHistory(),
                  crm,
                  null,
                  businessDate);
          final Source source =
              new Source(
                  null,
                  null,
                  offices.get(scope.officeId()),
                  crm.snapshot().productId() == null
                      ? null
                      : products.get(crm.snapshot().productId()),
                  crm.snapshot().linkedClientId() == null
                      ? null
                      : clientStaff.get(crm.snapshot().linkedClientId()),
                  crm,
                  available(crm));
          aggregator.accept(
              CreditCommercialPortfolioProjector.project(board, source, period, businessDate));
        });
  }

  private Map<Long, String> names(final String select, final Set<Long> ids) {
    final Map<Long, String> names = new HashMap<>();
    for (List<Long> chunk : chunks(ids)) {
      jdbcTemplate.query(
          select + " WHERE id IN (:ids)",
          Map.of("ids", chunk),
          rs -> {
            names.put(rs.getLong("id"), rs.getString("name"));
          });
    }
    return names;
  }

  private Map<Long, Executive> clientStaff(final Set<Long> clientIds) {
    final Map<Long, Executive> staff = new HashMap<>();
    for (List<Long> chunk : chunks(clientIds)) {
      jdbcTemplate.query(
          "SELECT c.id, c.staff_id, s.display_name FROM m_client c"
              + " JOIN m_staff s ON s.id = c.staff_id WHERE c.id IN (:ids)",
          Map.of("ids", chunk),
          rs -> {
            staff.put(
                rs.getLong("id"),
                new Executive(
                    rs.getLong("staff_id"), rs.getString("display_name"), CLIENT_STAFF_SOURCE));
          });
    }
    return staff;
  }

  private static List<List<Long>> chunks(final Set<Long> ids) {
    final List<Long> sorted = new ArrayList<>(ids);
    final List<List<Long>> chunks = new ArrayList<>();
    for (int start = 0; start < sorted.size(); start += CHUNK) {
      chunks.add(sorted.subList(start, Math.min(sorted.size(), start + CHUNK)));
    }
    return chunks;
  }

  /**
   * A branch or executive filter outside the user's office hierarchy is refused, whether or not it
   * exists, so the response never reveals another hierarchy's offices or staff.
   */
  private void authorizeFilters(final Criteria criteria, final String officeHierarchy) {
    if (criteria.officeId() != null) {
      final Integer visible =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM m_office o WHERE o.id = :id"
                  + " AND o.hierarchy LIKE :officeHierarchy",
              Map.of("id", criteria.officeId(), "officeHierarchy", officeHierarchy),
              Integer.class);
      if (visible == null || visible == 0) {
        throw new NoAuthorizationException(
            "The branch filter is outside the user's office hierarchy.");
      }
    }
    if (criteria.executiveId() != null) {
      final Integer visible =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM m_staff s JOIN m_office o ON o.id = s.office_id"
                  + " WHERE s.id = :id AND o.hierarchy LIKE :officeHierarchy",
              Map.of("id", criteria.executiveId(), "officeHierarchy", officeHierarchy),
              Integer.class);
      if (visible == null || visible == 0) {
        throw new NoAuthorizationException(
            "The executive filter is outside the user's office hierarchy.");
      }
    }
  }

  private static CrmProjection newer(final CrmProjection a, final CrmProjection b) {
    return b.snapshot().observedAt().isAfter(a.snapshot().observedAt()) ? b : a;
  }

  private static ApplicationSync available(final CrmProjection crm) {
    return new ApplicationSync(
        CreditOriginationCrmProjectionService.AVAILABLE,
        crm.snapshot().observedAt().atOffset(ZoneOffset.UTC));
  }

  private static String sql(final String filters) {
    return "WITH app AS ("
        + " SELECT "
        + CreditOriginationStageDerivation.LOAN_COLUMNS
        + ", c.display_name AS client_name, l.account_no AS loan_account_no,"
        + " o.name AS office_name, product.name AS product_name,"
        + " c.staff_id AS client_staff_id, client_staff.display_name AS client_staff_name"
        + CreditOriginationStageDerivation.LOAN_JOINS
        + " LEFT JOIN m_product_loan product ON product.id = l.product_id"
        + " LEFT JOIN m_staff client_staff ON client_staff.id = c.staff_id"
        + " WHERE ((l.loan_status_id IN (:originationLoanStatuses)"
        + " AND l.disbursedon_date IS NULL)"
        + " OR (l.disbursedon_date >= :periodFrom AND l.disbursedon_date <= :periodTo))"
        + " AND "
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

  static Validated validate(
      final CreditCommercialPortfolioRequest request, final LocalDate businessDate) {
    final CreditCommercialPortfolioRequest input =
        request == null ? new CreditCommercialPortfolioRequest() : request;
    final List<ApiParameterError> errors = new ArrayList<>();
    final String q = StringUtils.trimToNull(input.getQ());
    if (q != null && q.length() > MAX_QUERY_LENGTH) {
      addError(errors, "q", q, "Search must be at most " + MAX_QUERY_LENGTH + " characters.");
    }
    positive(errors, "officeId", input.getOfficeId());
    positive(errors, "executiveId", input.getExecutiveId());
    positive(errors, "productId", input.getProductId());
    CreditCustomerProfile profile = null;
    try {
      profile = CreditCustomerProfile.parse(input.getCustomerProfile());
    } catch (IllegalArgumentException e) {
      addError(
          errors,
          "customerProfile",
          input.getCustomerProfile(),
          "Customer profile must be NATURAL_PERSON, SOLE_PROPRIETORSHIP or LEGAL_ENTITY.");
    }
    CreditCommercialPortfolioStage stage = null;
    try {
      stage = CreditCommercialPortfolioStage.parse(input.getStage());
    } catch (IllegalArgumentException e) {
      addError(errors, "stage", input.getStage(), "Stage must be one of the eight stages.");
    }
    final String aging =
        input.getAging() == null || input.getAging().isBlank()
            ? null
            : input.getAging().trim().toUpperCase(Locale.ROOT);
    if (aging != null && !AGING_VALUES.contains(aging)) {
      addError(
          errors,
          "aging",
          input.getAging(),
          "Aging must be NONE, YELLOW, ORANGE, RED, UNKNOWN or NOT_APPLICABLE.");
    }
    final String orderBy = StringUtils.defaultIfBlank(input.getOrderBy(), ORDER_BY_DAYS).trim();
    if (!ORDER_BY_DAYS.equals(orderBy)) {
      addError(errors, "orderBy", orderBy, "Ordering is only supported by " + ORDER_BY_DAYS + ".");
    }
    final String sortOrder =
        StringUtils.defaultIfBlank(input.getSortOrder(), "DESC").trim().toUpperCase(Locale.ROOT);
    if (!"ASC".equals(sortOrder) && !"DESC".equals(sortOrder)) {
      addError(errors, "sortOrder", input.getSortOrder(), "Sort order must be ASC or DESC.");
    }
    final int offset = input.getOffset() == null ? 0 : input.getOffset();
    final int limit = input.getLimit() == null ? DEFAULT_LIMIT : input.getLimit();
    if (offset < 0 || offset > MAX_OFFSET) {
      addError(errors, "offset", offset, "Offset must be between 0 and " + MAX_OFFSET + ".");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      addError(errors, "limit", limit, "Limit must be between 1 and " + MAX_LIMIT + ".");
    }
    final LocalDate to = date(errors, "periodTo", input.getPeriodTo(), businessDate);
    final LocalDate from =
        date(
            errors,
            "periodFrom",
            input.getPeriodFrom(),
            (to == null ? businessDate : to).withDayOfMonth(1));
    if (from != null && to != null) {
      if (from.isAfter(to)) {
        addError(errors, "periodFrom", from, "periodFrom must not be after periodTo.");
      } else if (ChronoUnit.DAYS.between(from, to) >= MAX_PERIOD_DAYS) {
        addError(
            errors,
            "periodTo",
            to,
            "The reporting period must not exceed " + MAX_PERIOD_DAYS + " days.");
      }
    }
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
    return new Validated(
        new Criteria(
            q,
            input.getOfficeId(),
            input.getExecutiveId(),
            input.getProductId(),
            profile,
            stage,
            aging,
            "DESC".equals(sortOrder),
            offset,
            limit),
        new ReportingPeriod(from, to),
        new AppliedFilters(
            q,
            input.getOfficeId(),
            input.getExecutiveId(),
            input.getProductId(),
            profile == null ? null : profile.name(),
            stage == null ? null : stage.name(),
            aging,
            orderBy,
            sortOrder));
  }

  private static void positive(
      final List<ApiParameterError> errors, final String parameter, final Long value) {
    if (value != null && value <= 0) {
      addError(errors, parameter, value, "Identifier must be greater than zero.");
    }
  }

  private static LocalDate date(
      final List<ApiParameterError> errors,
      final String parameter,
      final String value,
      final LocalDate fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      addError(errors, parameter, value, "Dates must use yyyy-MM-dd.");
      return null;
    }
  }

  private static void addError(
      final List<ApiParameterError> errors,
      final String parameter,
      final Object value,
      final String message) {
    errors.add(
        ApiParameterError.parameterError(
            "validation.msg.creditCommercialPortfolio." + parameter + ".invalid",
            message,
            parameter,
            value));
  }

  record Validated(Criteria criteria, ReportingPeriod period, AppliedFilters filters) {}

  /** Folds the ordered loan row stream into portfolio entries, one application at a time. */
  private static final class LoanFold {

    private final CreditCommercialPortfolioAggregator aggregator;
    private final Map<Long, CrmProjection> crmByLoan;
    private final Set<Long> staleLoanIds;
    private final boolean crmAvailable;
    private final ReportingPeriod period;
    private final LocalDate businessDate;

    private LoanLifecycle loan;
    private ProspectRegistration prospect;
    private ComplianceRecord compliance;
    private String clientName;
    private String accountNo;
    private String officeName;
    private String productName;
    private Executive executive;
    private EventHistory events;

    LoanFold(
        final CreditCommercialPortfolioAggregator aggregator,
        final Map<Long, CrmProjection> crmByLoan,
        final Set<Long> staleLoanIds,
        final boolean crmAvailable,
        final ReportingPeriod period,
        final LocalDate businessDate) {
      this.aggregator = aggregator;
      this.crmByLoan = crmByLoan;
      this.staleLoanIds = staleLoanIds;
      this.crmAvailable = crmAvailable;
      this.period = period;
      this.businessDate = businessDate;
    }

    void accept(final ResultSet rs) throws SQLException {
      final long loanId = rs.getLong("loan_id");
      if (loan == null || loan.loanId() != loanId) {
        flush();
        loan = CreditOriginationStageDerivation.readLoan(rs);
        prospect = CreditOriginationStageDerivation.readProspect(rs);
        compliance = CreditOriginationStageDerivation.readCompliance(rs);
        clientName = rs.getString("client_name");
        accountNo = rs.getString("loan_account_no");
        officeName = rs.getString("office_name");
        productName = rs.getString("product_name");
        executive = executive(rs);
        events = new EventHistory();
      }
      final EventRow row = CreditOriginationStageDerivation.readEvent(rs);
      if (row != null) {
        events.accept(row);
      }
    }

    void finish() {
      flush();
    }

    private static Executive executive(final ResultSet rs) throws SQLException {
      final Long officer = CreditOriginationStageDerivation.nullableLong(rs, "loan_officer_id");
      if (officer != null) {
        return new Executive(officer, rs.getString("loan_officer_name"), LOAN_OFFICER_SOURCE);
      }
      final Long staff = CreditOriginationStageDerivation.nullableLong(rs, "client_staff_id");
      return staff == null
          ? null
          : new Executive(staff, rs.getString("client_staff_name"), CLIENT_STAFF_SOURCE);
    }

    private void flush() {
      if (loan == null) {
        return;
      }
      final CrmProjection candidate = crmByLoan.get(loan.loanId());
      // A write-back only correlates when it names this loan's own client.
      final CrmProjection crm =
          candidate != null
                  && Objects.equals(candidate.snapshot().linkedClientId(), loan.clientId())
              ? candidate
              : null;
      final CreditOriginationBoardData board =
          CreditOriginationBoardAssembler.assemble(
              CreditOriginationStageDerivation.context(loan, prospect, clientName, crm),
              CreditOriginationBoardAssembler.withCrmStages(
                  CreditOriginationStageDerivation.derive(loan, prospect, compliance, events, null),
                  crm),
              events,
              crm,
              null,
              businessDate);
      final Source source =
          new Source(
              loan.disbursedOn(),
              accountNo,
              officeName,
              productName,
              executive,
              crm,
              sync(crm, loan.loanId()));
      aggregator.accept(
          CreditCommercialPortfolioProjector.project(board, source, period, businessDate));
      loan = null;
    }

    private ApplicationSync sync(final CrmProjection crm, final Long loanId) {
      if (!crmAvailable) {
        return new ApplicationSync(CreditOriginationCrmProjectionService.UNAVAILABLE, null);
      }
      if (crm != null) {
        return available(crm);
      }
      return new ApplicationSync(
          staleLoanIds.contains(loanId)
              ? CreditOriginationCrmProjectionService.STALE
              : CreditOriginationCrmProjectionService.MISSING,
          null);
    }
  }
}
