/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.util.Locale;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.DeletionBlock;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Lookup;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.documentmanagement.data.DocumentDeleteRequest;
import org.apache.fineract.infrastructure.documentmanagement.data.DocumentUpdateRequest;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Keeps the documents that Mifos X holds for a credit while its file must be preserved (WEB-1841).
 * Fineract deletes a document, or replaces its content, without looking at the loan; this checks
 * the same retention rule that the board shows first, whoever asks and through whatever client.
 *
 * <p>The documents of a granted credit are kept until its retention period ended and its source
 * confirmed that there is no legal hold. Those of an application without a credit are only kept
 * under a hold, or while its source cannot say whether there is one. It never deletes anything, and
 * it does not reach what Didit, Syntage, the Credit Bureau, Mifiel or a repository keep.
 */
@Aspect
@Component
@RequiredArgsConstructor
@Slf4j
class CreditFileDeletionGuard {

  private static final String LOAN_DOCUMENT = "loans";

  private final JdbcTemplate jdbc;
  private final CreditOriginationCrmProjectionService crmProjections;

  @Before(
      "execution(* org.apache.fineract.infrastructure.documentmanagement.service"
          + ".DocumentWritePlatformService.deleteDocument(..)) && args(request)")
  void beforeDelete(final DocumentDeleteRequest request) {
    protectDocument(request.getId());
  }

  /** A new name or description keeps the document; a new file destroys the one it replaces. */
  @Before(
      "execution(* org.apache.fineract.infrastructure.documentmanagement.service"
          + ".DocumentWritePlatformService.updateDocument(..)) && args(request)")
  void beforeUpdate(final DocumentUpdateRequest request) {
    if (request.getStream() != null || StringUtils.isNotEmpty(request.getFileName())) {
      protectDocument(request.getId());
    }
  }

  /** Fineract itself refuses to delete a loan that is no longer a submitted application. */
  @Before(
      "execution(* org.apache.fineract.portfolio.loanaccount.service"
          + ".LoanApplicationWritePlatformService.deleteApplication(Long)) && args(loanId)")
  void beforeApplicationDeletion(final Long loanId) {
    loan(loanId)
        .filter(loan -> loan.status() == LoanStatus.SUBMITTED_AND_PENDING_APPROVAL)
        .ifPresent(this::protect);
  }

  /** The loan comes from the stored document: the one in the request may be another. */
  private void protectDocument(final Long documentId) {
    if (documentId == null) {
      return;
    }
    jdbc.queryForList(
            "SELECT d.parent_entity_id FROM m_document d WHERE d.id = ?"
                + " AND LOWER(d.parent_entity_type) = ?",
            Long.class,
            documentId,
            LOAN_DOCUMENT)
        .forEach(loanId -> loan(loanId).ifPresent(this::protect));
  }

  private Optional<LoanLifecycle> loan(final Long loanId) {
    return jdbc
        .query(
            "SELECT l.id, l.client_id, l.loan_status_id, l.disbursedon_date, l.closedon_date"
                + " FROM m_loan l WHERE l.id = ?",
            (rs, row) ->
                LoanLifecycle.ofObligations(
                    rs.getLong("id"),
                    CreditOriginationStageDerivation.nullableLong(rs, "client_id"),
                    LoanStatus.fromInt(rs.getInt("loan_status_id")),
                    CreditOriginationStageDerivation.localDate(rs, "disbursedon_date"),
                    CreditOriginationStageDerivation.localDate(rs, "closedon_date")),
            loanId)
        .stream()
        .findFirst();
  }

  private void protect(final LoanLifecycle loan) {
    final DeletionBlock block = block(loan);
    if (block != null) {
      log.warn("Refused to delete from the file of loan {}: {}", loan.loanId(), block);
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.file.protected."
              + block.name().toLowerCase(Locale.ROOT).replace('_', '.'),
          "The file of this credit is protected and nothing in it can be deleted or replaced: "
              + message(block),
          block.name());
    }
  }

  private DeletionBlock block(final LoanLifecycle loan) {
    final Lookup lookup =
        loan.clientId() == null ? null : crmProjections.forLoan(loan.clientId(), loan.loanId());
    final DeletionBlock block =
        CreditOriginationRegulatoryAssembler.retention(
                loan,
                lookup == null || lookup.projection() == null
                    ? null
                    : lookup.projection().snapshot().application().retention(),
                DateUtils.getBusinessLocalDate())
            .deletionBlock();
    return block == null && lookup != null && holdUnconfirmed(lookup)
        ? DeletionBlock.LEGAL_HOLD_UNKNOWN
        : block;
  }

  /** The source that would report a hold exists but did not give a current answer. */
  private boolean holdUnconfirmed(final Lookup lookup) {
    return switch (lookup.sync().status()) {
      case CreditOriginationCrmProjectionService.STALE -> true;
      case CreditOriginationCrmProjectionService.UNAVAILABLE -> crmProjections.connected();
      default -> false;
    };
  }

  private static String message(final DeletionBlock block) {
    return switch (block) {
      case LEGAL_HOLD -> "it is under a legal hold.";
      case LEGAL_HOLD_UNKNOWN -> "it could not be confirmed that there is no legal hold.";
      case RETENTION_ACTIVE -> "its retention period has not ended.";
      case RETENTION_UNKNOWN -> "the date its obligations ended is not known.";
      case OBLIGATIONS_NOT_TERMINATED -> "its obligations have not ended.";
    };
  }
}
