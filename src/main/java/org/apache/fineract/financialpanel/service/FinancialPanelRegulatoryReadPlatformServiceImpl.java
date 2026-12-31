/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditEvent;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFile;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CreditFileSources;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelReader.CrmCreditFile;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.C0441Report;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.CnbvTotals;
import org.apache.fineract.financialpanel.data.FinancialPanelSourceData;
import org.apache.fineract.financialpanel.exception.FinancialPanelFileNotFoundException;
import org.apache.fineract.financialpanel.service.FinancialPanelValidation.TaskKey;
import org.apache.fineract.financialpanel.service.FinancialPanelValidation.ValidatedFiles;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.C0441Submission;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.CnbvRequest;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Deadline;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Fulfilment;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Reading;
import org.apache.fineract.financialpanel.service.RegulatoryFileCounter.C0441Totals;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.ConsultationCategory;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog.CreditConsultations;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FinancialPanelRegulatoryReadPlatformServiceImpl
    implements FinancialPanelRegulatoryReadPlatformService {

  static final String AVAILABLE = "AVAILABLE";
  static final String UNAVAILABLE = "UNAVAILABLE";
  static final String EVIDENCE_SOURCE = "REGULATORY_EVIDENCE";

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationPanelReader files;
  private final EnrollmentFileAccessLog accessLog;
  private final ObjectProvider<RegulatoryEvidenceReader> evidenceReaders;

  @Override
  public FinancialPanelRegulatorySummaryData summary(final Long officeId, final String period) {
    final AppUser user = context.authenticatedUser();
    final FinancialPanelAccess access = authorize(user);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final RegulatoryQuarter quarter =
        FinancialPanelValidation.regulatorySummary(officeId, period, businessDate);
    final String officeHierarchy = FinancialPanelAccess.hierarchy(user);
    FinancialPanelAccess.requireOffice(jdbcTemplate, officeId, officeHierarchy);

    final Reading<CnbvRequest> requests =
        access.audit() ? read(RegulatoryEvidenceReader::findCnbvRequests) : null;
    final Reading<Deadline> deadlines = read(RegulatoryEvidenceReader::findDeadlines);
    final Reading<C0441Submission> receipts = read(RegulatoryEvidenceReader::findC0441Submissions);

    final RegulatoryFileCounter counter = new RegulatoryFileCounter(quarter);
    final Cnbv cnbv =
        new Cnbv(
            requests,
            access.audit()
                ? accessLog.countCreditConsultations(ConsultationCategory.CNBV)
                : List.of());
    final CreditFileSources sources =
        files.streamCreditFiles(
            officeHierarchy,
            officeId,
            businessDate,
            file -> {
              counter.accept(file);
              cnbv.accept(file);
            });

    final C0441Totals c0441 = counter.c0441();
    final List<FinancialPanelSourceData> status = new ArrayList<>(crm(sources));
    if (access.audit()) {
      status.add(evidence("CNBV_REQUESTS", requests));
    }
    status.add(evidence("DEADLINES_R1_R6", deadlines));
    status.add(evidence("C0441_SUBMISSIONS", receipts));
    return new FinancialPanelRegulatorySummaryData(
        businessDate,
        now(),
        officeId,
        populationComplete(sources),
        counter.files(),
        counter.byCreditStatus(),
        counter.completeness(),
        counter.retention(),
        counter.certification(),
        access.audit()
            ? cnbv.totals(businessDate)
            : new CnbvTotals(false, null, null, null, null, null, null, null, null),
        RegulatoryDeadlines.deadlines(items(deadlines), businessDate),
        new C0441Report(
            quarter.toString(),
            quarter.from(),
            quarter.to(),
            RegulatoryQuarter.FIRST_C0441.from(),
            c0441.applicable(),
            c0441.complete(),
            c0441.incomplete(),
            c0441.dataUnknown(),
            c0441.applicabilityUnknown(),
            c0441.eventDateUnknown(),
            RegulatoryDeadlines.submission(quarter, items(receipts), businessDate),
            RegulatoryDeadlines.submissions(items(receipts), businessDate)),
        List.copyOf(status));
  }

  @Override
  public FinancialPanelRegulatoryFilesData files(
      final FinancialPanelRegulatoryFilesRequest request) {
    final AppUser user = context.authenticatedUser();
    authorize(user);
    final ValidatedFiles validated = FinancialPanelValidation.files(request);
    final String officeHierarchy = FinancialPanelAccess.hierarchy(user);
    final Long officeId = validated.criteria().officeId();
    FinancialPanelAccess.requireOffice(jdbcTemplate, officeId, officeHierarchy);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();

    final RegulatoryFileSelector selector = new RegulatoryFileSelector(validated.criteria());
    final CreditFileSources sources =
        files.streamCreditFiles(officeHierarchy, officeId, businessDate, selector::accept);
    return new FinancialPanelRegulatoryFilesData(
        businessDate,
        now(),
        validated.filters(),
        populationComplete(sources),
        selector.filtered(),
        selector.facets(),
        selector.page(),
        crm(sources));
  }

  @Override
  public CreditRegulatoryFileData file(final String fileKey) {
    final AppUser user = context.authenticatedUser();
    authorize(user);
    final TaskKey key = FinancialPanelValidation.fileKey(fileKey);
    final String officeHierarchy = FinancialPanelAccess.hierarchy(user);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final CreditFile file;
    if (key.type() == TaskKey.Type.LOAN) {
      file = files.readCreditFile(officeHierarchy, key.id(), businessDate);
    } else {
      final CrmCreditFile found =
          files.readCrmCreditFile(officeHierarchy, key.applicationId(), businessDate);
      final String status = found.sync().status();
      if (found.file() == null && !AVAILABLE.equals(status) && !"MISSING".equals(status)) {
        throw new PlatformServiceUnavailableException(
            "error.msg.financial.panel.crm.unavailable",
            "The Twenty CRM projection is unavailable or older than one minute, so the"
                + " Opportunity cannot be verified.",
            key.applicationId());
      }
      file = found.file();
    }
    if (file == null) {
      // Office scoping makes an invisible file indistinguishable from an absent one.
      throw new FinancialPanelFileNotFoundException(key.value());
    }
    return file.data().withCreditEvent(file.creditEvents().getFirst());
  }

  /** The files are credits: the panel and READ_LOAN; requests of the CNBV also need READ_AUDIT. */
  private static FinancialPanelAccess authorize(final AppUser user) {
    final FinancialPanelAccess access = FinancialPanelAccess.of(user);
    if (!access.loans()) {
      throw new NoAuthorizationException("User has no authority to read loans");
    }
    return access;
  }

  /** Null when no adapter is deployed or its source cannot answer. */
  private <T> Reading<T> read(final BiFunction<RegulatoryEvidenceReader, String, Reading<T>> call) {
    final RegulatoryEvidenceReader reader = evidenceReaders.getIfAvailable();
    final var tenant = ThreadLocalContextUtil.getTenant();
    if (reader == null || tenant == null) {
      return null;
    }
    try {
      return call.apply(reader, tenant.getTenantIdentifier());
    } catch (RegulatoryEvidenceReader.UnavailableException e) {
      return null;
    }
  }

  private static <T> List<T> items(final Reading<T> reading) {
    return reading == null ? null : reading.items();
  }

  private static List<FinancialPanelSourceData> crm(final CreditFileSources sources) {
    return List.of(
        FinancialPanelPopulationReader.crm("CREDIT_PIPELINE", sources.pipeline()),
        FinancialPanelPopulationReader.crm("CREDIT_FILES", sources.history()),
        FinancialPanelReadPlatformServiceImpl.mifos());
  }

  private static FinancialPanelSourceData evidence(final String scope, final Reading<?> reading) {
    return new FinancialPanelSourceData(
        EVIDENCE_SOURCE,
        scope,
        reading == null ? UNAVAILABLE : AVAILABLE,
        reading == null || reading.observedAt() == null
            ? null
            : reading.observedAt().atOffset(ZoneOffset.UTC),
        null,
        null);
  }

  private static boolean populationComplete(final CreditFileSources sources) {
    return current(sources.pipeline()) && current(sources.history());
  }

  private static boolean current(final CreditOriginationSyncData sync) {
    return AVAILABLE.equals(sync.status()) && sync.staleCount() == 0;
  }

  private static OffsetDateTime now() {
    return OffsetDateTime.now(ZoneOffset.UTC);
  }

  /** Keeps the requests and logged consultations of the files that the user may see. */
  private static final class Cnbv {

    private final boolean available;
    private final Map<String, List<CnbvRequest>> pendingMatch = new HashMap<>();
    private final Map<Long, Long> consultationsByLoan = new HashMap<>();
    private final Map<String, Long> consultationsByApplication = new HashMap<>();
    private final Map<String, CnbvRequest> visible = new LinkedHashMap<>();
    private long consultations;

    Cnbv(final Reading<CnbvRequest> requests, final List<CreditConsultations> logged) {
      available = requests != null;
      if (available) {
        for (CnbvRequest request : requests.items()) {
          if (request != null
              && StringUtils.isNoneBlank(request.reference(), request.applicationId())) {
            pendingMatch
                .computeIfAbsent(request.applicationId(), id -> new ArrayList<>())
                .add(request);
          }
        }
      }
      for (CreditConsultations item : logged) {
        if (item.loanId() != null) {
          consultationsByLoan.merge(item.loanId(), item.count(), Long::sum);
        } else {
          consultationsByApplication.merge(item.applicationId(), item.count(), Long::sum);
        }
      }
    }

    void accept(final CreditFile file) {
      if (file.data().loanId() != null) {
        consultations += taken(consultationsByLoan.remove(file.data().loanId()));
      }
      for (CreditEvent event : file.creditEvents()) {
        if (event.applicationId() == null) {
          continue;
        }
        consultations += taken(consultationsByApplication.remove(event.applicationId()));
        final List<CnbvRequest> matched = pendingMatch.remove(event.applicationId());
        if (matched != null) {
          matched.forEach(request -> visible.putIfAbsent(request.reference(), request));
        }
      }
    }

    private static long taken(final Long count) {
      return count == null ? 0 : count;
    }

    CnbvTotals totals(final LocalDate businessDate) {
      if (!available) {
        return new CnbvTotals(true, UNAVAILABLE, null, null, null, null, null, null, consultations);
      }
      long fulfilled = 0;
      long onTime = 0;
      long overdue = 0;
      long withoutDeadline = 0;
      for (CnbvRequest request : visible.values()) {
        final LocalDate on = Fulfilment.provenOn(request.fulfilment(), businessDate);
        final LocalDate dueOn = request.dueOn();
        withoutDeadline += dueOn == null ? 1 : 0;
        if (on != null) {
          fulfilled++;
          onTime += dueOn != null && !on.isAfter(dueOn) ? 1 : 0;
        } else {
          overdue += dueOn != null && businessDate.isAfter(dueOn) ? 1 : 0;
        }
      }
      return new CnbvTotals(
          true,
          AVAILABLE,
          (long) visible.size(),
          fulfilled,
          onTime,
          visible.size() - fulfilled,
          overdue,
          withoutDeadline,
          consultations);
    }
  }
}
