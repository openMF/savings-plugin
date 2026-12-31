/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditEvent;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFile;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData.Facets;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Count;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;

/**
 * Filters, counts and sorts the stream of credit files. As in {@link FinancialPanelAggregator},
 * only counters and a heap bounded by offset + limit are kept in memory.
 */
final class RegulatoryFileSelector {

  private final Criteria criteria;
  private final Comparator<CreditRegulatoryFileData> order;
  private final PriorityQueue<CreditRegulatoryFileData> retained;
  private final Map<String, Long> creditStatus = facet(CreditStatus.values());
  private final Map<String, Long> completeness = facet(FileIndexStatus.values());
  private final Map<String, Long> certification = facet(CertificationStatus.values());
  private final Map<String, Long> retentionStatus = facet(RetentionStatus.values());
  private final Map<String, Long> legalHold = facet(LegalHold.values());
  private final Map<String, Long> c0441 = facet(C0441Filter.values());
  private long filtered;

  RegulatoryFileSelector(final Criteria criteria) {
    this.criteria = criteria;
    this.order = criteria.order().comparator(criteria.descending());
    this.retained = new PriorityQueue<>(order.reversed());
  }

  void accept(final CreditFile file) {
    if (criteria.q() != null && !matchesSearch(file.data(), criteria.q())) {
      return;
    }
    final CreditEvent event = event(file);
    if (event == null) {
      return;
    }
    final CreditRegulatoryFileData data = file.data().withCreditEvent(event);
    creditStatus.merge(data.creditStatus().name(), 1L, Long::sum);
    completeness.merge(data.fileIndex().status().name(), 1L, Long::sum);
    certification.merge(data.certification().status().name(), 1L, Long::sum);
    retentionStatus.merge(data.retention().status().name(), 1L, Long::sum);
    legalHold.merge(LegalHold.of(data).name(), 1L, Long::sum);
    Stream.of(C0441Filter.values())
        .filter(value -> value.matches(event))
        .forEach(value -> c0441.merge(value.name(), 1L, Long::sum));
    if (!criteria.matches(data)) {
      return;
    }
    filtered++;
    retained.add(data);
    if (retained.size() > criteria.offset() + criteria.limit()) {
      retained.poll();
    }
  }

  /** The event of the selected quarter, else the latest application's; null leaves the file out. */
  private CreditEvent event(final CreditFile file) {
    return criteria.quarter() == null
        ? file.creditEvents().getFirst()
        : file.creditEvents().stream()
            .filter(event -> criteria.quarter().contains(event.occurredOn()))
            .findFirst()
            .orElse(null);
  }

  private static boolean matchesSearch(final CreditRegulatoryFileData file, final String q) {
    final String needle = q.toLowerCase(Locale.ROOT);
    return contains(file.applicationId(), needle)
        || contains(file.customerName(), needle)
        || q.equals(file.loanAccountNo())
        || file.loanId() != null && q.equals(String.valueOf(file.loanId()));
  }

  private static boolean contains(final String value, final String needle) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
  }

  long filtered() {
    return filtered;
  }

  List<CreditRegulatoryFileData> page() {
    final List<CreditRegulatoryFileData> ranked = new ArrayList<>(retained);
    ranked.sort(order);
    return criteria.offset() >= ranked.size()
        ? List.of()
        : List.copyOf(ranked.subList(criteria.offset(), ranked.size()));
  }

  Facets facets() {
    return new Facets(
        counts(creditStatus),
        counts(completeness),
        counts(certification),
        counts(retentionStatus),
        counts(legalHold),
        counts(c0441));
  }

  private static Map<String, Long> facet(final Enum<?>[] values) {
    final Map<String, Long> facet = new LinkedHashMap<>();
    for (Enum<?> value : values) {
      facet.put(value.name(), 0L);
    }
    return facet;
  }

  private static List<Count> counts(final Map<String, Long> facet) {
    return facet.entrySet().stream()
        .map(entry -> new Count(entry.getKey(), entry.getValue()))
        .toList();
  }

  enum LegalHold {
    YES,
    NO,
    UNKNOWN;

    static LegalHold of(final CreditRegulatoryFileData file) {
      final Boolean hold = file.retention().legalHold();
      return hold == null ? UNKNOWN : hold ? YES : NO;
    }
  }

  /** The C-0441 statuses, and APPLICABLE for every credit that needs the data. */
  enum C0441Filter {
    APPLICABLE,
    COMPLETE,
    INCOMPLETE,
    NOT_APPLICABLE,
    UNKNOWN;

    boolean matches(final CreditEvent event) {
      return this == APPLICABLE
          ? Boolean.TRUE.equals(event.applicable())
          : name().equals(event.status().name());
    }
  }

  /** What the list can be sorted by. A file without the value sorts last in both directions. */
  enum Order {
    RETAIN_UNTIL("retainUntil", file -> file.retention().retainUntil()),
    TERMINATED_ON("terminatedOn", file -> file.retention().terminatedOn()),
    CUSTOMER_NAME("customerName", file -> lower(file.customerName())),
    APPLICATION_ID("applicationId", file -> lower(file.applicationId()));

    private final String parameter;
    private final Function<CreditRegulatoryFileData, Comparable<?>> value;

    Order(final String parameter, final Function<CreditRegulatoryFileData, Comparable<?>> value) {
      this.parameter = parameter;
      this.value = value;
    }

    static Order of(final String parameter) {
      return Stream.of(values())
          .filter(order -> order.parameter.equals(parameter))
          .findFirst()
          .orElse(null);
    }

    String parameter() {
      return parameter;
    }

    @SuppressWarnings("unchecked")
    Comparator<CreditRegulatoryFileData> comparator(final boolean descending) {
      final Comparator<Comparable<Object>> natural =
          descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
      return Comparator.comparing(
              (CreditRegulatoryFileData file) -> (Comparable<Object>) value.apply(file),
              Comparator.nullsLast(natural))
          .thenComparing(CreditRegulatoryFileData::fileKey);
    }

    private static String lower(final String value) {
      return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
  }

  record Criteria(
      String q,
      Long officeId,
      RegulatoryQuarter quarter,
      CreditStatus creditStatus,
      FileIndexStatus completeness,
      CertificationStatus certification,
      RetentionStatus retentionStatus,
      LegalHold legalHold,
      C0441Filter c0441,
      Order order,
      boolean descending,
      int offset,
      int limit) {

    private boolean matches(final CreditRegulatoryFileData file) {
      return (creditStatus == null || creditStatus == file.creditStatus())
          && (completeness == null || completeness == file.fileIndex().status())
          && (certification == null || certification == file.certification().status())
          && (retentionStatus == null || retentionStatus == file.retention().status())
          && (legalHold == null || legalHold == LegalHold.of(file))
          && (c0441 == null || c0441.matches(file.creditEvent()));
    }
  }
}
