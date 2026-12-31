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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ApplicationSync;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ReportingPeriod;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData.PreviousLoan;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Entry;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Source;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.creditapplication.service.CreditOriginationFileAssembler.LoanReference;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ComplianceRecord;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The authorized population of credit applications in origination, shared by the WEB-1670
 * commercial portfolio and the WEB-1671 financial panel. One office-scoped query streams one row
 * per stage event of every Fineract application still in origination (and, when a reporting period
 * is given, those disbursed in it); each application is folded through the same derivation and
 * board assembly as the individual board. The Twenty CRM pipeline is read once: snapshots written
 * back with a loan enrich that loan, and CRM applications without a loan are authorized by office
 * in one batch. Names for those prospects are resolved in bounded batches, never per row.
 */
final class CreditOriginationPopulation {

  static final String LOAN_OFFICER_SOURCE = "m_loan.loan_officer_id";
  static final String CLIENT_STAFF_SOURCE = "m_client.staff_id";

  private static final int CHUNK = 500;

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
  private final CreditOriginationCrmProjectionService crmProjectionService;

  CreditOriginationPopulation(
      final NamedParameterJdbcTemplate jdbcTemplate,
      final CreditOriginationCrmProjectionService crmProjectionService) {
    this.jdbcTemplate = jdbcTemplate;
    this.crmProjectionService = crmProjectionService;
  }

  /**
   * Streams every authorized application, with the board it was projected from, to the sink and
   * returns the CRM pipeline that was read. Applications outside the portfolio (inactive, or
   * disbursed outside the period) are skipped. Without a period no disbursed application is read.
   */
  Pipeline stream(
      final Filters filters,
      final ReportingPeriod period,
      final LocalDate businessDate,
      final BiConsumer<CreditOriginationBoardData, Entry> sink) {
    final Pipeline pipeline = crmProjectionService.pipeline();
    final boolean crmAvailable =
        CreditOriginationCrmProjectionService.AVAILABLE.equals(pipeline.sync().status());

    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", filters.officeHierarchy());
    parameters.put("originationLoanStatuses", ORIGINATION_LOAN_STATUSES);
    final StringBuilder conditions = new StringBuilder();
    if (filters.officeId() != null) {
      conditions.append(" AND c.office_id = :officeId");
      parameters.put("officeId", filters.officeId());
    }
    if (filters.productId() != null) {
      conditions.append(" AND l.product_id = :productId");
      parameters.put("productId", filters.productId());
    }
    if (filters.executiveId() != null) {
      conditions.append(" AND COALESCE(l.loan_officer_id, c.staff_id) = :executiveId");
      parameters.put("executiveId", filters.executiveId());
    }
    if (period != null) {
      parameters.put("periodFrom", period.from());
      parameters.put("periodTo", period.to());
    }

    final BiConsumer<CreditOriginationBoardData, Entry> accepted =
        (board, entry) -> {
          if (entry != null) {
            sink.accept(board, entry);
          }
        };
    final Map<Long, LoanReference> previousLoans = previousLoans(pipeline.projections());
    final LoanFold fold =
        new LoanFold(
            accepted,
            pipeline.byLoan(),
            previousLoans,
            pipeline.staleLoanIds(),
            crmAvailable,
            period,
            businessDate);
    jdbcTemplate.query(sql(conditions.toString(), period != null), parameters, fold::accept);
    fold.finish();
    foldProspects(pipeline.prospects(), previousLoans, filters, period, businessDate, accepted);
    return pipeline;
  }

  /** CRM applications without a Fineract loan, authorized by office in one batch. */
  private void foldProspects(
      final Collection<CrmProjection> prospects,
      final Map<Long, LoanReference> previousLoans,
      final Filters filters,
      final ReportingPeriod period,
      final LocalDate businessDate,
      final BiConsumer<CreditOriginationBoardData, Entry> sink) {
    final Map<CrmProjection, Scope> authorized =
        CreditOriginationProspectAccess.authorize(
            jdbcTemplate, prospects, filters.officeHierarchy());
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
                  CreditOriginationFileAssembler.previousLoan(
                      crm, crm.snapshot().linkedClientId(), null, previousLoans::get),
                  offices.get(scope.officeId()),
                  crm.snapshot().productId() == null
                      ? null
                      : products.get(crm.snapshot().productId()),
                  crm.snapshot().linkedClientId() == null
                      ? null
                      : clientStaff.get(crm.snapshot().linkedClientId()),
                  crm,
                  available(crm));
          sink.accept(
              board,
              CreditCommercialPortfolioProjector.project(board, source, period, businessDate));
        });
  }

  /** The loans that the CRM names as previous credits, whichever client they belong to. */
  private Map<Long, LoanReference> previousLoans(final Collection<CrmProjection> projections) {
    final Set<Long> loanIds = new TreeSet<>();
    for (CrmProjection crm : projections) {
      final var previous = crm.snapshot().application().previousLoan();
      if (previous != null && previous.loanId() != null) {
        loanIds.add(previous.loanId());
      }
    }
    final Map<Long, LoanReference> loans = new HashMap<>();
    for (List<Long> chunk : chunks(loanIds)) {
      jdbcTemplate.query(
          "SELECT l.id, l.account_no, l.client_id FROM m_loan l WHERE l.id IN (:ids)",
          Map.of("ids", chunk),
          rs -> {
            loans.put(
                rs.getLong("id"),
                new LoanReference(
                    rs.getLong("id"),
                    CreditOriginationStageDerivation.nullableLong(rs, "client_id"),
                    rs.getString("account_no")));
          });
    }
    return loans;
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

  private static ApplicationSync available(final CrmProjection crm) {
    return new ApplicationSync(
        CreditOriginationCrmProjectionService.AVAILABLE,
        crm.snapshot().observedAt().atOffset(ZoneOffset.UTC));
  }

  private static String sql(final String conditions, final boolean includeDisbursed) {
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
        + (includeDisbursed
            ? " OR (l.disbursedon_date >= :periodFrom AND l.disbursedon_date <= :periodTo))"
            : ")")
        + " AND "
        + CreditOriginationStageDerivation.OFFICE_SCOPE
        + conditions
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
        + "), topup AS ("
        + " SELECT t.loan_id, MAX(t.closure_loan_id) AS closed_loan_id"
        + " FROM m_loan_topup t"
        + " WHERE t.loan_id IN (SELECT a.loan_id FROM app a WHERE a.is_topup = TRUE)"
        + " GROUP BY t.loan_id"
        + ")"
        + " SELECT app.*, pr.prospect_id, pr.prospect_status, pr.prospect_created_on,"
        + " pr.prospect_modified_on, k.kyc_id, k.kyc_status, k.kyc_decision_status,"
        + " k.kyc_timestamp, k.kyc_modified_on, closed.id AS closed_loan_id,"
        + " closed.client_id AS closed_loan_client_id,"
        + " closed.account_no AS closed_loan_account_no, "
        + CreditOriginationStageDerivation.EVENT_COLUMNS
        + " FROM app"
        + " LEFT JOIN prospect pr ON pr.client_id = app.client_id AND pr.rn = 1"
        + " LEFT JOIN kyc k ON k.client_id = app.client_id AND k.rn = 1"
        + " LEFT JOIN topup ON topup.loan_id = app.loan_id"
        + " LEFT JOIN m_loan closed ON closed.id = topup.closed_loan_id"
        + " LEFT JOIN m_credit_origination_stage_event e"
        + " ON e.loan_id = app.loan_id AND e.client_id = app.client_id"
        + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
        + " ORDER BY app.client_id, app.loan_id, "
        + CreditOriginationStageDerivation.EVENT_ORDER;
  }

  /**
   * officeHierarchy is the user's hierarchy prefix with its trailing '%'; the other filters are
   * already authorized by the caller and may be null.
   */
  record Filters(String officeHierarchy, Long officeId, Long productId, Long executiveId) {}

  /** Folds the ordered loan row stream into portfolio entries, one application at a time. */
  private static final class LoanFold {

    private final BiConsumer<CreditOriginationBoardData, Entry> sink;
    private final Map<Long, CrmProjection> crmByLoan;
    private final Map<Long, LoanReference> previousLoans;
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
    private LoanReference closedByTopUp;
    private EventHistory events;

    LoanFold(
        final BiConsumer<CreditOriginationBoardData, Entry> sink,
        final Map<Long, CrmProjection> crmByLoan,
        final Map<Long, LoanReference> previousLoans,
        final Set<Long> staleLoanIds,
        final boolean crmAvailable,
        final ReportingPeriod period,
        final LocalDate businessDate) {
      this.sink = sink;
      this.crmByLoan = crmByLoan;
      this.previousLoans = previousLoans;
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
        closedByTopUp = closedByTopUp(rs);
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

    private static LoanReference closedByTopUp(final ResultSet rs) throws SQLException {
      final Long closed = CreditOriginationStageDerivation.nullableLong(rs, "closed_loan_id");
      return closed == null
          ? null
          : new LoanReference(
              closed,
              CreditOriginationStageDerivation.nullableLong(rs, "closed_loan_client_id"),
              rs.getString("closed_loan_account_no"));
    }

    private PreviousLoan previousLoan(final CrmProjection crm) {
      return CreditOriginationFileAssembler.previousLoan(
          crm,
          loan.clientId(),
          closedByTopUp == null ? null : closedByTopUp.loanId(),
          loanId ->
              closedByTopUp != null && closedByTopUp.loanId().equals(loanId)
                  ? closedByTopUp
                  : previousLoans.get(loanId));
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
              loan,
              accountNo,
              previousLoan(crm),
              officeName,
              productName,
              executive,
              crm,
              sync(crm, loan.loanId()));
      sink.accept(
          board, CreditCommercialPortfolioProjector.project(board, source, period, businessDate));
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
