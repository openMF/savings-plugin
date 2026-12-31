/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData.PreviousLoan;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Entry;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.C0441;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CertificationSummary;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditEvent;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.creditapplication.service.CreditOriginationFileAssembler.CompletedBoard;
import org.apache.fineract.creditapplication.service.CreditOriginationFileAssembler.LoanReference;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFile;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFileSources;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ComplianceRecord;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Every credit file the user may see, whatever its age (WEB-1841): applications in origination, won
 * Opportunities, granted credits, settled ones under retention and anything under a legal hold. An
 * application that ended without a credit is left out unless it is under one.
 *
 * <p>Loans are read in batches by primary key, and the evidence of the individual board only for
 * those that a verified Opportunity describes, so each file has the same result as on its board
 * without one query or CRM call per file.
 */
final class CreditRegulatoryFilePopulation {

  static final String LOAN_KEY = "LOAN-";
  static final String CRM_KEY = "CRM-";

  private static final int BATCH = 500;

  /** The application submitted last describes the file; equal times keep the last observed. */
  private static final Comparator<CrmProjection> CURRENT =
      Comparator.comparing(
              (CrmProjection crm) -> crm.snapshot().application().submittedAt(),
              Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
          .thenComparing(crm -> crm.snapshot().observedAt())
          .thenComparing(crm -> crm.snapshot().applicationId());

  private final NamedParameterJdbcTemplate jdbc;
  private final CreditOriginationCrmProjectionService crmProjections;
  private final CreditOriginationPopulation names;

  CreditRegulatoryFilePopulation(
      final NamedParameterJdbcTemplate jdbc,
      final CreditOriginationCrmProjectionService crmProjections) {
    this.jdbc = jdbc;
    this.crmProjections = crmProjections;
    this.names = new CreditOriginationPopulation(jdbc, crmProjections);
  }

  CreditFileSources stream(
      final String officeHierarchy,
      final Long officeId,
      final LocalDate businessDate,
      final Consumer<CreditFile> sink) {
    final Pipeline pipeline = crmProjections.pipeline();
    final Pipeline history = crmProjections.creditFiles();
    final List<CrmProjection> projections = Pipeline.merge(pipeline, history);
    final Map<Long, List<CrmProjection>> byLoan = byLoan(projections);
    final Map<Long, LoanReference> previousLoans = names.previousLoans(projections);
    final Set<Long> stale = new HashSet<>(pipeline.staleLoanIds());
    stale.addAll(history.staleLoanIds());
    final boolean available = available(pipeline) && available(history);
    final Function<Long, String> unmatched =
        loanId ->
            stale.contains(loanId)
                ? CreditOriginationCrmProjectionService.STALE
                : available
                    ? CreditOriginationCrmProjectionService.MISSING
                    : CreditOriginationCrmProjectionService.UNAVAILABLE;
    final Consumer<CreditFile> kept =
        file -> {
          if (file.data().creditStatus() != CreditStatus.NOT_GRANTED
              || Boolean.TRUE.equals(file.data().retention().legalHold())) {
            sink.accept(file);
          }
        };

    final Map<String, Object> parameters = new HashMap<>();
    parameters.put("officeHierarchy", officeHierarchy);
    parameters.put("batch", BATCH);
    String condition = " AND l.id > :after";
    if (officeId != null) {
      condition += " AND c.office_id = :officeId";
      parameters.put("officeId", officeId);
    }
    long after = 0;
    List<LoanRow> rows;
    do {
      parameters.put("after", after);
      rows = loans(condition, parameters);
      project(rows, byLoan, previousLoans, unmatched, businessDate, kept);
      after = rows.isEmpty() ? after : rows.getLast().loan().loanId();
    } while (rows.size() == BATCH);

    projectProspects(
        new Pipeline(pipeline.sync(), projections).prospects(),
        previousLoans,
        officeHierarchy,
        officeId,
        businessDate,
        kept);
    return new CreditFileSources(pipeline.sync(), history.sync());
  }

  /** The file of one loan, or null when it does not exist or the user may not see it. */
  CreditFile ofLoan(final String officeHierarchy, final Long loanId, final LocalDate businessDate) {
    final List<LoanRow> rows =
        loans(
            " AND l.id = :loanId",
            Map.of("officeHierarchy", officeHierarchy, "loanId", loanId, "batch", 1));
    if (rows.isEmpty()) {
      return null;
    }
    final Lookup lookup = crmProjections.forLoan(rows.getFirst().loan().clientId(), loanId);
    final List<CrmProjection> projections =
        lookup.projection() == null ? List.of() : List.of(lookup.projection());
    return single(
        sink ->
            project(
                rows,
                byLoan(projections),
                names.previousLoans(projections),
                ignored -> lookup.sync().status(),
                businessDate,
                sink));
  }

  /** The file of a verified Opportunity without a loan, or null when the user may not see it. */
  CreditFile ofProspect(
      final String officeHierarchy, final CrmProjection crm, final LocalDate businessDate) {
    return single(
        sink ->
            projectProspects(
                List.of(crm),
                names.previousLoans(List.of(crm)),
                officeHierarchy,
                null,
                businessDate,
                sink));
  }

  private static CreditFile single(final Consumer<Consumer<CreditFile>> read) {
    final List<CreditFile> files = new ArrayList<>(1);
    read.accept(files::add);
    return files.isEmpty() ? null : files.getFirst();
  }

  private static boolean available(final Pipeline pipeline) {
    return CreditOriginationCrmProjectionService.AVAILABLE.equals(pipeline.sync().status());
  }

  private static Map<Long, List<CrmProjection>> byLoan(final Collection<CrmProjection> all) {
    final Map<Long, List<CrmProjection>> loans = new HashMap<>();
    for (CrmProjection crm : all) {
      if (crm.snapshot().linkedLoanId() != null) {
        loans.computeIfAbsent(crm.snapshot().linkedLoanId(), id -> new ArrayList<>()).add(crm);
      }
    }
    return loans;
  }

  private List<LoanRow> loans(final String condition, final Map<String, Object> parameters) {
    return jdbc.query(
        "SELECT "
            + CreditOriginationStageDerivation.LOAN_COLUMNS
            + ", c.display_name AS client_name, l.account_no AS loan_account_no,"
            + " o.name AS office_name, product.name AS product_name"
            + CreditOriginationStageDerivation.LOAN_JOINS
            + " LEFT JOIN m_product_loan product ON product.id = l.product_id"
            + " WHERE "
            + CreditOriginationStageDerivation.OFFICE_SCOPE
            + condition
            + " ORDER BY l.id LIMIT :batch",
        parameters,
        (rs, rowNumber) ->
            new LoanRow(
                CreditOriginationStageDerivation.readLoan(rs),
                rs.getString("client_name"),
                rs.getString("loan_account_no"),
                rs.getString("office_name"),
                rs.getString("product_name")));
  }

  private void project(
      final List<LoanRow> rows,
      final Map<Long, List<CrmProjection>> byLoan,
      final Map<Long, LoanReference> previousLoans,
      final Function<Long, String> unmatched,
      final LocalDate businessDate,
      final Consumer<CreditFile> sink) {
    final Map<Long, List<CrmProjection>> verified = new HashMap<>();
    for (LoanRow row : rows) {
      // A write-back only correlates when it names this loan's own client.
      final List<CrmProjection> own =
          byLoan.getOrDefault(row.loan().loanId(), List.of()).stream()
              .filter(crm -> Objects.equals(crm.snapshot().linkedClientId(), row.loan().clientId()))
              .sorted(CURRENT.reversed())
              .toList();
      if (!own.isEmpty()) {
        verified.put(row.loan().loanId(), own);
      }
    }
    final BoardEvidence evidence =
        boardEvidence(rows.stream().filter(row -> verified.containsKey(row.loan().loanId())));
    for (LoanRow row : rows) {
      sink.accept(
          file(
              row,
              verified.getOrDefault(row.loan().loanId(), List.of()),
              evidence,
              previousLoans,
              unmatched,
              businessDate));
    }
  }

  private static CreditFile file(
      final LoanRow row,
      final List<CrmProjection> applications,
      final BoardEvidence evidence,
      final Map<Long, LoanReference> previousLoans,
      final Function<Long, String> unmatched,
      final LocalDate businessDate) {
    final LoanLifecycle loan = row.loan();
    final CrmProjection crm = applications.isEmpty() ? null : applications.getFirst();
    final ProspectRegistration prospect = evidence.prospects().get(loan.clientId());
    final EventHistory events = evidence.events().getOrDefault(loan.loanId(), new EventHistory());
    final LoanReference closedByTopUp = evidence.closedByTopUp().get(loan.loanId());
    final Function<CrmProjection, PreviousLoan> previous =
        application ->
            CreditOriginationFileAssembler.previousLoan(
                application,
                loan.clientId(),
                closedByTopUp == null ? null : closedByTopUp.loanId(),
                id ->
                    closedByTopUp != null && closedByTopUp.loanId().equals(id)
                        ? closedByTopUp
                        : previousLoans.get(id));
    final CreditOriginationBoardData board =
        CreditOriginationBoardAssembler.assemble(
            CreditOriginationStageDerivation.context(loan, prospect, row.clientName(), crm),
            CreditOriginationBoardAssembler.withCrmStages(
                CreditOriginationStageDerivation.derive(
                    loan, prospect, evidence.compliance().get(loan.clientId()), events, null),
                crm),
            events,
            crm,
            null,
            businessDate);
    final CompletedBoard completed =
        CreditOriginationFileAssembler.complete(
            board,
            crm,
            loan,
            row.accountNo(),
            previous.apply(crm),
            row.officeName(),
            row.productName(),
            businessDate);
    final List<CreditEvent> creditEvents = new ArrayList<>();
    creditEvents.add(event(completed.board(), loan, businessDate));
    applications.stream()
        .skip(1)
        .map(application -> event(application, loan, previous.apply(application), businessDate))
        // Two applications of the same loan and day are one credit event.
        .filter(
            event ->
                creditEvents.stream()
                    .noneMatch(other -> Objects.equals(other.occurredOn(), event.occurredOn())))
        .forEach(creditEvents::add);
    return new CreditFile(
        data(
            LOAN_KEY + loan.loanId(),
            completed,
            crm,
            loan,
            row.accountNo(),
            creditStatus(loan, crm),
            crm == null
                ? unmatched.apply(loan.loanId())
                : CreditOriginationCrmProjectionService.AVAILABLE),
        List.copyOf(creditEvents));
  }

  private void projectProspects(
      final Collection<CrmProjection> prospects,
      final Map<Long, LoanReference> previousLoans,
      final String officeHierarchy,
      final Long officeId,
      final LocalDate businessDate,
      final Consumer<CreditFile> sink) {
    final Map<CrmProjection, Scope> authorized =
        CreditOriginationProspectAccess.authorize(jdbc, prospects, officeHierarchy);
    if (officeId != null) {
      authorized.values().removeIf(scope -> !officeId.equals(scope.officeId()));
    }
    final Set<Long> officeIds = new TreeSet<>();
    final Set<Long> productIds = new TreeSet<>();
    authorized.forEach(
        (crm, scope) -> {
          officeIds.add(scope.officeId());
          if (crm.snapshot().productId() != null) {
            productIds.add(crm.snapshot().productId());
          }
        });
    final Map<Long, String> offices = names.names("SELECT id, name FROM m_office", officeIds);
    final Map<Long, String> products =
        names.names("SELECT id, name FROM m_product_loan", productIds);
    authorized.forEach(
        (crm, scope) -> {
          final Snapshot snapshot = crm.snapshot();
          final CreditOriginationBoardData board =
              CreditOriginationBoardAssembler.assemble(
                  CreditOriginationStageDerivation.prospectContext(
                      crm, scope.officeId(), scope.legalForm()),
                  CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
                  new EventHistory(),
                  crm,
                  null,
                  businessDate);
          final CompletedBoard completed =
              CreditOriginationFileAssembler.complete(
                  board,
                  crm,
                  null,
                  null,
                  CreditOriginationFileAssembler.previousLoan(
                      crm, snapshot.linkedClientId(), null, previousLoans::get),
                  offices.get(scope.officeId()),
                  snapshot.productId() == null ? null : products.get(snapshot.productId()),
                  businessDate);
          sink.accept(
              new CreditFile(
                  data(
                      CRM_KEY + snapshot.applicationId(),
                      completed,
                      crm,
                      null,
                      null,
                      creditStatus(null, crm),
                      CreditOriginationCrmProjectionService.AVAILABLE),
                  List.of(event(completed.board(), null, businessDate))));
        });
  }

  private static CreditRegulatoryFileData data(
      final String fileKey,
      final CompletedBoard completed,
      final CrmProjection crm,
      final LoanLifecycle loan,
      final String accountNo,
      final CreditStatus creditStatus,
      final String crmStatus) {
    final CreditOriginationBoardData board = completed.board();
    final Snapshot snapshot = crm == null ? null : crm.snapshot();
    return new CreditRegulatoryFileData(
        fileKey,
        board.applicationId(),
        board.application().type(),
        board.loanId(),
        board.clientId(),
        accountNo,
        board.customerName(),
        board.customerProfile(),
        board.application().maskedIdHash(),
        board.officeId(),
        board.application().officeName(),
        board.productId(),
        board.application().productName(),
        snapshot == null || snapshot.status() == null ? null : snapshot.status().name(),
        snapshot == null ? null : statusOn(snapshot),
        creditStatus,
        loan == null ? null : loan.status().name(),
        loan == null ? null : loan.disbursedOn(),
        board.fileIndexSummary(),
        certification(completed.fileIndex()),
        board.regulatory().retention(),
        null,
        crmStatus);
  }

  /** When the Opportunity entered, or completed, the stage that its status stands for. */
  private static OffsetDateTime statusOn(final Snapshot snapshot) {
    final PipelineStatus status = snapshot.status();
    final var stage =
        status == null || status.stage() == null ? null : snapshot.stages().get(status.stage());
    final Instant at =
        stage == null ? null : status.completesStage() ? stage.completedAt() : stage.enteredAt();
    return at == null ? null : at.atOffset(ZoneOffset.UTC);
  }

  /** Mifos X decides once the credit is granted; before that, only the CRM knows it was won. */
  static CreditStatus creditStatus(final LoanLifecycle loan, final CrmProjection crm) {
    final PipelineStatus opportunity = crm == null ? null : crm.snapshot().status();
    if (loan == null) {
      if (opportunity == PipelineStatus.LOST) {
        return CreditStatus.NOT_GRANTED;
      }
      return opportunity == PipelineStatus.WON ? CreditStatus.WON : CreditStatus.IN_ORIGINATION;
    }
    final LoanStatus status = loan.status();
    if (status.isClosedObligationsMet()) {
      return CreditStatus.SETTLED;
    }
    if (status.isClosedWrittenOff()) {
      return CreditStatus.WRITTEN_OFF;
    }
    if (status.isClosedWithOutsandingAmountMarkedForReschedule()) {
      return CreditStatus.RESCHEDULED;
    }
    if (status.isOverpaid()) {
      return CreditStatus.OVERPAID;
    }
    if (status.isRejected() || status.isWithdrawnByClient()) {
      return CreditStatus.NOT_GRANTED;
    }
    if (loan.disbursedOn() != null) {
      return CreditStatus.ACTIVE;
    }
    return opportunity == PipelineStatus.WON ? CreditStatus.WON : CreditStatus.IN_ORIGINATION;
  }

  static CertificationSummary certification(final CreditOriginationFileIndexData index) {
    if (index.entries() == null) {
      return new CertificationSummary(CertificationStatus.UNKNOWN, null, null, null, null);
    }
    final int certified = count(index.entries(), CertificationStatus.CERTIFIED);
    final int missing = count(index.entries(), CertificationStatus.MISSING);
    final int notApplicable = count(index.entries(), CertificationStatus.NOT_APPLICABLE);
    final int unknown = count(index.entries(), CertificationStatus.UNKNOWN);
    final CertificationStatus status;
    if (missing > 0) {
      status = CertificationStatus.MISSING;
    } else if (unknown > 0) {
      status = CertificationStatus.UNKNOWN;
    } else {
      status = certified > 0 ? CertificationStatus.CERTIFIED : CertificationStatus.NOT_APPLICABLE;
    }
    return new CertificationSummary(status, certified, missing, notApplicable, unknown);
  }

  private static int count(final List<Entry> entries, final CertificationStatus status) {
    return Math.toIntExact(
        entries.stream()
            .filter(entry -> entry.certification() != null)
            .filter(entry -> entry.certification().status() == status)
            .count());
  }

  private static CreditEvent event(
      final CreditOriginationBoardData board,
      final LoanLifecycle loan,
      final LocalDate businessDate) {
    return event(
        board.applicationId(),
        board.application().type(),
        board.regulatory().c0441(),
        loan,
        businessDate);
  }

  /** The credit event of an earlier application of the same loan. */
  private static CreditEvent event(
      final CrmProjection crm,
      final LoanLifecycle loan,
      final PreviousLoan previousLoan,
      final LocalDate businessDate) {
    final ApplicationEvidence evidence = crm.snapshot().application();
    final CreditApplicationType type = evidence.type();
    return event(
        crm.snapshot().applicationId(),
        type == null ? null : type.name(),
        CreditOriginationRegulatoryAssembler.c0441(
            CreditCustomerProfile.resolve(crm.snapshot().customerProfile(), loan.legalForm()),
            evidence.creditClass(),
            evidence.c0441(),
            loan,
            CreditOriginationStageCode.RECOVERY,
            CreditOriginationFileAssembler.restructuredInPlace(type, loan, previousLoan)),
        loan,
        businessDate);
  }

  /** An expected disbursement is not a credit yet, so it never counts in a quarter. */
  private static CreditEvent event(
      final String applicationId,
      final String type,
      final C0441 rule,
      final LoanLifecycle loan,
      final LocalDate businessDate) {
    final boolean occurred =
        loan != null
            && loan.disbursedOn() != null
            && rule.eventDate() != null
            && !rule.eventDate().isAfter(businessDate);
    return new CreditEvent(
        applicationId,
        type,
        occurred ? rule.eventDate() : null,
        rule.status(),
        rule.applicable(),
        rule.dataComplete(),
        rule.reason());
  }

  /** What the individual board reads for these loans, in one query per kind of record. */
  private BoardEvidence boardEvidence(final Stream<LoanRow> rows) {
    final Set<Long> loanIds = new TreeSet<>();
    final Set<Long> clientIds = new TreeSet<>();
    rows.forEach(
        row -> {
          loanIds.add(row.loan().loanId());
          clientIds.add(row.loan().clientId());
        });
    final BoardEvidence evidence =
        new BoardEvidence(new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>());
    if (loanIds.isEmpty()) {
      return evidence;
    }
    jdbc.query(
        "SELECT p.client_id, p.id AS prospect_id, p.registration_status AS prospect_status,"
            + " p.created_on_utc AS prospect_created_on,"
            + " p.last_modified_on_utc AS prospect_modified_on"
            + " FROM m_prospect_registration p WHERE p.client_id IN (:ids)"
            + " ORDER BY p.created_on_utc DESC, p.id DESC",
        Map.of("ids", clientIds),
        rs -> {
          evidence
              .prospects()
              .putIfAbsent(
                  rs.getLong("client_id"), CreditOriginationStageDerivation.readProspect(rs));
        });
    jdbc.query(
        "SELECT v.client_id, v.id AS kyc_id, v.kyc_status,"
            + " d.decision_status AS kyc_decision_status, v.kyc_timestamp,"
            + " v.last_modified_on_utc AS kyc_modified_on"
            + " FROM m_client_kyc_verification v"
            + " LEFT JOIN m_client_kyc_decision d ON d.kyc_verification_id = v.id"
            + " WHERE v.client_id IN (:ids) ORDER BY v.created_on_utc DESC, v.id DESC",
        Map.of("ids", clientIds),
        rs -> {
          evidence
              .compliance()
              .putIfAbsent(
                  rs.getLong("client_id"), CreditOriginationStageDerivation.readCompliance(rs));
        });
    jdbc.query(
        "SELECT t.loan_id, closed.id AS closed_loan_id, closed.client_id AS closed_client_id,"
            + " closed.account_no AS closed_account_no FROM m_loan_topup t"
            + " JOIN m_loan closed ON closed.id = t.closure_loan_id"
            + " WHERE t.loan_id IN (:ids) ORDER BY t.closure_loan_id DESC",
        Map.of("ids", loanIds),
        rs -> {
          evidence
              .closedByTopUp()
              .putIfAbsent(
                  rs.getLong("loan_id"),
                  new LoanReference(
                      rs.getLong("closed_loan_id"),
                      CreditOriginationStageDerivation.nullableLong(rs, "closed_client_id"),
                      rs.getString("closed_account_no")));
        });
    jdbc.query(
        "SELECT e.loan_id, "
            + CreditOriginationStageDerivation.EVENT_COLUMNS
            + " FROM m_credit_origination_stage_event e"
            + " JOIN m_loan l ON l.id = e.loan_id AND l.client_id = e.client_id"
            + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
            + " WHERE e.loan_id IN (:ids) ORDER BY e.loan_id, "
            + CreditOriginationStageDerivation.EVENT_ORDER,
        Map.of("ids", loanIds),
        rs -> {
          final EventRow event = CreditOriginationStageDerivation.readEvent(rs);
          evidence
              .events()
              .computeIfAbsent(rs.getLong("loan_id"), id -> new EventHistory())
              .accept(event);
        });
    return evidence;
  }

  private record LoanRow(
      LoanLifecycle loan,
      String clientName,
      String accountNo,
      String officeName,
      String productName) {}

  /** Prospects and compliance by client; closed loans and stage events by loan. */
  private record BoardEvidence(
      Map<Long, ProspectRegistration> prospects,
      Map<Long, ComplianceRecord> compliance,
      Map<Long, LoanReference> closedByTopUp,
      Map<Long, EventHistory> events) {}
}
