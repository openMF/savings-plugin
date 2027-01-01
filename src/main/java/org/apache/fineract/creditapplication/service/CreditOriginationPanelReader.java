/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Consumer;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditOriginationDecisionData;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData.Event;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditEvent;

/**
 * Read-only boundary through which the WEB-1671 financial panel reuses the WEB-1669 origination
 * board fold, the WEB-1670 population and the verified Twenty CRM projections. It never opens
 * another CRM integration: every CRM value comes from the same {@link
 * CreditOriginationProjectionReader} adapter, verified by tenant, Application ID, idHash and the
 * one-minute freshness rule. officeHierarchy is the user's hierarchy prefix ending in '%'.
 */
public interface CreditOriginationPanelReader {

  /**
   * Streams every authorized credit application still in origination (Fineract applications and CRM
   * applications without a loan; never a disbursed one) and returns the CRM credit pipeline
   * synchronization status.
   */
  CreditOriginationSyncData streamOrigination(
      String officeHierarchy,
      Long officeId,
      LocalDate businessDate,
      Consumer<OriginationItem> sink);

  /** Verified, fresh deposit and investment CRM prospects visible to the office hierarchy. */
  CrmProspects readCrmProspects(String officeHierarchy, Long officeId);

  /**
   * Verified CRM timelines of every authorized credit Opportunity (written back with a visible
   * loan, or authorized by office) and every deposit and investment prospect.
   */
  CrmTimelines readCrmTimelines(String officeHierarchy, Long officeId);

  /**
   * Streams the regulatory state of every credit file the user may see, historical ones included
   * (WEB-1841), each as its individual board reports it. It reads no file index, so nothing is
   * logged.
   */
  CreditFileSources streamCreditFiles(
      String officeHierarchy, Long officeId, LocalDate businessDate, Consumer<CreditFile> sink);

  /** The file of one loan; null when it does not exist or the user may not see it. */
  CreditFile readCreditFile(String officeHierarchy, Long loanId, LocalDate businessDate);

  /**
   * The file of one Opportunity by its Application ID, or of its loan once it has one. file is null
   * when the user may not see it, or when sync says that the CRM could not confirm it.
   */
  CrmCreditFile readCrmCreditFile(
      String officeHierarchy, String applicationId, LocalDate businessDate);

  /**
   * One file with the credit events of its applications, the current one first. data.creditEvent is
   * not set: which event matters depends on the period that is asked for.
   */
  record CreditFile(CreditRegulatoryFileData data, List<CreditEvent> creditEvents) {}

  record CrmCreditFile(CreditFile file, CreditOriginationSyncData sync) {}

  /** Status of the current Opportunities and of the historical files; each may be unavailable. */
  record CreditFileSources(CreditOriginationSyncData pipeline, CreditOriginationSyncData history) {}

  /**
   * One application in origination: the WEB-1670 portfolio entry, its latest recorded action as
   * folded by the board, and the verified CRM human decisions.
   */
  record OriginationItem(
      Application application,
      LastAction lastAction,
      List<CreditOriginationDecisionData> humanDecisions) {}

  /**
   * The latest recorded action of an application. type is STAGE_ACTION, SCORE_COMPONENT,
   * HUMAN_DECISION, LOAN_SUBMITTED or one of the CRM history event types; reason is the recorded
   * description, if any.
   */
  record LastAction(
      OffsetDateTime occurredOn,
      String type,
      String stage,
      String subject,
      String status,
      String reason,
      String actorName,
      String source,
      String sourceReference) {}

  /**
   * A verified deposit or investment Opportunity. productId is the Fineract savings or deposit
   * product identifier supplied by the adapter; officeId is the authorized office.
   */
  record CrmProspect(
      String applicationId,
      String idHash,
      Long clientId,
      String productKind,
      Long officeId,
      String officeName,
      Long productId,
      String productName,
      String customerName,
      String responsibleOfficer,
      String crmStatus,
      LastAction lastAction,
      List<CreditOriginationDecisionData> humanDecisions,
      OffsetDateTime observedAt) {}

  record CrmProspects(List<CrmProspect> prospects, CreditOriginationSyncData sync) {}

  /** The verified CRM timeline events of one Opportunity, as the origination history lists them. */
  record CrmTimeline(
      String applicationId,
      Long clientId,
      Long loanId,
      String productKind,
      Long officeId,
      String customerName,
      List<Event> events) {}

  record CrmTimelines(
      List<CrmTimeline> timelines,
      CreditOriginationSyncData creditSync,
      CreditOriginationSyncData prospectSync) {}
}
