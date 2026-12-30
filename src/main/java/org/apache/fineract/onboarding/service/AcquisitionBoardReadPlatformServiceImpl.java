/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.AcquisitionBoardData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.AccountData;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.AcquisitionStageDetailsData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileResource;
import org.apache.fineract.onboarding.service.AcquisitionBoardAssembler.StageEvidence;
import org.apache.fineract.onboarding.service.AcquisitionDashboardAssembler.Account;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transaction;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transactions;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AcquisitionBoardReadPlatformServiceImpl
    implements AcquisitionBoardReadPlatformService {

  private static final String CLIENT_RESOURCE = "CLIENT";
  private static final String SAVINGS_ACCOUNT_RESOURCE = "savingsaccount";
  private static final String ENROLLMENT_STATUS_RESOURCE = "ENROLLMENT_STATUS";
  private static final String COMPLETED = "COMPLETED";

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final AcquisitionTransactionReader transactionReader;
  private final AcquisitionProjectionService projectionService;
  private final EnrollmentFileAccessLog fileAccessLog;

  @Override
  public AcquisitionBoardData retrieve(final Long clientId, final Long savingsAccountId) {
    final AccountLifecycle account =
        authorizedAccount(authorizedUser(), clientId, savingsAccountId);
    final Transactions transactions = transactionReader.read(savingsAccountId);
    return board(clientId, savingsAccountId, account, transactions)
        .withDashboard(
            AcquisitionDashboardAssembler.assemble(
                projectionService.retrieve(clientId, savingsAccountId),
                account.dashboardAccount(),
                transactions,
                DateUtils.getDateTimeZoneOfTenant(),
                Instant.now()));
  }

  /** Not in the read-only transaction of this class: every query of a file is logged. */
  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public AcquisitionFileIndexData retrieveFileIndex(
      final Long clientId, final Long savingsAccountId) {
    final AppUser user = authorizedUser();
    final AccountLifecycle account = authorizedAccount(user, clientId, savingsAccountId);
    final Snapshot snapshot = projectionService.retrieve(clientId, savingsAccountId).snapshot();
    // Without a current, correlated Opportunity there is no file to consult, so nothing is logged.
    if (snapshot == null) {
      return AcquisitionFileIndexAssembler.UNKNOWN;
    }
    return AcquisitionFileIndexAssembler.assemble(
            snapshot, account.dashboardAccount().data().legalForm())
        .withAccessLog(
            fileAccessLog.record(
                user,
                clientId,
                savingsAccountId,
                snapshot.applicationId(),
                FileResource.FILE_INDEX));
  }

  private AppUser authorizedUser() {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(CLIENT_RESOURCE);
    user.validateHasReadPermission(SAVINGS_ACCOUNT_RESOURCE);
    user.validateHasReadPermission(ENROLLMENT_STATUS_RESOURCE);
    return user;
  }

  private AccountLifecycle authorizedAccount(
      final AppUser user, final Long clientId, final Long savingsAccountId) {
    validateIdentifiers(clientId, savingsAccountId);
    final String officeHierarchy = user.getOffice().getHierarchy() + "%";
    validateVisibleClient(clientId, officeHierarchy);
    final AccountLifecycle account = retrieveAccount(savingsAccountId, officeHierarchy);
    if (!clientId.equals(account.clientId())) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.acquisition.board.account.client.mismatch",
          "Savings account does not belong to the supplied client.");
    }
    return account;
  }

  /** The v1.2 board, unchanged for the clients that still read it. */
  private AcquisitionBoardData board(
      final Long clientId,
      final Long savingsAccountId,
      final AccountLifecycle account,
      final Transactions transactions) {
    final ProspectRegistration prospect = retrieveProspect(clientId);
    final Map<AcquisitionStageCode, StageEvidence> explicitEvents =
        retrieveExplicitEvents(prospect);
    final Map<AcquisitionStageCode, StageEvidence> stages =
        new EnumMap<>(AcquisitionStageCode.class);
    stages.put(
        AcquisitionStageCode.ONBOARDING,
        onboardingEvidence(prospect, explicitEvents.get(AcquisitionStageCode.ONBOARDING)));
    final StageEvidence compliance = explicitEvents.get(AcquisitionStageCode.COMPLIANCE);
    stages.put(
        AcquisitionStageCode.COMPLIANCE,
        compliance == null ? missingEvent(AcquisitionStageCode.COMPLIANCE, prospect) : compliance);
    stages.put(
        AcquisitionStageCode.APPROVAL,
        approvalEvidence(explicitEvents.get(AcquisitionStageCode.APPROVAL), account));
    stages.put(AcquisitionStageCode.ACTIVATION, activationEvidence(account));
    stages.put(
        AcquisitionStageCode.DEPOSIT,
        transactionStage(transactions.firstDeposit(), "DEPOSIT", account.currencyCode()));
    stages.put(
        AcquisitionStageCode.WITHDRAWAL,
        transactionStage(transactions.firstWithdrawal(), "WITHDRAWAL", account.currencyCode()));

    return AcquisitionBoardAssembler.assemble(
        clientId, savingsAccountId, prospect == null ? null : prospect.id(), stages);
  }

  private void validateIdentifiers(final Long clientId, final Long savingsAccountId) {
    if (clientId == null || clientId <= 0) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.acquisition.board.client.id.invalid", "clientId must be a positive number.");
    }
    if (savingsAccountId == null || savingsAccountId <= 0) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.acquisition.board.account.id.invalid",
          "savingsAccountId must be a positive number.");
    }
  }

  private void validateVisibleClient(final Long clientId, final String officeHierarchy) {
    final Long count =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_client c"
                + " JOIN m_office o ON o.id = c.office_id"
                + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
                + " WHERE c.id = :clientId"
                + " AND (o.hierarchy LIKE :officeHierarchy"
                + " OR transfer_o.hierarchy LIKE :officeHierarchy)",
            Map.of("clientId", clientId, "officeHierarchy", officeHierarchy),
            Long.class);
    if (count == null || count == 0) {
      throw new ClientNotFoundException(clientId);
    }
  }

  private AccountLifecycle retrieveAccount(
      final Long savingsAccountId, final String officeHierarchy) {
    final List<AccountLifecycle> accounts =
        jdbcTemplate.query(
            "SELECT sa.id, sa.client_id, sa.status_enum, sa.currency_code,"
                + " sa.approvedon_date, sa.approvedon_userid, approved.username approved_by,"
                + " sa.activatedon_date, sa.activatedon_userid, activated.username activated_by,"
                + " sa.account_no, sa.deposit_type_enum, sa.account_balance_derived,"
                + " sa.on_hold_funds_derived, sa.total_savings_amount_on_hold,"
                + " c.legal_form_enum, o.name branch, product.name product_name,"
                + " officer.display_name officer_name"
                + " FROM m_savings_account sa"
                + " LEFT JOIN m_savings_product product ON product.id = sa.product_id"
                + " LEFT JOIN m_staff officer ON officer.id = sa.field_officer_id"
                + " JOIN m_client c ON c.id = sa.client_id"
                + " JOIN m_office o ON o.id = c.office_id"
                + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
                + " LEFT JOIN m_appuser approved ON approved.id = sa.approvedon_userid"
                + " LEFT JOIN m_appuser activated ON activated.id = sa.activatedon_userid"
                + " WHERE sa.id = :accountId"
                + " AND (o.hierarchy LIKE :officeHierarchy"
                + " OR transfer_o.hierarchy LIKE :officeHierarchy)",
            Map.of("accountId", savingsAccountId, "officeHierarchy", officeHierarchy),
            (rs, rowNumber) ->
                new AccountLifecycle(
                    rs.getLong("client_id"),
                    SavingsAccountStatusType.fromInt(rs.getInt("status_enum")),
                    rs.getString("currency_code"),
                    localDate(rs, "approvedon_date"),
                    nullableLong(rs, "approvedon_userid"),
                    rs.getString("approved_by"),
                    localDate(rs, "activatedon_date"),
                    nullableLong(rs, "activatedon_userid"),
                    rs.getString("activated_by"),
                    accountData(rs)));
    if (accounts.isEmpty()) {
      throw new SavingsAccountNotFoundException(savingsAccountId);
    }
    return accounts.get(0);
  }

  private static AccountData accountData(final ResultSet rs) throws SQLException {
    final LocalDate activatedOn = localDate(rs, "activatedon_date");
    final BigDecimal balance = rs.getBigDecimal("account_balance_derived");
    // The available balance as the savings account of Mifos X itself calculates it.
    final BigDecimal available =
        balance == null
            ? null
            : balance
                .subtract(onHold(rs, "on_hold_funds_derived"))
                .subtract(onHold(rs, "total_savings_amount_on_hold"));
    return new AccountData(
        rs.getString("account_no"),
        rs.getString("product_name"),
        Account.depositType(rs.getInt("deposit_type_enum")),
        SavingsAccountStatusType.fromInt(rs.getInt("status_enum")).name(),
        activatedOn == null ? null : activatedOn.toString(),
        rs.getString("activated_by"),
        rs.getString("branch"),
        rs.getString("officer_name"),
        Account.legalForm(rs.getInt("legal_form_enum")),
        rs.getString("currency_code"),
        balance == null ? null : balance.toPlainString(),
        available == null ? null : available.toPlainString());
  }

  private static BigDecimal onHold(final ResultSet rs, final String column) throws SQLException {
    final BigDecimal value = rs.getBigDecimal(column);
    return value == null ? BigDecimal.ZERO : value;
  }

  /**
   * Never chooses between several registrations of the client: they may belong to other accounts.
   */
  private ProspectRegistration retrieveProspect(final Long clientId) {
    final List<ProspectRegistration> prospects =
        jdbcTemplate.query(
            "SELECT p.id, p.registration_status FROM m_prospect_registration p"
                + " WHERE p.client_id = :clientId ORDER BY p.created_on_utc DESC, p.id DESC",
            Map.of("clientId", clientId),
            (rs, rowNumber) ->
                new ProspectRegistration(rs.getLong("id"), rs.getString("registration_status")));
    if (prospects.size() > 1) {
      return ProspectRegistration.AMBIGUOUS;
    }
    return prospects.isEmpty() ? null : prospects.get(0);
  }

  private StageEvidence onboardingEvidence(
      final ProspectRegistration prospect, final StageEvidence explicitEvent) {
    if (explicitEvent != null) {
      return explicitEvent;
    }
    if (prospect == null || prospect == ProspectRegistration.AMBIGUOUS) {
      return missingEvent(AcquisitionStageCode.ONBOARDING, prospect);
    }
    final boolean completed = COMPLETED.equalsIgnoreCase(prospect.status());
    return new StageEvidence(
        completed,
        null,
        prospect.status(),
        new AcquisitionStageDetailsData(
            "m_prospect_registration.registration_status",
            prospect.status(),
            null,
            null,
            String.valueOf(prospect.id()),
            null,
            null,
            null,
            null,
            null));
  }

  private StageEvidence approvalEvidence(
      final StageEvidence explicitEvent, final AccountLifecycle account) {
    if (explicitEvent != null) {
      return explicitEvent;
    }
    final String accountStatus = account.status().name();
    final boolean completed = account.approvedOn() != null || isAtLeastApproved(account.status());
    final String sourceStatus =
        account.status().isRejected()
            ? "REJECTED"
            : account.status().isApplicationWithdrawnByApplicant() ? "WITHDRAWN" : accountStatus;
    return new StageEvidence(
        completed,
        completed && account.approvedOn() != null ? account.approvedOn().toString() : null,
        sourceStatus,
        new AcquisitionStageDetailsData(
            "m_savings_account.status_enum,m_savings_account.approvedon_date",
            sourceStatus,
            account.approvedById(),
            account.approvedBy(),
            null,
            null,
            null,
            null,
            account.currencyCode(),
            accountStatus));
  }

  private StageEvidence activationEvidence(final AccountLifecycle account) {
    final String accountStatus = account.status().name();
    final boolean completed = account.activatedOn() != null || isAtLeastActivated(account.status());
    final String sourceStatus = completed ? accountStatus : "PENDING";
    return new StageEvidence(
        completed,
        completed && account.activatedOn() != null ? account.activatedOn().toString() : null,
        sourceStatus,
        new AcquisitionStageDetailsData(
            "m_savings_account.status_enum,m_savings_account.activatedon_date",
            sourceStatus,
            account.activatedById(),
            account.activatedBy(),
            null,
            null,
            null,
            null,
            account.currencyCode(),
            accountStatus));
  }

  private Map<AcquisitionStageCode, StageEvidence> retrieveExplicitEvents(
      final ProspectRegistration prospect) {
    if (prospect == null || prospect == ProspectRegistration.AMBIGUOUS) {
      return Map.of();
    }
    final List<ProspectStageEvent> events =
        jdbcTemplate.query(
            "SELECT e.stage_code, e.new_status, e.occurred_on_utc, e.actor_id,"
                + " actor.username actor_name,"
                + " e.source, e.source_reference, e.reason"
                + " FROM m_prospect_stage_event e"
                + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
                + " WHERE e.case_id = :caseId"
                + " AND e.stage_code IN"
                + " ('ONBOARDING', 'COMMERCIAL_REGISTRATION', 'COMPLIANCE', 'APPROVAL')"
                + " ORDER BY e.sequence_no DESC, e.recorded_on_utc DESC, e.id DESC",
            Map.of("caseId", prospect.id()),
            (rs, rowNumber) ->
                new ProspectStageEvent(
                    rs.getString("stage_code"),
                    rs.getString("new_status"),
                    utcDateTime(rs, "occurred_on_utc"),
                    nullableLong(rs, "actor_id"),
                    rs.getString("actor_name"),
                    rs.getString("source"),
                    rs.getString("source_reference"),
                    rs.getString("reason")));
    final Map<AcquisitionStageCode, StageEvidence> evidence =
        new EnumMap<>(AcquisitionStageCode.class);
    for (ProspectStageEvent event : events) {
      final AcquisitionStageCode stage = canonicalStage(event.stageCode());
      final boolean completed = COMPLETED.equalsIgnoreCase(event.status());
      evidence.putIfAbsent(
          stage,
          new StageEvidence(
              completed,
              completed ? event.occurredOn() : null,
              event.status(),
              new AcquisitionStageDetailsData(
                  "m_prospect_stage_event:" + event.source(),
                  event.status(),
                  event.actorId(),
                  event.actorName(),
                  event.sourceReference(),
                  event.reason(),
                  null,
                  null,
                  null,
                  null)));
    }
    return evidence;
  }

  static AcquisitionStageCode canonicalStage(final String sourceStageCode) {
    final String normalized = sourceStageCode.toUpperCase(Locale.ROOT);
    return "COMMERCIAL_REGISTRATION".equals(normalized)
        ? AcquisitionStageCode.ONBOARDING
        : AcquisitionStageCode.valueOf(normalized);
  }

  private StageEvidence transactionStage(
      final Transaction transaction, final String transactionType, final String currencyCode) {
    if (transaction == null) {
      return missingTransaction(transactionType);
    }
    return new StageEvidence(
        true,
        transaction.date().toString(),
        "POSTED",
        new AcquisitionStageDetailsData(
            "m_savings_account_transaction",
            "POSTED",
            null,
            null,
            String.valueOf(transaction.id()),
            null,
            transaction.id(),
            transaction.amount(),
            currencyCode,
            null));
  }

  private StageEvidence missingEvent(
      final AcquisitionStageCode stage, final ProspectRegistration prospect) {
    final String sourceStatus =
        prospect == ProspectRegistration.AMBIGUOUS ? prospect.status() : "NOT_RECORDED";
    return new StageEvidence(
        false,
        null,
        sourceStatus,
        new AcquisitionStageDetailsData(
            "m_prospect_stage_event",
            sourceStatus,
            null,
            null,
            stage.name(),
            null,
            null,
            null,
            null,
            null));
  }

  private StageEvidence missingTransaction(final String transactionType) {
    return new StageEvidence(
        false,
        null,
        "NOT_POSTED",
        new AcquisitionStageDetailsData(
            "m_savings_account_transaction",
            "NOT_POSTED",
            null,
            null,
            transactionType,
            null,
            null,
            null,
            null,
            null));
  }

  private static boolean isAtLeastApproved(final SavingsAccountStatusType status) {
    return status.isApproved() || isAtLeastActivated(status);
  }

  /** Not isClosed(), which is also true for the accounts rejected or withdrawn before approval. */
  static boolean isAtLeastActivated(final SavingsAccountStatusType status) {
    return status.isActive()
        || status.isTransferInProgress()
        || status.isTransferOnHold()
        || status == SavingsAccountStatusType.CLOSED
        || status.isPreMatureClosure()
        || status.isMatured();
  }

  private static Long nullableLong(final ResultSet rs, final String column) throws SQLException {
    final long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }

  private static LocalDate localDate(final ResultSet rs, final String column) throws SQLException {
    final Date date = rs.getDate(column);
    return date == null ? null : date.toLocalDate();
  }

  private static String utcDateTime(final ResultSet rs, final String column) throws SQLException {
    final LocalDateTime timestamp = rs.getObject(column, LocalDateTime.class);
    return timestamp == null ? null : timestamp.atOffset(ZoneOffset.UTC).toString();
  }

  private record AccountLifecycle(
      Long clientId,
      SavingsAccountStatusType status,
      String currencyCode,
      LocalDate approvedOn,
      Long approvedById,
      String approvedBy,
      LocalDate activatedOn,
      Long activatedById,
      String activatedBy,
      AccountData data) {

    Account dashboardAccount() {
      return new Account(data, status, activatedOn);
    }
  }

  private record ProspectRegistration(Long id, String status) {
    static final ProspectRegistration AMBIGUOUS = new ProspectRegistration(null, "AMBIGUOUS");
  }

  private record ProspectStageEvent(
      String stageCode,
      String status,
      String occurredOn,
      Long actorId,
      String actorName,
      String source,
      String sourceReference,
      String reason) {}
}
