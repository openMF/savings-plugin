/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.util.Objects;
import java.util.function.Function;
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
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;

/**
 * Completes an assembled board with the previous credit, the regulatory rules and the file index,
 * from the same Opportunity as the board. The individual board and the commercial portfolio share
 * it, so an application never shows different values in each.
 */
final class CreditOriginationFileAssembler {

  private CreditOriginationFileAssembler() {}

  static CompletedBoard complete(
      final CreditOriginationBoardData board,
      final CrmProjection crm,
      final LoanLifecycle loan,
      final String loanAccountNo,
      final PreviousLoan previousLoan,
      final String officeName,
      final String productName,
      final LocalDate businessDate) {
    final CreditOriginationApplicationData application = board.application();
    final ApplicationEvidence evidence =
        crm == null ? ApplicationEvidence.UNKNOWN : crm.snapshot().application();
    final CreditCustomerProfile profile = CreditCustomerProfile.parse(board.customerProfile());
    final CreditApplicationType type =
        application.type() == null ? null : CreditApplicationType.valueOf(application.type());
    final CreditOriginationStageCode stage = requiredStage(board, crm, loan);
    final CreditOriginationFileIndexData index =
        crm == null
            ? CreditOriginationFileIndexAssembler.unknown(
                board.loanId(), board.applicationId(), board.crmSync())
            : CreditOriginationFileIndexAssembler.assemble(
                crm.snapshot(),
                new CreditOriginationFileIndexAssembler.Context(
                    board.loanId(),
                    loanAccountNo,
                    previousLoan == null ? null : previousLoan.accountNo(),
                    stage,
                    profile,
                    type,
                    evidence.microcredit(),
                    bureauCurrent(board.regulatory().updatedBureau())),
                board.crmSync());
    return new CompletedBoard(
        board.withFile(
            new CreditOriginationApplicationData(
                application.type(),
                application.typeSource(),
                application.submittedOn(),
                application.maskedIdHash(),
                officeName,
                productName,
                previousLoan),
            new CreditOriginationRegulatoryData(
                board.regulatory().updatedBureau(),
                CreditOriginationRegulatoryAssembler.c0441(
                    profile,
                    evidence.creditClass(),
                    evidence.c0441(),
                    loan,
                    stage,
                    restructuredInPlace(type, loan, previousLoan)),
                CreditOriginationRegulatoryAssembler.microcredit(evidence.microcredit(), index),
                CreditOriginationRegulatoryAssembler.retention(
                    loan, evidence.retention(), businessDate)),
            CreditOriginationFileIndexAssembler.summary(index)),
        index);
  }

  /**
   * The credit a renewal continues: the loan the CRM names, else the one a top-up closes. Its
   * Fineract ID is only given when that loan belongs to the same client.
   */
  static PreviousLoan previousLoan(
      final CrmProjection crm,
      final Long clientId,
      final Long closedByTopUp,
      final Function<Long, LoanReference> loans) {
    final var published = crm == null ? null : crm.snapshot().application().previousLoan();
    final Long previousId =
        published == null || published.loanId() == null ? closedByTopUp : published.loanId();
    final String reference =
        published == null
            ? null
            : CreditOriginationCrmProjectionService.text(published.reference());
    if (previousId != null && clientId != null) {
      final LoanReference found = loans.apply(previousId);
      if (found != null && Objects.equals(found.clientId(), clientId)) {
        return new PreviousLoan(found.loanId(), found.accountNo(), reference);
      }
    }
    return reference == null ? null : new PreviousLoan(null, null, reference);
  }

  /** A disbursed restructuring that names no other credit, or names this same loan. */
  static boolean restructuredInPlace(
      final CreditApplicationType type, final LoanLifecycle loan, final PreviousLoan previousLoan) {
    return type == CreditApplicationType.RESTRUCTURING
        && loan != null
        && loan.disbursedOn() != null
        && (previousLoan == null || Objects.equals(previousLoan.loanId(), loan.loanId()));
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

  /** A Fineract loan with the client it belongs to. */
  record LoanReference(Long loanId, Long clientId, String accountNo) {}

  /** A completed board and the file index its summary comes from. */
  record CompletedBoard(
      CreditOriginationBoardData board, CreditOriginationFileIndexData fileIndex) {}
}
