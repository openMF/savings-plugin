/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.localDate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData.PreviousLoan;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureau;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ComplianceRecord;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.Repayment;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileResource;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Builds a source-qualified projection without duplicating authoritative Fineract loan state. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditOriginationBoardReadPlatformServiceImpl
    implements CreditOriginationBoardReadPlatformService {

  private static final String LOAN_RESOURCE = "LOAN";
  private static final String FILE_RESOURCE = "CREDIT_APPLICATION_FILE";
  private static final int MAX_APPLICATION_ID_LENGTH = 100;

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;
  private final EnrollmentFileAccessLog fileAccessLog;

  @Override
  public CreditOriginationBoardData retrieve(final Long creditApplicationId) {
    return loan(authorizedUser(), creditApplicationId).board();
  }

  @Override
  public CreditOriginationBoardData retrieveProspect(final String applicationId) {
    return prospect(authorizedUser(), applicationId).board();
  }

  /** Not in the read-only transaction of this class: every query of a file is logged. */
  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CreditOriginationFileIndexData retrieveFileIndex(final Long creditApplicationId) {
    final AppUser user = authorizedUser();
    user.validateHasReadPermission(FILE_RESOURCE);
    return logged(user, loan(user, creditApplicationId));
  }

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CreditOriginationFileIndexData retrieveProspectFileIndex(final String applicationId) {
    final AppUser user = authorizedUser();
    user.validateHasReadPermission(FILE_RESOURCE);
    return logged(user, prospect(user, applicationId));
  }

  private CreditOriginationFileIndexData logged(final AppUser user, final Application application) {
    final CreditOriginationFileIndexData index = application.fileIndex();
    // Without a current Opportunity that publishes its file, nothing was consulted or is logged.
    if (index.entries() == null) {
      return index;
    }
    return index.withAccessLog(
        fileAccessLog.recordCreditApplication(
            user,
            index.applicationId(),
            application.board().clientId(),
            index.creditApplicationId(),
            FileResource.FILE_INDEX));
  }

  private AppUser authorizedUser() {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    return user;
  }

  private Application loan(final AppUser user, final Long creditApplicationId) {
    if (creditApplicationId == null || creditApplicationId <= 0) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.board.application.id.invalid",
          "creditApplicationId must be a positive number.");
    }

    final VisibleLoan visible =
        retrieveVisibleLoan(creditApplicationId, user.getOffice().getHierarchy() + "%");
    final LoanLifecycle loan = visible.loan();
    if (loan.clientId() == null) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.board.client.required",
          "The credit origination board is only available for client loan applications.");
    }

    final ProspectRegistration prospect = retrieveLatestProspect(loan.clientId());
    final EventHistory events = retrieveEventHistory(loan.loanId(), loan.clientId());
    final Lookup crm = crmProjectionService.forLoan(loan.clientId(), loan.loanId());
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final CreditOriginationBoardData board =
        CreditOriginationBoardAssembler.assemble(
            CreditOriginationStageDerivation.context(
                loan, prospect, visible.clientName(), crm.projection()),
            CreditOriginationBoardAssembler.withCrmStages(
                CreditOriginationStageDerivation.derive(
                    loan,
                    prospect,
                    retrieveLatestCompliance(loan.clientId()),
                    events,
                    retrieveLatestRepayment(loan.loanId())),
                crm.projection()),
            events,
            crm.projection(),
            crm.sync(),
            businessDate);
    return complete(
        board,
        crm.projection(),
        visible,
        previousLoan(loan, crm.projection()),
        new Names(visible.officeName(), visible.productName()),
        businessDate);
  }

  private Application prospect(final AppUser user, final String applicationId) {
    if (StringUtils.isBlank(applicationId) || applicationId.length() > MAX_APPLICATION_ID_LENGTH) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.board.application.reference.invalid",
          "applicationId must be a non-blank CRM Application ID of at most "
              + MAX_APPLICATION_ID_LENGTH
              + " characters.");
    }
    final Lookup lookup = crmProjectionService.forApplication(applicationId);
    final String status = lookup.sync().status();
    if (CreditOriginationCrmProjectionService.UNAVAILABLE.equals(status)
        || CreditOriginationCrmProjectionService.STALE.equals(status)) {
      throw new PlatformServiceUnavailableException(
          "error.msg.credit.origination.crm.unavailable",
          "The Twenty CRM origination projection is unavailable or older than one minute.",
          status);
    }
    final CrmProjection crm = lookup.projection();
    if (crm == null) {
      throw new CreditOriginationProspectNotFoundException(applicationId);
    }
    final Long loanId = crm.snapshot().linkedLoanId();
    if (loanId != null) {
      // Fineract is authoritative once the loan exists; never key a loan by the Application ID.
      return loan(user, loanId);
    }
    final Scope scope =
        CreditOriginationProspectAccess.authorize(
                jdbcTemplate, List.of(crm), user.getOffice().getHierarchy() + "%")
            .get(crm);
    if (scope == null) {
      throw new CreditOriginationProspectNotFoundException(applicationId);
    }
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final CreditOriginationBoardData board =
        CreditOriginationBoardAssembler.assemble(
            CreditOriginationStageDerivation.prospectContext(
                crm, scope.officeId(), scope.legalForm()),
            CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
            new EventHistory(),
            crm,
            lookup.sync(),
            businessDate);
    return complete(
        board,
        crm,
        null,
        previousLoan(null, crm),
        new Names(
            name("SELECT name FROM m_office WHERE id = :id", scope.officeId()),
            name("SELECT name FROM m_product_loan WHERE id = :id", crm.snapshot().productId())),
        businessDate);
  }

  /** Adds what only the individual board resolves, from the same Opportunity as the board. */
  private static Application complete(
      final CreditOriginationBoardData board,
      final CrmProjection crm,
      final VisibleLoan visible,
      final PreviousLoan previousLoan,
      final Names names,
      final LocalDate businessDate) {
    final CreditOriginationApplicationData application = board.application();
    final LoanLifecycle loan = visible == null ? null : visible.loan();
    final ApplicationEvidence evidence =
        crm == null ? ApplicationEvidence.UNKNOWN : crm.snapshot().application();
    final CreditCustomerProfile profile = CreditCustomerProfile.parse(board.customerProfile());
    final CreditOriginationStageCode stage = requiredStage(board, crm, loan);
    final CreditOriginationFileIndexData index =
        crm == null
            ? CreditOriginationFileIndexAssembler.unknown(
                board.loanId(), board.applicationId(), board.crmSync())
            : CreditOriginationFileIndexAssembler.assemble(
                crm.snapshot(),
                new CreditOriginationFileIndexAssembler.Context(
                    board.loanId(),
                    visible == null ? null : visible.accountNo(),
                    previousLoan == null ? null : previousLoan.accountNo(),
                    stage,
                    profile,
                    application.type() == null
                        ? null
                        : CreditApplicationType.valueOf(application.type()),
                    evidence.microcredit(),
                    bureauCurrent(board.regulatory().updatedBureau())),
                board.crmSync());
    return new Application(
        board.withFile(
            new CreditOriginationApplicationData(
                application.type(),
                application.typeSource(),
                application.submittedOn(),
                application.maskedIdHash(),
                names.office(),
                names.product(),
                previousLoan),
            new CreditOriginationRegulatoryData(
                board.regulatory().updatedBureau(),
                CreditOriginationRegulatoryAssembler.c0441(
                    profile, evidence.creditClass(), evidence.c0441(), loan, stage),
                CreditOriginationRegulatoryAssembler.microcredit(evidence.microcredit(), index),
                CreditOriginationRegulatoryAssembler.retention(
                    loan, evidence.retention(), businessDate)),
            CreditOriginationFileIndexAssembler.summary(index)),
        index);
  }

  private static boolean bureauCurrent(final UpdatedBureau rule) {
    return rule.status() == UpdatedBureauStatus.SATISFIED
        || rule.status() == UpdatedBureauStatus.NOT_APPLICABLE
        || CreditBureauFreshness.TYPE_UNKNOWN.equals(rule.reason());
  }

  /**
   * The stage whose documents are due: the current one, or disbursement for a loan already
   * disbursed even if an earlier stage was never recorded. Null for an application that ended.
   */
  private static CreditOriginationStageCode requiredStage(
      final CreditOriginationBoardData board, final CrmProjection crm, final LoanLifecycle loan) {
    if (board.currentStage() == null) {
      return CreditOriginationStageCode.RECOVERY;
    }
    final CreditOriginationStageCode current =
        CreditOriginationStageCode.valueOf(board.currentStage());
    if (loan != null
        && loan.disbursedOn() != null
        && current.compareTo(CreditOriginationStageCode.DISBURSEMENT) < 0) {
      return CreditOriginationStageCode.DISBURSEMENT;
    }
    final boolean ended =
        CreditOriginationBoardAssembler.INACTIVE_STATUSES.contains(
            board.stages().get(current.ordinal()).status());
    // Without a loan only the CRM status places the application, and it may be an unmapped one.
    final boolean unplaced =
        loan == null
            && (crm == null
                || crm.snapshot().status() == null
                || crm.snapshot().status() == PipelineStatus.UNKNOWN);
    return ended || unplaced ? null : current;
  }

  private VisibleLoan retrieveVisibleLoan(final Long loanId, final String officeHierarchy) {
    final List<VisibleLoan> loans =
        jdbcTemplate.query(
            "SELECT "
                + CreditOriginationStageDerivation.LOAN_COLUMNS
                + ", c.display_name AS client_name, l.account_no AS loan_account_no,"
                + " o.name AS office_name, product.name AS product_name"
                + CreditOriginationStageDerivation.LOAN_JOINS
                + " LEFT JOIN m_product_loan product ON product.id = l.product_id"
                + " WHERE l.id = :loanId AND "
                + CreditOriginationStageDerivation.OFFICE_SCOPE,
            Map.of("loanId", loanId, "officeHierarchy", officeHierarchy),
            (rs, rowNumber) ->
                new VisibleLoan(
                    CreditOriginationStageDerivation.readLoan(rs),
                    rs.getString("client_name"),
                    rs.getString("loan_account_no"),
                    rs.getString("office_name"),
                    rs.getString("product_name")));
    if (loans.isEmpty()) {
      // Office scoping intentionally makes an invisible application indistinguishable from absent.
      throw new LoanNotFoundException(loanId);
    }
    return loans.getFirst();
  }

  private ProspectRegistration retrieveLatestProspect(final Long clientId) {
    final List<ProspectRegistration> prospects =
        jdbcTemplate.query(
            "SELECT p.id AS prospect_id, p.registration_status AS prospect_status,"
                + " p.created_on_utc AS prospect_created_on,"
                + " p.last_modified_on_utc AS prospect_modified_on"
                + " FROM m_prospect_registration p WHERE p.client_id = :clientId"
                + " ORDER BY p.created_on_utc DESC, p.id DESC",
            Map.of("clientId", clientId),
            (rs, rowNumber) -> CreditOriginationStageDerivation.readProspect(rs));
    return prospects.isEmpty() ? null : prospects.getFirst();
  }

  private ComplianceRecord retrieveLatestCompliance(final Long clientId) {
    final List<ComplianceRecord> results =
        jdbcTemplate.query(
            "SELECT v.id AS kyc_id, v.kyc_status, d.decision_status AS kyc_decision_status,"
                + " v.kyc_timestamp, v.last_modified_on_utc AS kyc_modified_on"
                + " FROM m_client_kyc_verification v"
                + " LEFT JOIN m_client_kyc_decision d ON d.kyc_verification_id = v.id"
                + " WHERE v.client_id = :clientId"
                + " ORDER BY v.created_on_utc DESC, v.id DESC",
            Map.of("clientId", clientId),
            (rs, rowNumber) -> CreditOriginationStageDerivation.readCompliance(rs));
    return results.isEmpty() ? null : results.getFirst();
  }

  private EventHistory retrieveEventHistory(final Long loanId, final Long clientId) {
    final EventHistory history = new EventHistory();
    jdbcTemplate.query(
        "SELECT "
            + CreditOriginationStageDerivation.EVENT_COLUMNS
            + " FROM m_credit_origination_stage_event e"
            + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
            + " WHERE e.loan_id = :loanId AND e.client_id = :clientId"
            + " ORDER BY "
            + CreditOriginationStageDerivation.EVENT_ORDER,
        Map.of("loanId", loanId, "clientId", clientId),
        rs -> {
          final EventRow row = CreditOriginationStageDerivation.readEvent(rs);
          if (row != null) {
            history.accept(row);
          }
        });
    return history;
  }

  private Repayment retrieveLatestRepayment(final Long loanId) {
    final List<Repayment> repayments =
        jdbcTemplate.query(
            "SELECT t.id, t.transaction_date, t.amount"
                + " FROM m_loan_transaction t"
                + " WHERE t.loan_id = :loanId AND t.is_reversed = :reversed"
                + " AND t.transaction_type_enum IN (:types)"
                + " ORDER BY t.transaction_date DESC, t.id DESC",
            Map.of(
                "loanId",
                loanId,
                "reversed",
                false,
                "types",
                LoanTransactionType.getRepaymentLikeTransactionTypes().stream()
                    .map(LoanTransactionType::getValue)
                    .toList()),
            (rs, rowNumber) ->
                new Repayment(
                    rs.getLong("id"),
                    localDate(rs, "transaction_date"),
                    rs.getBigDecimal("amount")));
    return repayments.isEmpty() ? null : repayments.getFirst();
  }

  /**
   * The credit a renewal continues: the loan the CRM names, else the one a top-up closes. Its
   * Fineract ID is only given when that loan belongs to the same client.
   */
  private PreviousLoan previousLoan(final LoanLifecycle loan, final CrmProjection crm) {
    final var published = crm == null ? null : crm.snapshot().application().previousLoan();
    final Long clientId = loan != null ? loan.clientId() : crm.snapshot().linkedClientId();
    Long previousId = published == null ? null : published.loanId();
    if (previousId == null && loan != null && loan.topUp()) {
      previousId =
          jdbcTemplate
              .queryForList(
                  "SELECT t.closure_loan_id FROM m_loan_topup t WHERE t.loan_id = :loanId",
                  Map.of("loanId", loan.loanId()),
                  Long.class)
              .stream()
              .findFirst()
              .orElse(null);
    }
    final String reference =
        published == null
            ? null
            : CreditOriginationCrmProjectionService.text(published.reference());
    if (previousId != null && clientId != null) {
      final List<PreviousLoan> found =
          jdbcTemplate.query(
              "SELECT l.id, l.account_no FROM m_loan l"
                  + " WHERE l.id = :loanId AND l.client_id = :clientId",
              Map.of("loanId", previousId, "clientId", clientId),
              (rs, rowNumber) ->
                  new PreviousLoan(rs.getLong("id"), rs.getString("account_no"), reference));
      if (!found.isEmpty()) {
        return found.getFirst();
      }
    }
    return reference == null ? null : new PreviousLoan(null, null, reference);
  }

  private String name(final String sql, final Long id) {
    return id == null
        ? null
        : jdbcTemplate.queryForList(sql, Map.of("id", id), String.class).stream()
            .filter(Objects::nonNull)
            .findFirst()
            .orElse(null);
  }

  private record VisibleLoan(
      LoanLifecycle loan,
      String clientName,
      String accountNo,
      String officeName,
      String productName) {}

  private record Names(String office, String product) {}

  /** The board of one application and the file index its summary comes from. */
  private record Application(
      CreditOriginationBoardData board, CreditOriginationFileIndexData fileIndex) {}
}
