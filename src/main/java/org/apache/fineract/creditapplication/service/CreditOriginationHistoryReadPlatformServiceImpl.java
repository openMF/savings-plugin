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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationDecisionData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData.Event;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.EventRow;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ComponentEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.OfferEvent;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.ProspectRegistration;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only origination history of one application. It reads the same authoritative records as the
 * origination board (published stage events, Fineract lifecycle dates, the prospect registration
 * and the verified Twenty CRM projection) and lists them as recorded events. Provider measurements
 * and identity data are never part of an event.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditOriginationHistoryReadPlatformServiceImpl
    implements CreditOriginationHistoryReadPlatformService {

  static final int MAX_EVENTS = 500;

  private static final String LOAN_RESOURCE = "LOAN";
  private static final int MAX_APPLICATION_ID_LENGTH = 100;
  private static final String CRM_SOURCE = CreditOriginationCrmProjectionService.SOURCE;
  private static final String CRM_TIMELINE = CreditOriginationCrmProjectionService.TIMELINE_SOURCE;

  /** Newest first; equal instants keep a stable order by type, stage and subject. */
  private static final Comparator<Event> ORDER =
      Comparator.comparing(Event::occurredOn, Comparator.reverseOrder())
          .thenComparing(Event::type)
          .thenComparing(Event::stage, Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(Event::subject, Comparator.nullsFirst(Comparator.naturalOrder()));

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditOriginationHistoryData retrieve(final Long creditApplicationId) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    if (creditApplicationId == null || creditApplicationId <= 0) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.history.application.id.invalid",
          "creditApplicationId must be a positive number.");
    }
    final List<VisibleLoan> loans =
        jdbcTemplate.query(
            "SELECT "
                + CreditOriginationStageDerivation.LOAN_COLUMNS
                + ", c.display_name AS client_name"
                + CreditOriginationStageDerivation.LOAN_JOINS
                + " WHERE l.id = :loanId AND "
                + CreditOriginationStageDerivation.OFFICE_SCOPE,
            Map.of(
                "loanId",
                creditApplicationId,
                "officeHierarchy",
                user.getOffice().getHierarchy() + "%"),
            (rs, rowNumber) ->
                new VisibleLoan(
                    CreditOriginationStageDerivation.readLoan(rs), rs.getString("client_name")));
    if (loans.isEmpty()) {
      // Office scoping makes an invisible application indistinguishable from an absent one.
      throw new LoanNotFoundException(creditApplicationId);
    }
    final LoanLifecycle loan = loans.getFirst().loan();
    if (loan.clientId() == null) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.history.client.required",
          "The origination history is only available for client loan applications.");
    }
    final Lookup lookup = crmProjectionService.forLoan(loan.clientId(), loan.loanId());
    final List<Event> events = new ArrayList<>();
    final ProspectRegistration prospect = latestProspect(loan.clientId());
    if (prospect != null && prospect.createdOn() != null) {
      events.add(
          new Event(
              prospect.createdOn(),
              "PROSPECT_REGISTERED",
              "ONBOARDING",
              null,
              CreditOriginationBoardAssembler.normalize(prospect.status()),
              null,
              null,
              "m_prospect_registration",
              String.valueOf(prospect.id()),
              null));
    }
    lifecycle(events, "LOAN_SUBMITTED", null, loan.submittedOn(), null, null, loan);
    lifecycle(
        events,
        "LOAN_APPROVED",
        "APPROVAL",
        loan.approvedOn(),
        loan.approvedById(),
        loan.approvedBy(),
        loan);
    lifecycle(
        events,
        "LOAN_DISBURSED",
        "DISBURSEMENT",
        loan.disbursedOn(),
        loan.disbursedById(),
        loan.disbursedBy(),
        loan);
    final boolean truncated = publishedEvents(events, loan.loanId(), loan.clientId());
    final CrmProjection crm = lookup.projection();
    if (crm != null) {
      crmEvents(events, crm.snapshot());
    }
    return result(
        loan.loanId(),
        crm == null ? null : crm.snapshot().applicationId(),
        loan.clientId(),
        loans.getFirst().clientName(),
        events,
        truncated,
        crm,
        lookup.sync());
  }

  @Override
  public CreditOriginationHistoryData retrieveProspect(final String applicationId) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    if (StringUtils.isBlank(applicationId) || applicationId.length() > MAX_APPLICATION_ID_LENGTH) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.history.application.reference.invalid",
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
    if (crm.snapshot().linkedLoanId() != null) {
      // Fineract is authoritative once the loan exists; never key a loan by the Application ID.
      return retrieve(crm.snapshot().linkedLoanId());
    }
    final Scope scope =
        CreditOriginationProspectAccess.authorize(
                jdbcTemplate, List.of(crm), user.getOffice().getHierarchy() + "%")
            .get(crm);
    if (scope == null) {
      throw new CreditOriginationProspectNotFoundException(applicationId);
    }
    final List<Event> events = new ArrayList<>();
    crmEvents(events, crm.snapshot());
    return result(
        null,
        crm.snapshot().applicationId(),
        crm.snapshot().linkedClientId(),
        crm.snapshot().customerName(),
        events,
        false,
        crm,
        lookup.sync());
  }

  private static CreditOriginationHistoryData result(
      final Long loanId,
      final String applicationId,
      final Long clientId,
      final String customerName,
      final List<Event> events,
      final boolean truncated,
      final CrmProjection crm,
      final CreditOriginationSyncData sync) {
    events.sort(ORDER);
    final List<CreditOriginationDecisionData> decisions = crm == null ? List.of() : crm.decisions();
    return new CreditOriginationHistoryData(
        loanId,
        applicationId,
        clientId,
        customerName,
        List.copyOf(events),
        truncated,
        decisions,
        sync);
  }

  private ProspectRegistration latestProspect(final Long clientId) {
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

  /** The newest published events; returns true when older ones were left out. */
  private boolean publishedEvents(
      final List<Event> events, final Long loanId, final Long clientId) {
    final List<EventRow> rows =
        jdbcTemplate.query(
            "SELECT "
                + CreditOriginationStageDerivation.EVENT_COLUMNS
                + " FROM m_credit_origination_stage_event e"
                + " LEFT JOIN m_appuser actor ON actor.id = e.actor_id"
                + " WHERE e.loan_id = :loanId AND e.client_id = :clientId"
                + " ORDER BY "
                + CreditOriginationStageDerivation.EVENT_ORDER
                + " LIMIT :limit",
            Map.of("loanId", loanId, "clientId", clientId, "limit", MAX_EVENTS + 1),
            (rs, rowNumber) -> CreditOriginationStageDerivation.readEvent(rs));
    final boolean truncated = rows.size() > MAX_EVENTS;
    for (EventRow row : truncated ? rows.subList(0, MAX_EVENTS) : rows) {
      if (row == null || row.occurredOn() == null) {
        continue;
      }
      events.add(
          new Event(
              row.occurredOn(),
              row.componentCode() == null ? "STAGE_EVENT" : "SCORE_COMPONENT_EVENT",
              row.stageCode(),
              row.componentCode(),
              CreditOriginationBoardAssembler.normalize(row.status()),
              row.actorId(),
              row.actorName(),
              row.source(),
              row.sourceReference(),
              row.reason()));
    }
    return truncated;
  }

  private static void lifecycle(
      final List<Event> events,
      final String type,
      final String stage,
      final LocalDate date,
      final Long actorId,
      final String actorName,
      final LoanLifecycle loan) {
    if (date == null) {
      return;
    }
    events.add(
        new Event(
            date.atStartOfDay().atOffset(ZoneOffset.UTC),
            type,
            stage,
            null,
            loan.status().name(),
            actorId,
            actorName,
            "m_loan",
            String.valueOf(loan.loanId()),
            null));
  }

  /** The verified CRM timeline: stage entries, completions and actions, evidence and decisions. */
  static void crmEvents(final List<Event> events, final Snapshot snapshot) {
    snapshot
        .stages()
        .forEach(
            (code, item) -> {
              if (code == null || item == null) {
                return;
              }
              crmStage(events, "CRM_STAGE_ENTERED", code.name(), item.enteredAt(), item, null);
              crmStage(events, "CRM_STAGE_COMPLETED", code.name(), item.completedAt(), item, null);
              crmStage(
                  events,
                  "CRM_STAGE_ACTION",
                  code.name(),
                  item.lastActionAt(),
                  item,
                  CreditOriginationCrmProjectionService.text(item.lastAction()));
            });
    snapshot
        .scoreComponents()
        .forEach(
            (component, item) -> {
              if (component == null || item == null || item.occurredAt() == null) {
                return;
              }
              events.add(componentEvent(component.name(), item));
            });
    for (HumanDecision decision : snapshot.humanDecisions()) {
      if (decision == null || decision.type() == null || decision.decidedAt() == null) {
        continue;
      }
      events.add(
          new Event(
              utc(decision.decidedAt()),
              "CRM_HUMAN_DECISION",
              decision.type().stage().name(),
              decision.type().name(),
              CreditOriginationCrmProjectionService.text(decision.decision()),
              null,
              StringUtils.trimToNull(decision.responsibleUser()),
              CRM_SOURCE,
              snapshot.applicationId(),
              CreditOriginationCrmProjectionService.text(decision.reason())));
    }
    final OfferEvent offer = snapshot.depositOffer();
    if (offer != null && offer.occurredAt() != null) {
      events.add(
          new Event(
              utc(offer.occurredAt()),
              "CRM_DEPOSIT_OFFER",
              "PARAMETRIC_SCORE",
              CreditOriginationCrmProjectionService.text(offer.offerType()),
              CreditOriginationBoardAssembler.PAUSED,
              null,
              StringUtils.trimToNull(offer.responsibleUser()),
              CRM_SOURCE,
              CreditOriginationCrmProjectionService.text(offer.reference()),
              CreditParametricScoreEvaluator.PAUSE_REASON));
    }
  }

  private static void crmStage(
      final List<Event> events,
      final String type,
      final String stage,
      final Instant at,
      final StageEvidence item,
      final String reason) {
    if (at == null) {
      return;
    }
    events.add(
        new Event(
            utc(at),
            type,
            stage,
            null,
            null,
            null,
            StringUtils.trimToNull(item.responsibleOfficer()),
            CRM_TIMELINE,
            null,
            reason));
  }

  /** Status, reference and reason only; the provider measurement is never exposed here. */
  private static Event componentEvent(final String component, final ComponentEvidence item) {
    return new Event(
        utc(item.occurredAt()),
        "CRM_SCORE_COMPONENT",
        "PARAMETRIC_SCORE",
        component,
        CreditParametricScoreEvaluator.normalize(item.status()),
        null,
        null,
        CRM_SOURCE,
        CreditOriginationCrmProjectionService.text(item.sourceReference()),
        CreditOriginationCrmProjectionService.text(item.reason()));
  }

  private static OffsetDateTime utc(final Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  private record VisibleLoan(LoanLifecycle loan, String clientName) {}
}
