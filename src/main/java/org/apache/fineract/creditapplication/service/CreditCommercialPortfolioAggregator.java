/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.AgingDistribution;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.CycleTime;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Metrics;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Rate;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.RegulatorySummary;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ScoreDistribution;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.StageMetrics;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.TenDayRule;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Entry;
import org.apache.fineract.infrastructure.core.service.Page;

/**
 * Filters portfolio entries and folds every match into the metrics, the regulatory summary, the
 * stage funnel and a page. Only counters, the disbursed cohort's cycle days and a heap bounded by
 * offset + limit are kept, so a request never holds the whole portfolio.
 */
final class CreditCommercialPortfolioAggregator {

  static final String CONVERSION_DEFINITION = "REACHED_STAGE_OVER_REACHED_PREVIOUS_STAGE";
  static final String ACTION_REQUIRED_DEFINITION = "RECORDED_ACTION_REQUIRED_OVER_PORTFOLIO";
  static final String CYCLE_TIME_BASIS = "ONBOARDING_ENTRY_TO_FINERACT_DISBURSEMENT";
  static final String UNDEFINED = "UNDEFINED";

  private static final int STAGES = CreditCommercialPortfolioStage.COUNT;
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

  private final Criteria criteria;
  private final PriorityQueue<Application> retained;
  private final Comparator<Application> order;

  private final long[] stageApplications = new long[STAGES];
  private final long[] stageYellow = new long[STAGES];
  private final long[] stageOrange = new long[STAGES];
  private final long[] stageRed = new long[STAGES];
  private final long[] stageUnknown = new long[STAGES];
  private final long[] stageBlocked = new long[STAGES];
  private final long[] reachedExactly = new long[STAGES + 2];
  private final List<Long> cycleDays = new ArrayList<>();
  private final CreditCommercialPortfolioRegulatoryCounter regulatory =
      new CreditCommercialPortfolioRegulatoryCounter();
  private long total;
  private long inOrigination;
  private long disbursed;
  private long none;
  private long yellow;
  private long orange;
  private long red;
  private long unknown;
  private long actionRequired;
  private long preApproved;
  private long humanReview;
  private long rejected;
  private long notScored;
  private long paused;
  private long unmeasuredCycles;

  CreditCommercialPortfolioAggregator(final Criteria criteria) {
    this.criteria = criteria;
    this.order = order(criteria.descending());
    // Head is the lowest-ranked retained entry, evicted first once the heap is full.
    this.retained = new PriorityQueue<>(order.reversed());
  }

  /**
   * Total order: applications in origination with a known last action first, by days since that
   * action (descending by default); then unknown aging; then disbursed applications. Ties break on
   * the Fineract loan ID, then the CRM Application ID, which are unique per application.
   */
  static Comparator<Application> order(final boolean descending) {
    final Comparator<Long> days =
        descending ? Comparator.<Long>reverseOrder() : Comparator.<Long>naturalOrder();
    return Comparator.comparingInt(CreditCommercialPortfolioAggregator::rank)
        .thenComparing(
            application -> application.aging().daysSinceLastAction(), Comparator.nullsLast(days))
        .thenComparing(
            application -> application.references().loanId(),
            Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(Application::applicationId, Comparator.nullsLast(Comparator.naturalOrder()));
  }

  private static int rank(final Application application) {
    if (CreditCommercialPortfolioProjector.COMPLETED.equals(application.stageStatus())) {
      return 2;
    }
    return application.aging().daysSinceLastAction() == null ? 1 : 0;
  }

  void accept(final Entry entry) {
    if (entry == null || !matches(entry.application())) {
      return;
    }
    total++;
    reachedExactly[entry.reached()]++;
    if (entry.actionRequired()) {
      actionRequired++;
    }
    if (entry.paused()) {
      paused++;
    }
    countScore(entry.scoreOutcome());
    regulatory.accept(entry.application());
    if (entry.completed()) {
      disbursed++;
      if (entry.cycleDays() == null) {
        unmeasuredCycles++;
      } else {
        cycleDays.add(entry.cycleDays());
      }
    } else {
      inOrigination++;
      final int index = entry.stage().ordinal();
      stageApplications[index]++;
      if (CreditCommercialPortfolioRegulatoryCounter.blocked(entry.application())) {
        stageBlocked[index]++;
      }
      switch (entry.application().aging().trafficLight()) {
        case CreditOriginationBoardAssembler.LIGHT_NONE -> none++;
        case CreditOriginationBoardAssembler.LIGHT_YELLOW -> {
          yellow++;
          stageYellow[index]++;
        }
        case CreditOriginationBoardAssembler.LIGHT_ORANGE -> {
          orange++;
          stageOrange[index]++;
        }
        case CreditOriginationBoardAssembler.LIGHT_RED -> {
          red++;
          stageRed[index]++;
        }
        default -> {
          unknown++;
          stageUnknown[index]++;
        }
      }
    }
    retained.offer(entry.application());
    if (retained.size() > criteria.offset() + criteria.limit()) {
      retained.poll();
    }
  }

  private void countScore(final String outcome) {
    if (outcome == null) {
      notScored++;
      return;
    }
    switch (CreditParametricScoreEvaluator.Outcome.valueOf(outcome)) {
      case PRE_APPROVED -> preApproved++;
      case HUMAN_REVIEW -> humanReview++;
      case REJECTED -> rejected++;
    }
  }

  /** Every filter applies identically to metrics and the page. */
  boolean matches(final Application application) {
    if (criteria.officeId() != null && !criteria.officeId().equals(application.officeId())) {
      return false;
    }
    if (criteria.productId() != null && !criteria.productId().equals(application.productId())) {
      return false;
    }
    if (criteria.executiveId() != null
        && (application.executive() == null
            || !criteria.executiveId().equals(application.executive().staffId()))) {
      return false;
    }
    if (criteria.profile() != null
        && !criteria.profile().name().equals(application.customerProfile())) {
      return false;
    }
    if (criteria.stage() != null && !criteria.stage().name().equals(application.currentStage())) {
      return false;
    }
    if (criteria.aging() != null && !criteria.aging().equals(application.aging().trafficLight())) {
      return false;
    }
    return criteria.q() == null || matchesSearch(application, criteria.q());
  }

  /** Application ID or customer name fragment, or an exact loan account number or ID. */
  private static boolean matchesSearch(final Application application, final String q) {
    final String needle = q.toLowerCase(Locale.ROOT);
    if (application.applicationId() != null
        && application.applicationId().toLowerCase(Locale.ROOT).contains(needle)) {
      return true;
    }
    if (application.customerName() != null
        && application.customerName().toLowerCase(Locale.ROOT).contains(needle)) {
      return true;
    }
    final var references = application.references();
    return q.equals(references.loanAccountNo())
        || references.loanId() != null && q.equals(String.valueOf(references.loanId()));
  }

  Metrics metrics() {
    final long within = none + yellow + orange;
    return new Metrics(
        total,
        inOrigination,
        disbursed,
        red,
        new AgingDistribution(none, yellow, orange, red, unknown),
        new TenDayRule(
            CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS,
            within,
            within + red,
            percent(within, within + red)),
        cycleTime(),
        new Rate(ACTION_REQUIRED_DEFINITION, actionRequired, total, percent(actionRequired, total)),
        new ScoreDistribution(preApproved, humanReview, rejected, notScored),
        paused,
        null,
        UNDEFINED);
  }

  RegulatorySummary regulatory() {
    return regulatory.summary();
  }

  List<StageMetrics> stages() {
    final List<StageMetrics> stages = new ArrayList<>(STAGES);
    // reached[k] counts entries at stage k or beyond; disbursed entries reached STAGES + 1.
    final long[] reached = new long[STAGES + 3];
    for (int k = STAGES + 1; k >= 1; k--) {
      reached[k] = reachedExactly[k] + reached[k + 1];
    }
    for (CreditCommercialPortfolioStage stage : CreditCommercialPortfolioStage.values()) {
      final int index = stage.ordinal();
      final int order = stage.order();
      final long previous = order == 1 ? total : reached[order - 1];
      stages.add(
          new StageMetrics(
              stage.name(),
              order,
              stage.displayName(),
              stage.department(),
              stage.sourceStatuses(),
              stageApplications[index],
              stage == CreditCommercialPortfolioStage.DISBURSEMENT ? disbursed : 0,
              stageYellow[index],
              stageOrange[index],
              stageRed[index],
              stageUnknown[index],
              stageBlocked[index],
              reached[order],
              new Rate(
                  CONVERSION_DEFINITION,
                  reached[order],
                  previous,
                  percent(reached[order], previous))));
    }
    return List.copyOf(stages);
  }

  Page<Application> page() {
    final List<Application> ranked = new ArrayList<>(retained);
    ranked.sort(order);
    final List<Application> items =
        criteria.offset() >= ranked.size()
            ? List.of()
            : List.copyOf(ranked.subList(criteria.offset(), ranked.size()));
    return new Page<>(items, Math.toIntExact(total));
  }

  private CycleTime cycleTime() {
    if (cycleDays.isEmpty()) {
      return new CycleTime(
          CYCLE_TIME_BASIS,
          CreditOriginationBoardAssembler.AGING_UNIT,
          null,
          null,
          0,
          unmeasuredCycles);
    }
    final List<Long> sorted = new ArrayList<>(cycleDays);
    sorted.sort(Comparator.naturalOrder());
    final int size = sorted.size();
    final BigDecimal median =
        size % 2 == 1
            ? BigDecimal.valueOf(sorted.get(size / 2)).setScale(2, RoundingMode.HALF_UP)
            : BigDecimal.valueOf(sorted.get(size / 2 - 1) + sorted.get(size / 2))
                .divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
    final long sum = sorted.stream().mapToLong(Long::longValue).sum();
    return new CycleTime(
        CYCLE_TIME_BASIS,
        CreditOriginationBoardAssembler.AGING_UNIT,
        median,
        BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(size), 2, RoundingMode.HALF_UP),
        size,
        unmeasuredCycles);
  }

  static BigDecimal percent(final long numerator, final long denominator) {
    if (denominator == 0) {
      return null;
    }
    return BigDecimal.valueOf(numerator)
        .multiply(HUNDRED)
        .divide(BigDecimal.valueOf(denominator), 2, RoundingMode.HALF_UP);
  }

  /** Validated filters, ordering and paging of one request. */
  record Criteria(
      String q,
      Long officeId,
      Long executiveId,
      Long productId,
      CreditCustomerProfile profile,
      CreditCommercialPortfolioStage stage,
      String aging,
      boolean descending,
      int offset,
      int limit) {}
}
