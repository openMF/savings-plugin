/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.localDate;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventHistory;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ComplianceRecord;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.Repayment;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Builds a source-qualified projection without duplicating authoritative Fineract loan state. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditOriginationBoardReadPlatformServiceImpl
    implements CreditOriginationBoardReadPlatformService {

  private static final String LOAN_RESOURCE = "LOAN";
  private static final int MAX_APPLICATION_ID_LENGTH = 100;

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditOriginationBoardData retrieve(final Long creditApplicationId) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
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
    return CreditOriginationBoardAssembler.assemble(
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
        DateUtils.getBusinessLocalDate());
  }

  @Override
  public CreditOriginationBoardData retrieveProspect(final String applicationId) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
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
      return retrieve(loanId);
    }
    final Scope scope =
        CreditOriginationProspectAccess.authorize(
                jdbcTemplate, List.of(crm), user.getOffice().getHierarchy() + "%")
            .get(crm);
    if (scope == null) {
      throw new CreditOriginationProspectNotFoundException(applicationId);
    }
    return CreditOriginationBoardAssembler.assemble(
        CreditOriginationStageDerivation.prospectContext(crm, scope.officeId(), scope.legalForm()),
        CreditOriginationBoardAssembler.withCrmStages(Map.of(), crm),
        new EventHistory(),
        crm,
        lookup.sync(),
        DateUtils.getBusinessLocalDate());
  }

  private VisibleLoan retrieveVisibleLoan(final Long loanId, final String officeHierarchy) {
    final List<VisibleLoan> loans =
        jdbcTemplate.query(
            "SELECT "
                + CreditOriginationStageDerivation.LOAN_COLUMNS
                + ", c.display_name AS client_name"
                + CreditOriginationStageDerivation.LOAN_JOINS
                + " WHERE l.id = :loanId AND "
                + CreditOriginationStageDerivation.OFFICE_SCOPE,
            Map.of("loanId", loanId, "officeHierarchy", officeHierarchy),
            (rs, rowNumber) ->
                new VisibleLoan(
                    CreditOriginationStageDerivation.readLoan(rs), rs.getString("client_name")));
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

  private record VisibleLoan(LoanLifecycle loan, String clientName) {}
}
