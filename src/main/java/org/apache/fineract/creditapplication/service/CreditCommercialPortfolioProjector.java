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
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Aging;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ApplicationSync;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.BoardReference;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.PendingItem;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Progress;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.References;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ReportingPeriod;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Score;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.StageState;
import org.apache.fineract.creditapplication.data.CreditOriginationAgingData;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData.PreviousLoan;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureau;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentData;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageData;
import org.apache.fineract.creditapplication.data.CreditParametricScoreData;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;

/**
 * Projects one assembled origination board onto the eight-stage commercial portfolio. The board
 * already folds Fineract, stage-event and CRM evidence; this class only selects the commercial view
 * of it and never recomputes a stage, score or aging rule.
 */
final class CreditCommercialPortfolioProjector {

  static final String COMPLETED = CreditOriginationBoardAssembler.COMPLETED;
  static final String NOT_APPLICABLE = CreditOriginationBoardAssembler.AGING_NOT_APPLICABLE;
  static final String UNKNOWN = CreditOriginationBoardAssembler.AGING_UNKNOWN;
  static final String CREDIT_APPLICATION_BOARD = "CREDIT_APPLICATION";
  static final String CRM_PROSPECT_BOARD = "CRM_PROSPECT";
  private static final String BOARD_ROOT = "/v2/credit-applications/";

  private CreditCommercialPortfolioProjector() {}

  /**
   * The portfolio entry of a board, or null when the application is not in the portfolio:
   * cancelled, lost, rejected or withdrawn, or disbursed outside the reporting period. A Fineract
   * disbursement date is the only evidence of a completed application.
   */
  static Entry project(
      final CreditOriginationBoardData board,
      final Source source,
      final ReportingPeriod period,
      final LocalDate businessDate) {
    final LocalDate disbursedOn = source.loan() == null ? null : source.loan().disbursedOn();
    final boolean disbursed = disbursedOn != null;
    if (disbursed && (disbursedOn.isBefore(period.from()) || disbursedOn.isAfter(period.to()))) {
      return null;
    }
    final CreditOriginationStageCode boardStage =
        board.currentStage() == null
            ? null
            : CreditOriginationStageCode.valueOf(board.currentStage());
    final CreditCommercialPortfolioStage stage;
    final String status;
    if (disbursed) {
      stage = CreditCommercialPortfolioStage.DISBURSEMENT;
      status = COMPLETED;
    } else {
      final CreditCommercialPortfolioStage mapped = CreditCommercialPortfolioStage.of(boardStage);
      // Every phase completed without a Fineract disbursement: still awaiting disbursement.
      stage = mapped == null ? CreditCommercialPortfolioStage.DISBURSEMENT : mapped;
      final CreditOriginationStageData current = stage(board, stage);
      status = mapped == null ? "CURRENT" : current.status();
      if (CreditOriginationBoardAssembler.INACTIVE_STATUSES.contains(status)) {
        return null;
      }
    }

    final CreditOriginationStageData current = stage(board, stage);
    final String sourceStatus = current.details() == null ? null : current.details().sourceStatus();
    final CrmProjection crm = source.crm();
    final Aging aging = aging(board, crm, disbursedOn, businessDate);
    final CreditOriginationBoardData completed =
        CreditOriginationFileAssembler.complete(
                board,
                crm,
                source.loan(),
                source.loanAccountNo(),
                source.previousLoan(),
                source.officeName(),
                source.productName(),
                businessDate)
            .board();
    final Application application =
        new Application(
            board.applicationId(),
            crm == null ? null : crm.snapshot().idHash(),
            new References(
                board.prospectId(), board.clientId(), board.loanId(), source.loanAccountNo()),
            boardReference(board),
            board.customerName(),
            board.productId(),
            source.productName(),
            board.customerProfile(),
            board.officeId(),
            source.officeName(),
            source.executive(),
            crm == null ? null : crm.snapshot().responsibleOfficer(),
            stage.name(),
            stage.order(),
            status,
            crm == null || crm.snapshot().status() == null ? null : crm.snapshot().status().name(),
            stage.department(sourceStatus),
            current.details() == null ? null : current.details().actorName(),
            progress(board),
            score(board.parametricScore()),
            aging,
            disbursed ? List.of() : pendingItems(board, stage, current),
            completed.application(),
            regulatory(completed.regulatory()),
            completed.fileIndexSummary(),
            source.sync());
    return new Entry(
        application,
        stage,
        disbursed,
        disbursed ? CreditCommercialPortfolioStage.COUNT + 1 : stage.order(),
        actionRequired(board, stage, crm),
        disbursed ? cycleDays(aging.originationStartedOn(), disbursedOn) : null,
        board.parametricScore() == null ? null : board.parametricScore().outcome(),
        board.parametricScore() != null && board.parametricScore().progressionPaused());
  }

  /** The rules of the individual board without the details that only it exposes. */
  private static CreditOriginationRegulatoryData regulatory(
      final CreditOriginationRegulatoryData rules) {
    final UpdatedBureau bureau = rules.updatedBureau();
    return new CreditOriginationRegulatoryData(
        new UpdatedBureau(
            bureau.status(),
            bureau.reason(),
            bureau.applicationSubmittedOn(),
            bureau.consultedOn(),
            null,
            null,
            null,
            null,
            bureau.blocks()),
        rules.c0441(),
        null,
        rules.retention());
  }

  private static CreditOriginationStageData stage(
      final CreditOriginationBoardData board, final CreditCommercialPortfolioStage stage) {
    return board.stages().get(stage.origination().ordinal());
  }

  private static BoardReference boardReference(final CreditOriginationBoardData board) {
    if (board.loanId() != null) {
      return new BoardReference(
          CREDIT_APPLICATION_BOARD,
          String.valueOf(board.loanId()),
          BOARD_ROOT + board.loanId() + "/origination-board");
    }
    return new BoardReference(
        CRM_PROSPECT_BOARD,
        board.applicationId(),
        BOARD_ROOT + "prospects/" + board.applicationId() + "/origination-board");
  }

  private static Progress progress(final CreditOriginationBoardData board) {
    final List<StageState> states = new ArrayList<>(CreditCommercialPortfolioStage.COUNT);
    int completed = 0;
    for (CreditCommercialPortfolioStage stage : CreditCommercialPortfolioStage.values()) {
      final String status = stage(board, stage).status();
      completed += COMPLETED.equals(status) ? 1 : 0;
      states.add(new StageState(stage.name(), stage.order(), status));
    }
    return new Progress(completed, CreditCommercialPortfolioStage.COUNT, List.copyOf(states));
  }

  private static Score score(final CreditParametricScoreData score) {
    if (score == null) {
      return null;
    }
    return new Score(
        score.state(),
        score.finalScore(),
        score.outcome(),
        score.projectedOutcome(),
        score.accumulatedPoints(),
        score.progressionPaused(),
        score.pauseReason(),
        score.depositOfferEvent());
  }

  /**
   * The board's aging for an application in origination. A disbursed application keeps its last
   * action but is not aged. The origination start is the CRM onboarding entry when the timeline
   * records one, else the board's onboarding entry.
   */
  private static Aging aging(
      final CreditOriginationBoardData board,
      final CrmProjection crm,
      final LocalDate disbursedOn,
      final LocalDate businessDate) {
    final boolean disbursed = disbursedOn != null;
    final CreditOriginationAgingData boardAging = board.currentStageAging();
    final OffsetDateTime lastActionOn = boardAging == null ? null : boardAging.lastActionOn();
    final Long days = TenantDays.between(lastActionOn, businessDate);
    final String light;
    final String status;
    if (disbursed) {
      light = NOT_APPLICABLE;
      status = NOT_APPLICABLE;
    } else if (boardAging != null && !NOT_APPLICABLE.equals(boardAging.trafficLight())) {
      light = boardAging.trafficLight();
      status = boardAging.status();
    } else if (days == null) {
      light = UNKNOWN;
      status = UNKNOWN;
    } else {
      // Recovery has no aging on the board; an undisbursed application is still aged here.
      light = CreditOriginationBoardAssembler.trafficLight(days);
      status =
          days > CreditOriginationBoardAssembler.STALLED_THRESHOLD_DAYS
              ? CreditOriginationBoardAssembler.AGING_STALLED
              : CreditOriginationBoardAssembler.AGING_ON_TIME;
    }
    final OffsetDateTime startedOn = originationStart(board, crm);
    final Long daysInOrigination =
        disbursed ? cycleDays(startedOn, disbursedOn) : TenantDays.between(startedOn, businessDate);
    return new Aging(
        lastActionOn,
        boardAging == null ? null : boardAging.lastActionSource(),
        days,
        light,
        status,
        startedOn,
        daysInOrigination,
        disbursedOn);
  }

  static OffsetDateTime originationStart(
      final CreditOriginationBoardData board, final CrmProjection crm) {
    if (crm != null) {
      final StageEvidence onboarding =
          crm.snapshot().stages().get(CreditOriginationStageCode.ONBOARDING);
      if (onboarding != null && onboarding.enteredAt() != null) {
        return onboarding.enteredAt().atOffset(ZoneOffset.UTC);
      }
    }
    return board.stages().get(CreditOriginationStageCode.ONBOARDING.ordinal()).enteredOn();
  }

  /**
   * Recorded pending items of the current stage: its recorded reason, and for the parametric score
   * the pending requirements with each component's recorded status and reason.
   */
  private static List<PendingItem> pendingItems(
      final CreditOriginationBoardData board,
      final CreditCommercialPortfolioStage stage,
      final CreditOriginationStageData current) {
    final List<PendingItem> items = new ArrayList<>();
    if (current.details() != null && current.details().reason() != null) {
      items.add(
          new PendingItem(
              stage.name(),
              current.details().sourceStatus(),
              current.status(),
              current.details().reason(),
              current.details().source(),
              current.lastUpdatedOn()));
    }
    if (stage == CreditCommercialPortfolioStage.PARAMETRIC_SCORE
        && current.pendingRequirements() != null) {
      for (String requirement : current.pendingRequirements()) {
        final CreditOriginationScoreComponentData component =
            current.scoreComponents() == null
                ? null
                : current.scoreComponents().stream()
                    .filter(item -> requirement.equals(item.code()))
                    .findFirst()
                    .orElse(null);
        items.add(
            new PendingItem(
                stage.name(),
                requirement,
                component == null ? null : component.status(),
                component == null ? null : component.reason(),
                component == null ? null : component.evidenceSource(),
                component == null ? null : component.lastUpdatedOn()));
      }
    }
    return List.copyOf(items);
  }

  /**
   * Whether the application recorded Action Required (complete-file integration): it is there now,
   * a stage event recorded it, or the CRM timeline holds evidence for that stage.
   */
  private static boolean actionRequired(
      final CreditOriginationBoardData board,
      final CreditCommercialPortfolioStage stage,
      final CrmProjection crm) {
    if (stage == CreditCommercialPortfolioStage.FILE_INTEGRATION) {
      return true;
    }
    if (stage(board, CreditCommercialPortfolioStage.FILE_INTEGRATION).lastUpdatedOn() != null) {
      return true;
    }
    return crm != null
        && crm.snapshot().stages().get(CreditOriginationStageCode.FILE_INTEGRATION) != null;
  }

  private static Long cycleDays(final OffsetDateTime start, final LocalDate disbursedOn) {
    return TenantDays.between(start, disbursedOn);
  }

  /**
   * Mifos-side context of one application: the Fineract loan (null for a CRM prospect) with its
   * account number, the verified credit it continues, branch and product names, the verified
   * executive assignment, the correlated CRM projection and the application's synchronization
   * status.
   */
  record Source(
      LoanLifecycle loan,
      String loanAccountNo,
      PreviousLoan previousLoan,
      String officeName,
      String productName,
      Executive executive,
      CrmProjection crm,
      ApplicationSync sync) {}

  /**
   * A portfolio entry. reached is the stage order reached (COUNT + 1 once disbursed); cycleDays is
   * set for disbursed applications with a recorded onboarding entry.
   */
  record Entry(
      Application application,
      CreditCommercialPortfolioStage stage,
      boolean completed,
      int reached,
      boolean actionRequired,
      Long cycleDays,
      String scoreOutcome,
      boolean paused) {}
}
