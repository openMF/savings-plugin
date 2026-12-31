/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Aging;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ApplicationSync;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.BoardReference;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Executive;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Metrics;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Progress;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.References;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.StageMetrics;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioAggregator.Criteria;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioProjector.Entry;
import org.apache.fineract.infrastructure.core.service.Page;
import org.junit.jupiter.api.Test;

/**
 * The ten applications of the specification's reference mockup. Executive 1 owns Fernando, Laura
 * and Gabriela; executive 2 owns Pedro, Diego and Patricia; executive 3 the rest.
 */
class CreditCommercialPortfolioAggregatorTest {

  private static final List<Entry> MOCKUP =
      List.of(
          entry("SOL-04812", 101L, "COMPLIANCE", 12L, "RED", 1L, null, false),
          entry("SOL-04390", 102L, "APPROVAL", 11L, "RED", 2L, "PRE_APPROVED", true),
          entry("SOL-04477", 103L, "PARAMETRIC_SCORE", 8L, "ORANGE", 3L, null, false),
          entry("SOL-04933", 104L, "FILE_INTEGRATION", 7L, "ORANGE", 2L, "PRE_APPROVED", true),
          entry("SOL-04355", 105L, "LEGAL_INSTRUMENTATION", 6L, "ORANGE", 3L, "PRE_APPROVED", true),
          entry("SOL-05017", 106L, "CREDIT_ANALYSIS", 4L, "YELLOW", 2L, "PRE_APPROVED", false),
          entry("SOL-04512", 107L, "CREDIT_ANALYSIS", 3L, "YELLOW", 1L, "HUMAN_REVIEW", false),
          entry("SOL-04960", 108L, "ONBOARDING", 2L, "YELLOW", 1L, null, false),
          entry("SOL-04250", 109L, "PARAMETRIC_SCORE", 6L, "ORANGE", 3L, "HUMAN_REVIEW", false),
          disbursed("SOL-04301", 110L, 3L, 9L));

  @Test
  void metricsReproduceTheReferenceMockup() {
    final CreditCommercialPortfolioAggregator aggregator = fold(criteria(null, null, 0, 50));
    final Metrics metrics = aggregator.metrics();

    assertEquals(10, metrics.totalApplications());
    assertEquals(9, metrics.inOrigination());
    assertEquals(1, metrics.disbursedInPeriod());
    assertEquals(2, metrics.inactiveOverThreshold());
    assertEquals(3, metrics.aging().yellow());
    assertEquals(4, metrics.aging().orange());
    assertEquals(2, metrics.aging().red());
    assertEquals(7, metrics.tenDayRule().withinThreshold());
    assertEquals(9, metrics.tenDayRule().measured());
    assertEquals(new BigDecimal("77.78"), metrics.tenDayRule().compliancePercent());
    assertEquals(3, metrics.actionRequired().numerator());
    assertEquals(10, metrics.actionRequired().denominator());
    assertEquals(new BigDecimal("30.00"), metrics.actionRequired().percent());
    assertEquals(5, metrics.scoreDistribution().preApproved());
    assertEquals(2, metrics.scoreDistribution().humanReview());
    assertEquals(0, metrics.scoreDistribution().rejected());
    assertEquals(3, metrics.scoreDistribution().notScored());
    assertEquals(new BigDecimal("9.00"), metrics.cycleTime().medianDays());
    assertEquals(1, metrics.cycleTime().measured());
    assertNull(metrics.businessHourSlaCompliance());
    assertEquals("UNDEFINED", metrics.businessHourSlaAvailability());

    final List<StageMetrics> stages = aggregator.stages();
    assertEquals(
        List.of("100.00", "90.00", "88.89", "75.00", "83.33", "60.00", "66.67", "50.00"),
        stages.stream().map(stage -> stage.conversion().percent().toPlainString()).toList());
    assertEquals(
        List.of(10L, 9L, 8L, 6L, 5L, 3L, 2L, 1L),
        stages.stream().map(StageMetrics::reached).toList());
    assertEquals(
        List.of(1L, 1L, 2L, 1L, 2L, 1L, 1L, 0L),
        stages.stream().map(StageMetrics::applications).toList());
    assertEquals(1, stages.get(7).completed());
    assertEquals(1, stages.get(1).red());
    assertEquals(2, stages.get(2).orange());
    assertEquals(
        metrics.inOrigination(), stages.stream().mapToLong(StageMetrics::applications).sum());
    assertEquals(0, stages.stream().mapToLong(StageMetrics::blocked).sum());
    assertEquals(metrics.totalApplications(), aggregator.regulatory().fileIndex().total());
    assertEquals(10, aggregator.regulatory().updatedBureau().typeUnknown());
  }

  /** Acceptance 3: an executive filter keeps only their applications and recalculates metrics. */
  @Test
  void executiveFilterRecalculatesEveryMetric() {
    final CreditCommercialPortfolioAggregator aggregator =
        fold(new Criteria(null, null, 2L, null, null, null, null, true, 0, 50));
    final Metrics metrics = aggregator.metrics();

    assertEquals(3, metrics.totalApplications());
    assertEquals(3, aggregator.regulatory().fileIndex().total());
    assertEquals(1, metrics.inactiveOverThreshold());
    assertEquals(new BigDecimal("66.67"), metrics.tenDayRule().compliancePercent());
    assertEquals(2, metrics.actionRequired().numerator());
    assertEquals(3, metrics.scoreDistribution().preApproved());
    assertEquals(0, metrics.disbursedInPeriod());
    assertNull(metrics.cycleTime().medianDays());
    assertEquals(
        List.of("SOL-04390", "SOL-04933", "SOL-05017"),
        aggregator.page().getPageItems().stream().map(Application::applicationId).toList());
    assertEquals(3, aggregator.page().getTotalFilteredRecords());
    assertEquals(
        List.of(3L, 3L, 3L, 3L, 2L, 1L, 0L, 0L),
        aggregator.stages().stream().map(StageMetrics::reached).toList());
    assertEquals(new BigDecimal("0.00"), aggregator.stages().get(6).conversion().percent());
    assertNull(aggregator.stages().get(7).conversion().percent());
  }

  @Test
  void pagesAreStableAndOrderedByDaysSinceLastAction() {
    assertEquals(
        List.of("SOL-04812", "SOL-04390", "SOL-04477", "SOL-04933"),
        ids(fold(criteria(null, null, 0, 4)).page()));
    // SOL-04355 and SOL-04250 both have six days; the lower loan ID breaks the tie.
    assertEquals(
        List.of("SOL-04355", "SOL-04250", "SOL-05017", "SOL-04512"),
        ids(fold(criteria(null, null, 4, 4)).page()));
    final Page<Application> last = fold(criteria(null, null, 8, 4)).page();
    assertEquals(List.of("SOL-04960", "SOL-04301"), ids(last));
    assertEquals(10, last.getTotalFilteredRecords());
    assertTrue(fold(criteria(null, null, 20, 4)).page().getPageItems().isEmpty());

    final List<String> ascending =
        ids(fold(new Criteria(null, null, null, null, null, null, null, false, 0, 50)).page());
    assertEquals(
        List.of(
            "SOL-04960",
            "SOL-04512",
            "SOL-05017",
            "SOL-04355",
            "SOL-04250",
            "SOL-04933",
            "SOL-04477",
            "SOL-04390",
            "SOL-04812",
            "SOL-04301"),
        ascending);
  }

  @Test
  void unknownAgingSortsAfterMeasuredAndBeforeDisbursed() {
    final List<Entry> entries = new ArrayList<>(MOCKUP);
    entries.add(entry("SOL-UNKNOWN", null, "ONBOARDING", null, "UNKNOWN", 1L, null, false));
    final CreditCommercialPortfolioAggregator aggregator =
        new CreditCommercialPortfolioAggregator(criteria(null, null, 0, 50));
    entries.forEach(aggregator::accept);

    final List<String> ids = ids(aggregator.page());
    assertEquals("SOL-UNKNOWN", ids.get(9));
    assertEquals("SOL-04301", ids.get(10));
    assertEquals(1, aggregator.metrics().aging().unknown());
    // Unknown aging is not measured against the ten-day rule.
    assertEquals(9, aggregator.metrics().tenDayRule().measured());
  }

  @Test
  void stageAgingAndSearchFiltersApplyToMetricsAndPageAlike() {
    final CreditCommercialPortfolioAggregator scoring =
        fold(
            new Criteria(
                null,
                null,
                null,
                null,
                null,
                CreditCommercialPortfolioStage.PARAMETRIC_SCORE,
                null,
                true,
                0,
                50));
    assertEquals(2, scoring.metrics().totalApplications());
    assertEquals(List.of("SOL-04477", "SOL-04250"), ids(scoring.page()));

    final CreditCommercialPortfolioAggregator red =
        fold(new Criteria(null, null, null, null, null, null, "RED", true, 0, 50));
    assertEquals(2, red.metrics().totalApplications());
    assertEquals(new BigDecimal("0.00"), red.metrics().tenDayRule().compliancePercent());

    final CreditCommercialPortfolioAggregator search =
        fold(criteria("customer sol-0451", null, 0, 50));
    assertEquals(List.of("SOL-04512"), ids(search.page()));
    assertEquals(1, search.metrics().totalApplications());
    assertEquals(List.of("SOL-04301"), ids(fold(criteria("110", null, 0, 50)).page()));
    assertEquals(List.of("SOL-04301"), ids(fold(criteria("000000110", null, 0, 50)).page()));

    final CreditCommercialPortfolioAggregator entities =
        fold(
            new Criteria(
                null,
                null,
                null,
                null,
                CreditCustomerProfile.LEGAL_ENTITY,
                null,
                null,
                true,
                0,
                50));
    assertEquals(0, entities.metrics().totalApplications());
    assertNull(entities.metrics().actionRequired().percent());
    assertNull(entities.stages().getFirst().conversion().percent());
    assertEquals(0, fold(criteria(null, 9L, 0, 50)).metrics().totalApplications());
    assertEquals(10, fold(criteria(null, 1L, 0, 50)).metrics().totalApplications());
  }

  @Test
  void cycleTimeUsesTheMedianOfMeasuredDisbursements() {
    final CreditCommercialPortfolioAggregator aggregator =
        new CreditCommercialPortfolioAggregator(criteria(null, null, 0, 50));
    aggregator.accept(disbursed("A", 1L, 1L, 4L));
    aggregator.accept(disbursed("B", 2L, 1L, 9L));
    aggregator.accept(disbursed("C", 3L, 1L, null));

    assertEquals(new BigDecimal("6.50"), aggregator.metrics().cycleTime().medianDays());
    assertEquals(new BigDecimal("6.50"), aggregator.metrics().cycleTime().averageDays());
    assertEquals(2, aggregator.metrics().cycleTime().measured());
    assertEquals(1, aggregator.metrics().cycleTime().unmeasured());
    assertEquals(
        "ONBOARDING_ENTRY_TO_FINERACT_DISBURSEMENT", aggregator.metrics().cycleTime().basis());
  }

  @Test
  void percentIsNullWithoutADenominator() {
    assertNull(CreditCommercialPortfolioAggregator.percent(0, 0));
    assertEquals(new BigDecimal("33.33"), CreditCommercialPortfolioAggregator.percent(1, 3));
  }

  private static CreditCommercialPortfolioAggregator fold(final Criteria criteria) {
    final CreditCommercialPortfolioAggregator aggregator =
        new CreditCommercialPortfolioAggregator(criteria);
    MOCKUP.forEach(aggregator::accept);
    aggregator.accept(null);
    return aggregator;
  }

  private static Criteria criteria(
      final String q, final Long officeId, final int offset, final int limit) {
    return new Criteria(q, officeId, null, null, null, null, null, true, offset, limit);
  }

  private static List<String> ids(final Page<Application> page) {
    return page.getPageItems().stream().map(Application::applicationId).toList();
  }

  private static Entry entry(
      final String applicationId,
      final Long loanId,
      final String stage,
      final Long days,
      final String light,
      final Long executiveId,
      final String outcome,
      final boolean actionRequired) {
    final CreditCommercialPortfolioStage commercial = CreditCommercialPortfolioStage.valueOf(stage);
    return new Entry(
        application(applicationId, loanId, commercial, "CURRENT", days, light, executiveId),
        commercial,
        false,
        commercial.order(),
        actionRequired || commercial == CreditCommercialPortfolioStage.FILE_INTEGRATION,
        null,
        outcome,
        false);
  }

  private static Entry disbursed(
      final String applicationId, final Long loanId, final Long executiveId, final Long cycle) {
    return new Entry(
        application(
            applicationId,
            loanId,
            CreditCommercialPortfolioStage.DISBURSEMENT,
            "COMPLETED",
            1L,
            "NOT_APPLICABLE",
            executiveId),
        CreditCommercialPortfolioStage.DISBURSEMENT,
        true,
        CreditCommercialPortfolioStage.COUNT + 1,
        false,
        cycle,
        "PRE_APPROVED",
        false);
  }

  private static Application application(
      final String applicationId,
      final Long loanId,
      final CreditCommercialPortfolioStage stage,
      final String status,
      final Long days,
      final String light,
      final Long executiveId) {
    return new Application(
        applicationId,
        new References(null, loanId, loanId, loanId == null ? null : String.format("%09d", loanId)),
        new BoardReference("CREDIT_APPLICATION", String.valueOf(loanId), "/board"),
        "Customer " + applicationId,
        1L,
        "Simple credit",
        "NATURAL_PERSON",
        1L,
        "Head Office",
        new Executive(executiveId, "Executive " + executiveId, "m_loan.loan_officer_id"),
        null,
        stage.name(),
        stage.order(),
        status,
        null,
        stage.department(),
        null,
        new Progress(stage.order() - 1, 8, List.of()),
        null,
        new Aging(null, null, days, light, null, null, null, null),
        List.of(),
        CreditCommercialPortfolioRegulatoryCounterTest.UNKNOWN_APPLICATION,
        CreditCommercialPortfolioRegulatoryCounterTest.UNKNOWN_RULES,
        CreditCommercialPortfolioRegulatoryCounterTest.UNKNOWN_FILE,
        new ApplicationSync("AVAILABLE", null));
  }
}
