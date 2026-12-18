/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData.AgingCounts;
import org.apache.fineract.financialpanel.data.FinancialPanelTaskData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Count;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Facets;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.StageCount;

/**
 * Folds the streamed task population into section counters, facets, the filtered total and one
 * page. Only counters and a heap bounded by offset + limit are kept, so a request never holds the
 * whole population, and every count covers the complete authorized population, never a page.
 */
final class FinancialPanelAggregator {

  private final Criteria criteria;
  private final Comparator<FinancialPanelTaskData> order;
  private final PriorityQueue<FinancialPanelTaskData> retained;
  private final Map<FinancialPanelSection, SectionCounter> sections =
      new EnumMap<>(FinancialPanelSection.class);
  private final Map<String, Long> stageFacets = new LinkedHashMap<>();
  private final Map<String, Long> agingFacets = new LinkedHashMap<>();
  private long filtered;

  FinancialPanelAggregator(final Criteria criteria) {
    this.criteria = criteria;
    this.order = order(criteria.descending());
    // Head is the lowest-ranked retained task, evicted first once the heap is full.
    this.retained = new PriorityQueue<>(order.reversed());
    for (FinancialPanelSection section : FinancialPanelSection.values()) {
      sections.put(section, new SectionCounter());
      for (String stage : section.stages()) {
        stageFacets.put(key(section.name(), stage), 0L);
      }
    }
    for (String light :
        List.of(
            FinancialPanelAging.NONE,
            FinancialPanelAging.YELLOW,
            FinancialPanelAging.ORANGE,
            FinancialPanelAging.RED,
            FinancialPanelAging.UNKNOWN,
            FinancialPanelAging.NOT_APPLICABLE)) {
      agingFacets.put(light, 0L);
    }
  }

  /**
   * Total order: tasks with a known inactivity first, by days since the last recorded action
   * (descending by default); then unknown aging; then collection loans without a pending activity.
   * Ties break on section order and then the unique task key.
   */
  static Comparator<FinancialPanelTaskData> order(final boolean descending) {
    final Comparator<Long> days =
        descending ? Comparator.<Long>reverseOrder() : Comparator.<Long>naturalOrder();
    return Comparator.comparingInt(FinancialPanelAggregator::rank)
        .thenComparing(
            (FinancialPanelTaskData task) -> task.aging().daysSinceLastAction(),
            Comparator.nullsLast(days))
        .thenComparingInt(task -> FinancialPanelSection.valueOf(task.section()).ordinal())
        .thenComparing(FinancialPanelTaskData::taskKey);
  }

  private static int rank(final FinancialPanelTaskData task) {
    final String light = task.aging().trafficLight();
    if (FinancialPanelAging.NOT_APPLICABLE.equals(light)) {
      return 2;
    }
    return FinancialPanelAging.UNKNOWN.equals(light) ? 1 : 0;
  }

  void accept(final FinancialPanelTaskData task) {
    if (task == null || !matchesScope(task)) {
      return;
    }
    final FinancialPanelSection section = FinancialPanelSection.valueOf(task.section());
    sections.get(section).accept(task);
    stageFacets.merge(key(task.section(), task.stage().code()), 1L, Long::sum);
    agingFacets.merge(task.aging().trafficLight(), 1L, Long::sum);
    if (!matchesCategory(task)) {
      return;
    }
    filtered++;
    if (criteria.limit() == 0) {
      return;
    }
    retained.add(task);
    if (retained.size() > criteria.offset() + criteria.limit()) {
      retained.poll();
    }
  }

  /** The scope filters: branch, responsible person and free-text search. */
  boolean matchesScope(final FinancialPanelTaskData task) {
    if (criteria.officeId() != null && !criteria.officeId().equals(task.officeId())) {
      return false;
    }
    final var responsible = task.responsible();
    if (criteria.responsibleStaffId() != null
        && (responsible == null || !criteria.responsibleStaffId().equals(responsible.staffId()))) {
      return false;
    }
    if (criteria.responsible() != null
        && (responsible == null
            || !(criteria.responsible().equalsIgnoreCase(trim(responsible.name()))
                || criteria.responsible().equalsIgnoreCase(trim(responsible.department()))))) {
      return false;
    }
    return criteria.q() == null || matchesSearch(task, criteria.q());
  }

  /** The category filters: section, stage and aging. */
  boolean matchesCategory(final FinancialPanelTaskData task) {
    if (criteria.section() != null && !criteria.section().name().equals(task.section())) {
      return false;
    }
    if (criteria.stage() != null && !criteria.stage().equals(task.stage().code())) {
      return false;
    }
    return criteria.aging() == null || criteria.aging().equals(task.aging().trafficLight());
  }

  /**
   * Application ID, prospect reference, customer name or responsible person fragment, or an exact
   * loan account number, loan ID or task key.
   */
  private static boolean matchesSearch(final FinancialPanelTaskData task, final String q) {
    final String needle = q.toLowerCase(Locale.ROOT);
    if (contains(task.applicationId(), needle)
        || contains(task.customerName(), needle)
        || contains(task.references().prospectExternalRef(), needle)
        || task.responsible() != null && contains(task.responsible().name(), needle)) {
      return true;
    }
    final var references = task.references();
    return q.equals(references.loanAccountNo())
        || references.loanId() != null && q.equals(String.valueOf(references.loanId()))
        || q.equalsIgnoreCase(task.taskKey());
  }

  private static boolean contains(final String value, final String needle) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
  }

  private static String trim(final String value) {
    return value == null ? null : value.trim();
  }

  long filtered() {
    return filtered;
  }

  List<FinancialPanelTaskData> page() {
    final List<FinancialPanelTaskData> ranked = new ArrayList<>(retained);
    ranked.sort(order);
    if (criteria.offset() >= ranked.size()) {
      return List.of();
    }
    return List.copyOf(ranked.subList(criteria.offset(), ranked.size()));
  }

  Facets facets() {
    final List<Count> sectionCounts = new ArrayList<>();
    sections.forEach(
        (section, counter) -> sectionCounts.add(new Count(section.name(), counter.population)));
    final List<StageCount> stages = new ArrayList<>();
    stageFacets.forEach(
        (key, count) -> {
          final int split = key.indexOf(':');
          stages.add(new StageCount(key.substring(0, split), key.substring(split + 1), count));
        });
    final List<Count> aging = new ArrayList<>();
    agingFacets.forEach((light, count) -> aging.add(new Count(light, count)));
    return new Facets(List.copyOf(sectionCounts), List.copyOf(stages), List.copyOf(aging));
  }

  SectionCounter section(final FinancialPanelSection section) {
    return sections.get(section);
  }

  private static String key(final String section, final String stage) {
    return section + ":" + stage;
  }

  /** Counters of one section: every task, pending tasks and their aging. */
  static final class SectionCounter {
    long population;
    long pending;
    long none;
    long yellow;
    long orange;
    long red;
    long unknown;

    void accept(final FinancialPanelTaskData task) {
      population++;
      if (task.pendingTask() == null) {
        return;
      }
      pending++;
      switch (task.aging().trafficLight()) {
        case FinancialPanelAging.NONE -> none++;
        case FinancialPanelAging.YELLOW -> yellow++;
        case FinancialPanelAging.ORANGE -> orange++;
        case FinancialPanelAging.RED -> red++;
        default -> unknown++;
      }
    }

    AgingCounts aging() {
      return new AgingCounts(none, yellow, orange, red, unknown);
    }
  }

  /**
   * Validated filters. limit 0 computes counters only (the summary). responsible is compared
   * case-insensitively with the responsible name or department.
   */
  record Criteria(
      FinancialPanelSection section,
      String q,
      String stage,
      String aging,
      Long officeId,
      Long responsibleStaffId,
      String responsible,
      boolean descending,
      int offset,
      int limit) {

    static Criteria summary(final Long officeId) {
      return new Criteria(null, null, null, null, officeId, null, null, true, 0, 0);
    }
  }
}
