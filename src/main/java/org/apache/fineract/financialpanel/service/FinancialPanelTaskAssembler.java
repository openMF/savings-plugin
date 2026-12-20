/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.CRM;
import static org.apache.fineract.financialpanel.service.FinancialPanelLabels.MIFOS_X;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.PendingItem;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmProspect;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.OriginationItem;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Aging;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Collection;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.LastAction;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.PendingTask;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Product;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.RecordReference;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.References;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Responsible;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Stage;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData.Sync;

/**
 * Pure mapping of each authoritative record to one panel task. Credit applications keep the
 * WEB-1669 stage, score and aging exactly as the origination board folded them; prospects and
 * collections are aged from their latest recorded action by {@link FinancialPanelAging}.
 */
final class FinancialPanelTaskAssembler {

  static final String LOAN_KEY = "LOAN-";
  static final String CRM_KEY = "CRM-";
  static final String REGISTRATION_KEY = "REGISTRATION-";
  static final String HISTORY_ROOT = "/v2/financial-panel/tasks/";
  static final String LIVE = "LIVE";
  static final String CREDIT = "CREDIT";

  private static final String REGISTRATION_SOURCE = "m_prospect_stage_event";
  private static final String ARREARS_SOURCE = "m_loan_arrears_aging";
  private static final String AUDIT_SOURCE = "m_portfolio_command_source";

  private FinancialPanelTaskAssembler() {}

  /** A credit application in origination, in PROSPECTS while at ONBOARDING or COMPLIANCE. */
  static FinancialPanelTaskData origination(final OriginationItem item) {
    final Application application = item.application();
    final FinancialPanelSection section =
        FinancialPanelSection.ofOriginationStage(application.currentStage());
    final String taskKey =
        application.references().loanId() != null
            ? LOAN_KEY + application.references().loanId()
            : CRM_KEY + application.applicationId();
    final String code =
        section == FinancialPanelSection.PROSPECTS
            ? FinancialPanelLabels.creditProspectCategory(
                application.crmStatus(), application.currentStage())
            : application.currentStage();
    final Stage stage =
        new Stage(
            code,
            application.currentStage(),
            application.stageStatus(),
            application.crmStatus(),
            FinancialPanelLabels.stageName(section, code));
    final String department =
        section == FinancialPanelSection.PROSPECTS
            ? FinancialPanelLabels.prospectDepartment(code)
            : application.responsibleDepartment();
    final List<PendingTask> requirements =
        application.pendingItems() == null
            ? List.of()
            : application.pendingItems().stream()
                .map(FinancialPanelTaskAssembler::pending)
                .toList();
    final PendingTask pending =
        new PendingTask(
            application.currentStage(),
            requirements.isEmpty()
                ? "Pending " + stage.displayName()
                : requirements.getFirst().description(),
            application.stageStatus(),
            application.crmStatus() == null ? MIFOS_X : CRM,
            requirements.isEmpty() ? null : requirements.getFirst().recordedOn());
    final var agingData = application.aging();
    final Aging aging =
        new Aging(
            agingData.daysSinceLastAction(),
            agingData.trafficLight(),
            FinancialPanelAging.BASIS,
            FinancialPanelAging.UNIT,
            FinancialPanelAging.UNKNOWN.equals(agingData.trafficLight())
                ? agingData.lastActionOn() == null
                    ? FinancialPanelAging.NO_RECORDED_ACTION
                    : FinancialPanelAging.FUTURE_ACTION
                : null);
    final var board = application.board();
    return new FinancialPanelTaskData(
        taskKey,
        section.name(),
        application.applicationId(),
        new References(
            application.references().prospectId(),
            null,
            application.references().clientId(),
            application.references().loanId(),
            application.references().loanAccountNo()),
        application.customerName(),
        new Product(application.productId(), application.productName(), CREDIT),
        stage,
        application.officeId(),
        application.officeName(),
        responsible(application, department),
        pending,
        requirements,
        lastAction(item.lastAction()),
        aging,
        application.score(),
        null,
        new RecordReference(board.type(), board.key(), board.path(), history(taskKey)),
        new Sync(
            CRM,
            application.crmSync() == null ? null : application.crmSync().status(),
            application.crmSync() == null ? null : application.crmSync().observedAt()));
  }

  /**
   * A deposit or investment Opportunity in registration or verification; null once WON or LOST. The
   * parametric score never applies to it.
   */
  static FinancialPanelTaskData crmProspect(
      final CrmProspect prospect, final LocalDate businessDate) {
    final String category = FinancialPanelLabels.crmCategory(prospect.crmStatus());
    if (category == null) {
      return null;
    }
    final String taskKey = CRM_KEY + prospect.applicationId();
    final LastAction lastAction = lastAction(prospect.lastAction());
    return new FinancialPanelTaskData(
        taskKey,
        FinancialPanelSection.PROSPECTS.name(),
        prospect.applicationId(),
        new References(null, null, prospect.clientId(), null, null),
        prospect.customerName(),
        new Product(prospect.productId(), prospect.productName(), prospect.productKind()),
        new Stage(
            category,
            prospect.crmStatus(),
            prospect.crmStatus(),
            prospect.crmStatus(),
            FinancialPanelLabels.stageName(FinancialPanelSection.PROSPECTS, category)),
        prospect.officeId(),
        prospect.officeName(),
        new Responsible(
            prospect.responsibleOfficer(),
            null,
            null,
            FinancialPanelLabels.prospectDepartment(category),
            prospect.responsibleOfficer() == null ? null : CRM),
        new PendingTask(
            prospect.crmStatus(),
            "Pending " + FinancialPanelLabels.stageName(FinancialPanelSection.PROSPECTS, category),
            prospect.crmStatus(),
            CRM,
            null),
        List.of(),
        lastAction,
        FinancialPanelAging.of(
            lastAction == null ? null : lastAction.occurredOn(),
            businessDate,
            FinancialPanelAging.NO_RECORDED_ACTION),
        null,
        null,
        new RecordReference("CRM_PROSPECT", prospect.applicationId(), null, history(taskKey)),
        new Sync(CRM, "AVAILABLE", prospect.observedAt()));
  }

  /** A pending Mifos prospect registration that no application already covers. */
  static FinancialPanelTaskData registration(
      final RegistrationRow row, final LocalDate businessDate) {
    final String category =
        FinancialPanelLabels.registrationCategory(row.currentStage(), row.currentStatus());
    final String taskKey = REGISTRATION_KEY + row.prospectId();
    final boolean stagePending =
        row.currentStage() != null
            && !"COMPLETED".equals(FinancialPanelLabels.normalize(row.currentStatus()));
    final PendingTask pending =
        stagePending
            ? new PendingTask(
                row.currentStage(),
                row.currentReason() != null
                    ? row.currentReason()
                    : FinancialPanelLabels.describe(
                        "PROSPECT_STAGE_EVENT",
                        row.currentStage(),
                        null,
                        row.currentStatus(),
                        null),
                row.currentStatus(),
                REGISTRATION_SOURCE,
                row.currentOccurredOn())
            : new PendingTask(
                row.registrationStatus(),
                "Registration " + row.registrationStatus(),
                row.registrationStatus(),
                "m_prospect_registration.registration_status",
                null);
    final LastAction lastAction =
        row.actionOn() == null
            ? null
            : new LastAction(
                "PROSPECT_STAGE_EVENT",
                FinancialPanelLabels.describe(
                    "PROSPECT_STAGE_EVENT",
                    row.actionStage(),
                    null,
                    row.actionStatus(),
                    row.actionReason()),
                row.actionOn(),
                FinancialPanelLabels.INSTANT,
                row.actionActor() == null ? row.actionSource() : row.actionActor(),
                FinancialPanelLabels.responsibleType(row.actionActor(), row.actionSource()),
                row.actionSource(),
                row.actionReference());
    final String assignee =
        row.assignedStaffName() != null ? row.assignedStaffName() : row.assignedUsername();
    return new FinancialPanelTaskData(
        taskKey,
        FinancialPanelSection.PROSPECTS.name(),
        null,
        new References(row.prospectId(), row.externalRef(), row.clientId(), null, null),
        row.displayName(),
        null,
        new Stage(
            category,
            row.currentStage(),
            row.currentStatus() == null ? row.registrationStatus() : row.currentStatus(),
            null,
            FinancialPanelLabels.stageName(FinancialPanelSection.PROSPECTS, category)),
        row.officeId(),
        row.officeName(),
        new Responsible(
            assignee,
            row.assignedStaffId(),
            row.assignedUserId(),
            FinancialPanelLabels.prospectDepartment(category),
            assignee == null ? null : "m_prospect_registration.assigned_user_id"),
        pending,
        List.of(),
        lastAction,
        FinancialPanelAging.of(
            row.actionOn(), businessDate, FinancialPanelAging.NO_RECORDED_ACTION),
        null,
        null,
        new RecordReference(
            "PROSPECT_REGISTRATION", String.valueOf(row.prospectId()), null, history(taskKey)),
        new Sync(MIFOS_X, LIVE, null));
  }

  /**
   * A disbursed loan under collection. Only Fineract arrears evidence makes a pending collection
   * activity; a current loan is listed with aging NOT_APPLICABLE. Inactivity runs from the latest
   * collection command in the Mifos X audit log, never from the disbursement date.
   */
  static FinancialPanelTaskData collection(final CollectionRow row, final LocalDate businessDate) {
    final boolean inArrears = row.overdueSince() != null;
    final String status =
        inArrears ? FinancialPanelSection.IN_ARREARS : FinancialPanelSection.CURRENT;
    final String taskKey = LOAN_KEY + row.loanId();
    final PendingTask pending =
        inArrears
            ? new PendingTask(
                "OVERDUE_REPAYMENT",
                "Collect "
                    + (row.overdueAmount() == null
                        ? "the overdue amount"
                        : row.overdueAmount().stripTrailingZeros().toPlainString()
                            + (row.currencyCode() == null ? "" : " " + row.currencyCode()))
                    + " overdue since "
                    + row.overdueSince(),
                row.classification() == null ? "OVERDUE" : row.classification(),
                ARREARS_SOURCE,
                null)
            : null;
    final LastAction lastAction =
        row.actionOn() == null
            ? null
            : new LastAction(
                "COLLECTION_ACTION",
                FinancialPanelLabels.command(row.actionEntity(), row.actionName()),
                row.actionOn(),
                FinancialPanelLabels.INSTANT,
                row.actionMaker() == null ? MIFOS_X : row.actionMaker(),
                FinancialPanelLabels.responsibleType(row.actionMaker(), AUDIT_SOURCE),
                AUDIT_SOURCE,
                String.valueOf(row.actionCommandId()));
    final Aging aging =
        inArrears
            ? FinancialPanelAging.of(
                row.actionOn(), businessDate, FinancialPanelAging.NO_COLLECTION_ACTION)
            : FinancialPanelAging.notApplicable(row.actionOn(), businessDate);
    return new FinancialPanelTaskData(
        taskKey,
        FinancialPanelSection.COLLECTIONS.name(),
        null,
        new References(null, null, row.clientId(), row.loanId(), row.accountNo()),
        row.clientName(),
        new Product(row.productId(), row.productName(), CREDIT),
        new Stage(
            status,
            null,
            status,
            null,
            FinancialPanelLabels.stageName(FinancialPanelSection.COLLECTIONS, status)),
        row.officeId(),
        row.officeName(),
        new Responsible(
            row.loanOfficerName(),
            row.loanOfficerId(),
            null,
            null,
            row.loanOfficerId() == null ? null : "m_loan.loan_officer_id"),
        pending,
        List.of(),
        lastAction,
        aging,
        null,
        new Collection(
            status,
            row.classification(),
            row.classifiedOn(),
            row.overdueSince(),
            row.overdueAmount(),
            row.currencyCode(),
            row.delinquencyPaused(),
            row.disbursedOn()),
        new RecordReference(
            "LOAN", String.valueOf(row.loanId()), "/v1/loans/" + row.loanId(), history(taskKey)),
        new Sync(MIFOS_X, LIVE, null));
  }

  static String history(final String taskKey) {
    return HISTORY_ROOT + taskKey + "/history";
  }

  private static Responsible responsible(final Application application, final String department) {
    final Executive executive = application.executive();
    if (executive != null) {
      return new Responsible(
          executive.name(), executive.staffId(), null, department, executive.source());
    }
    if (application.crmResponsibleOfficer() != null) {
      return new Responsible(application.crmResponsibleOfficer(), null, null, department, CRM);
    }
    return new Responsible(null, null, null, department, null);
  }

  private static PendingTask pending(final PendingItem item) {
    return new PendingTask(
        item.code(),
        item.reason() != null ? item.reason() : item.code(),
        item.status(),
        item.source(),
        item.recordedOn());
  }

  private static LastAction lastAction(
      final org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.LastAction
          action) {
    if (action == null) {
      return null;
    }
    return new LastAction(
        action.type(),
        FinancialPanelLabels.describe(
            action.type(), action.stage(), action.subject(), action.status(), action.reason()),
        action.occurredOn(),
        FinancialPanelLabels.precision(action.source()),
        action.actorName() == null
            ? (action.source() != null && action.source().startsWith(CRM) ? CRM : MIFOS_X)
            : action.actorName(),
        FinancialPanelLabels.responsibleType(action.actorName(), action.source()),
        action.source(),
        action.sourceReference());
  }

  /** One pending Mifos prospect registration with its current stage and latest recorded action. */
  record RegistrationRow(
      Long prospectId,
      String externalRef,
      String displayName,
      Long officeId,
      String officeName,
      Long clientId,
      String registrationStatus,
      Long assignedUserId,
      String assignedUsername,
      Long assignedStaffId,
      String assignedStaffName,
      String currentStage,
      String currentStatus,
      String currentReason,
      OffsetDateTime currentOccurredOn,
      String actionStage,
      String actionStatus,
      String actionReason,
      OffsetDateTime actionOn,
      String actionActor,
      String actionSource,
      String actionReference) {}

  /** One active disbursed loan with its Fineract arrears, delinquency and latest audit command. */
  record CollectionRow(
      Long loanId,
      String accountNo,
      Long clientId,
      String clientName,
      Long officeId,
      String officeName,
      Long productId,
      String productName,
      String currencyCode,
      LocalDate disbursedOn,
      Long loanOfficerId,
      String loanOfficerName,
      BigDecimal overdueAmount,
      LocalDate overdueSince,
      String classification,
      LocalDate classifiedOn,
      boolean delinquencyPaused,
      Long actionCommandId,
      String actionEntity,
      String actionName,
      OffsetDateTime actionOn,
      String actionMaker) {}
}
