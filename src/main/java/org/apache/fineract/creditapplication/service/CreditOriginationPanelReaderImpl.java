/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDecisionData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData.Event;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProspectAccess.Scope;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
class CreditOriginationPanelReaderImpl implements CreditOriginationPanelReader {

  static final String SUBMITTED_SOURCE = "m_loan.submittedon_date";

  private static final int CHUNK = 500;

  /** Newest first; equal instants keep a stable order by type and stage. */
  private static final Comparator<Event> NEWEST =
      Comparator.comparing(Event::occurredOn, Comparator.reverseOrder())
          .thenComparing(Event::type)
          .thenComparing(Event::stage, Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(Event::subject, Comparator.nullsFirst(Comparator.naturalOrder()));

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditOriginationSyncData streamOrigination(
      final String officeHierarchy,
      final Long officeId,
      final LocalDate businessDate,
      final Consumer<OriginationItem> sink) {
    final Pipeline pipeline =
        new CreditOriginationPopulation(jdbcTemplate, crmProjectionService)
            .stream(
                new CreditOriginationPopulation.Filters(officeHierarchy, officeId, null, null),
                null,
                businessDate,
                (board, entry) -> {
                  final Application application = entry.application();
                  if (officeId != null && !officeId.equals(application.officeId())) {
                    return;
                  }
                  sink.accept(
                      new OriginationItem(
                          application,
                          lastAction(board, application),
                          board.humanDecisions() == null ? List.of() : board.humanDecisions()));
                });
    return pipeline.sync();
  }

  @Override
  public CrmProspects readCrmProspects(final String officeHierarchy, final Long officeId) {
    final Pipeline pipeline = crmProjectionService.prospectPipeline();
    final Map<CrmProjection, Scope> authorized =
        authorizedProspects(pipeline.projections(), officeHierarchy, officeId);
    final Set<Long> officeIds = new TreeSet<>();
    final Set<Long> productIds = new TreeSet<>();
    authorized.forEach(
        (crm, scope) -> {
          officeIds.add(scope.officeId());
          if (crm.snapshot().productId() != null) {
            productIds.add(crm.snapshot().productId());
          }
        });
    final Map<Long, String> offices = names("SELECT id, name FROM m_office", officeIds);
    final Map<Long, String> products = names("SELECT id, name FROM m_savings_product", productIds);
    final List<CrmProspect> prospects = new ArrayList<>();
    authorized.forEach(
        (crm, scope) -> {
          final Snapshot snapshot = crm.snapshot();
          final List<Event> events = timeline(snapshot);
          prospects.add(
              new CrmProspect(
                  snapshot.applicationId(),
                  snapshot.idHash(),
                  snapshot.linkedClientId(),
                  snapshot.productKind().name(),
                  scope.officeId(),
                  offices.get(scope.officeId()),
                  snapshot.productId(),
                  snapshot.productId() == null ? null : products.get(snapshot.productId()),
                  snapshot.customerName(),
                  snapshot.responsibleOfficer(),
                  snapshot.status() == null ? null : snapshot.status().name(),
                  events.isEmpty() ? null : lastAction(events.getFirst()),
                  crm.decisions(),
                  snapshot.observedAt().atOffset(ZoneOffset.UTC)));
        });
    prospects.sort(Comparator.comparing(CrmProspect::applicationId));
    return new CrmProspects(List.copyOf(prospects), pipeline.sync());
  }

  @Override
  public CrmTimelines readCrmTimelines(final String officeHierarchy, final Long officeId) {
    final Pipeline credit = crmProjectionService.pipeline();
    final Pipeline prospect = crmProjectionService.prospectPipeline();
    final List<CrmTimeline> timelines = new ArrayList<>();

    final Map<Long, CrmProjection> byLoan = credit.byLoan();
    final Map<Long, VisibleLoan> loans = visibleLoans(byLoan.keySet(), officeHierarchy);
    byLoan.forEach(
        (loanId, crm) -> {
          final VisibleLoan loan = loans.get(loanId);
          // The write-back must name the loan's own client, as in the origination board.
          if (loan != null
              && Objects.equals(crm.snapshot().linkedClientId(), loan.clientId())
              && (officeId == null || officeId.equals(loan.officeId()))) {
            timelines.add(timeline(crm.snapshot(), loanId, loan.officeId()));
          }
        });
    authorizedProspects(credit.prospects(), officeHierarchy, officeId)
        .forEach((crm, scope) -> timelines.add(timeline(crm.snapshot(), null, scope.officeId())));
    authorizedProspects(prospect.projections(), officeHierarchy, officeId)
        .forEach((crm, scope) -> timelines.add(timeline(crm.snapshot(), null, scope.officeId())));
    timelines.sort(Comparator.comparing(CrmTimeline::applicationId));
    return new CrmTimelines(List.copyOf(timelines), credit.sync(), prospect.sync());
  }

  @Override
  public CreditFileSources streamCreditFiles(
      final String officeHierarchy,
      final Long officeId,
      final LocalDate businessDate,
      final Consumer<CreditFile> sink) {
    return creditFiles().stream(officeHierarchy, officeId, businessDate, sink);
  }

  @Override
  public CreditFile readCreditFile(
      final String officeHierarchy, final Long loanId, final LocalDate businessDate) {
    return creditFiles().ofLoan(officeHierarchy, loanId, businessDate);
  }

  @Override
  public CrmCreditFile readCrmCreditFile(
      final String officeHierarchy, final String applicationId, final LocalDate businessDate) {
    final Lookup lookup = crmProjectionService.forApplication(applicationId);
    final CrmProjection crm = lookup.projection();
    final CreditFile file;
    if (crm == null) {
      file = null;
    } else if (crm.snapshot().linkedLoanId() != null) {
      file = readCreditFile(officeHierarchy, crm.snapshot().linkedLoanId(), businessDate);
    } else {
      file = creditFiles().ofProspect(officeHierarchy, crm, businessDate);
    }
    return new CrmCreditFile(file, lookup.sync());
  }

  private CreditRegulatoryFilePopulation creditFiles() {
    return new CreditRegulatoryFilePopulation(jdbcTemplate, crmProjectionService);
  }

  /** Latest per Application ID, then authorized by office and filtered to the branch. */
  private Map<CrmProjection, Scope> authorizedProspects(
      final Collection<CrmProjection> projections,
      final String officeHierarchy,
      final Long officeId) {
    final Map<String, CrmProjection> latest = new LinkedHashMap<>();
    for (CrmProjection projection : projections) {
      latest.merge(projection.snapshot().applicationId(), projection, Pipeline::newer);
    }
    final Map<CrmProjection, Scope> authorized =
        CreditOriginationProspectAccess.authorize(jdbcTemplate, latest.values(), officeHierarchy);
    if (officeId != null) {
      authorized.values().removeIf(scope -> !officeId.equals(scope.officeId()));
    }
    return authorized;
  }

  /** Office and client of each visible loan, in bounded batches. */
  private Map<Long, VisibleLoan> visibleLoans(
      final Set<Long> loanIds, final String officeHierarchy) {
    final Map<Long, VisibleLoan> loans = new HashMap<>();
    for (List<Long> chunk : chunks(new TreeSet<>(loanIds))) {
      jdbcTemplate.query(
          "SELECT l.id, l.client_id, c.office_id FROM m_loan l"
              + " JOIN m_client c ON c.id = l.client_id"
              + " JOIN m_office o ON o.id = c.office_id"
              + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
              + " WHERE l.id IN (:ids) AND "
              + CreditOriginationStageDerivation.OFFICE_SCOPE,
          Map.of("ids", chunk, "officeHierarchy", officeHierarchy),
          rs -> {
            loans.put(
                rs.getLong("id"),
                new VisibleLoan(rs.getLong("client_id"), rs.getLong("office_id")));
          });
    }
    return loans;
  }

  private static CrmTimeline timeline(
      final Snapshot snapshot, final Long loanId, final Long officeId) {
    return new CrmTimeline(
        snapshot.applicationId(),
        snapshot.linkedClientId(),
        loanId,
        snapshot.productKind().name(),
        officeId,
        snapshot.customerName(),
        timeline(snapshot));
  }

  /** The WEB-1669 CRM history events of one snapshot, newest first. */
  static List<Event> timeline(final Snapshot snapshot) {
    final List<Event> events = new ArrayList<>();
    CreditOriginationHistoryReadPlatformServiceImpl.crmEvents(events, snapshot);
    events.sort(NEWEST);
    return List.copyOf(events);
  }

  static LastAction lastAction(final Event event) {
    return new LastAction(
        event.occurredOn(),
        event.type(),
        event.stage(),
        event.subject(),
        event.status(),
        event.reason(),
        event.actorName(),
        event.source(),
        event.sourceReference());
  }

  /**
   * The recorded action behind the board's last-action timestamp: a stage's evidence, a score
   * component's evidence, a CRM human decision or the loan submission, in that order. Null when the
   * board recorded no action.
   */
  static LastAction lastAction(
      final CreditOriginationBoardData board, final Application application) {
    final OffsetDateTime on = application.aging().lastActionOn();
    if (on == null) {
      return null;
    }
    final String source = application.aging().lastActionSource();
    for (CreditOriginationStageData stage : board.stages()) {
      if (on.isEqual(stage.lastUpdatedOn() == null ? OffsetDateTime.MIN : stage.lastUpdatedOn())
          || stage.completedOn() != null && on.isEqual(stage.completedOn())) {
        final var details = stage.details();
        return new LastAction(
            on,
            "STAGE_ACTION",
            stage.code(),
            null,
            stage.status(),
            details == null ? null : details.reason(),
            details == null ? null : details.actorName(),
            details == null || details.source() == null ? source : details.source(),
            details == null ? null : details.sourceReference());
      }
      if (stage.scoreComponents() != null) {
        for (CreditOriginationScoreComponentData component : stage.scoreComponents()) {
          if (component.occurredOn() != null && on.isEqual(component.occurredOn())) {
            return new LastAction(
                on,
                "SCORE_COMPONENT",
                stage.code(),
                component.code(),
                component.status(),
                component.reason(),
                null,
                component.evidenceSource(),
                component.evidenceReference());
          }
        }
      }
    }
    if (board.humanDecisions() != null) {
      for (CreditOriginationDecisionData decision : board.humanDecisions()) {
        if (on.isEqual(decision.decidedAt())) {
          return new LastAction(
              on,
              "HUMAN_DECISION",
              null,
              decision.type(),
              decision.decision(),
              null,
              decision.responsibleUser(),
              decision.source(),
              application.applicationId());
        }
      }
    }
    return new LastAction(
        on,
        SUBMITTED_SOURCE.equals(source) ? "LOAN_SUBMITTED" : "RECORDED_ACTION",
        null,
        null,
        null,
        null,
        null,
        source,
        null);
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

  private static List<List<Long>> chunks(final Set<Long> ids) {
    final List<Long> sorted = new ArrayList<>(ids);
    final List<List<Long>> chunks = new ArrayList<>();
    for (int start = 0; start < sorted.size(); start += CHUNK) {
      chunks.add(sorted.subList(start, Math.min(sorted.size(), start + CHUNK)));
    }
    return chunks;
  }

  private record VisibleLoan(Long clientId, Long officeId) {}
}
