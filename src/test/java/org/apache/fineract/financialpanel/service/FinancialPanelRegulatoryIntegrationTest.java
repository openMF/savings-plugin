/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.DeletionBlock;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelTestSupport;
import org.apache.fineract.creditapplication.service.CreditOriginationPanelTestSupport.Snapshots;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.C0441Evidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.CertificateEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.CertificateStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.FileIndexEntry;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.RetentionEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.TenantScope;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.CnbvTotals;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.DeadlineStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatorySummaryData.SubmissionStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.Count;
import org.apache.fineract.financialpanel.exception.FinancialPanelFileNotFoundException;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.C0441Submission;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.CnbvRequest;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Fulfilment;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Reading;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader.Recipient;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The regulatory state of every credit file, historical ones included (WEB-1841). */
@Testcontainers
class FinancialPanelRegulatoryIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final Set<String> ALL = Set.of("FINANCIAL_PANEL", "LOAN", "AUDIT");
  private static final CreditCustomerProfile ENTITY = CreditCustomerProfile.LEGAL_ENTITY;
  private static final CreditCustomerProfile PERSON = CreditCustomerProfile.NATURAL_PERSON;
  private static final LocalDate TODAY = LocalDate.of(2028, 5, 10);
  private static final LocalDate LONG_AGO = LocalDate.of(2016, 1, 10);

  private static JdbcTemplate jdbc;
  private NamedParameterJdbcTemplate named;
  private CreditOriginationProjectionReader crm;
  private FineractPlatformTenant previousTenant;

  @BeforeAll
  static void createSchema() {
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    CreditOriginationPanelTestSupport.createOriginationSchema(jdbc);
  }

  /**
   * The user of '.1.' sees offices 1 and 3, never 2. Clients 10 (company) and 11 (person, office 3)
   * are visible and client 20 is not.
   */
  @BeforeEach
  void seed() {
    CreditOriginationPanelTestSupport.truncate(jdbc);
    CreditOriginationPanelTestSupport.businessDate(TODAY);
    named = new NamedParameterJdbcTemplate(jdbc);
    previousTenant = CreditOriginationPanelTestSupport.bindTenant();
    jdbc.update(
        "INSERT INTO m_office VALUES (1, '.1.', 'Head office'), (2, '.2.', 'Other'),"
            + " (3, '.1.3.', 'North')");
    jdbc.update("INSERT INTO m_product_loan VALUES (1, 'Simple credit')");
    jdbc.update(
        "INSERT INTO m_client VALUES (10, 1, NULL, 300, DATE '2015-01-01', 'Acme', 2),"
            + " (11, 3, NULL, 300, DATE '2015-01-01', 'Roberto Medina', 1),"
            + " (20, 2, NULL, 300, DATE '2015-01-01', 'Hidden', 2)");
    // Settled credits.
    loan(100, 11, 600, "2026-01-15", "2026-12-15");
    loan(101, 11, 600, "2015-01-10", LONG_AGO.toString());
    loan(102, 11, 600, "2015-01-10", LONG_AGO.toString());
    loan(103, 11, 600, "2015-01-10", LONG_AGO.toString());
    loan(104, 11, 600, "2015-01-10", null);
    // Credits with a credit event around 2028-Q1.
    loan(105, 10, 300, "2028-01-10", null);
    loan(106, 10, 300, "2028-03-31", null);
    loan(107, 10, 300, "2026-05-04", null);
    loan(108, 11, 300, "2028-02-02", null);
    loan(109, 11, 300, "2028-02-03", null);
    loan(110, 10, 300, "2028-02-04", null);
    // Without a credit.
    loan(111, 11, 500, null, "2027-01-01");
    loan(112, 11, 500, null, "2027-01-01");
    loan(113, 10, 200, null, null);
    loan(114, 10, 100, null, null);
    // Another branch.
    loan(200, 20, 600, "2026-01-15", "2026-12-15");

    crm = mock(CreditOriginationProjectionReader.class);
    pipeline(
        won("SOL-113", 10L, 113L, ENTITY, commercial(LocalDate.of(2028, 3, 1), true)),
        snapshot("SOL-114", PipelineStatus.SCORE_EVALUATION, 10L, 114L, ENTITY, null),
        prospect("SOL-WON", PipelineStatus.WON, 3L, null),
        prospect("SOL-HIDDEN", PipelineStatus.WON, 2L, null));
    history(
        won("SOL-100", 11L, 100L, PERSON, complete(false, null)),
        won("SOL-101", 11L, 101L, PERSON, complete(true, ExtensionReason.LITIGATION)),
        won("SOL-102", 11L, 102L, PERSON, complete(false, null)),
        // Names another client, so it never describes loan 103.
        won("SOL-BAD", 10L, 103L, ENTITY, complete(false, null)),
        won("SOL-105", 10L, 105L, ENTITY, commercial(null, true)),
        won("SOL-106", 10L, 106L, ENTITY, commercial(null, false)),
        won("SOL-107-NEW", 10L, 107L, ENTITY, at("2026-05-01T10:00:00Z", commercial(null, true))),
        won(
            "SOL-107",
            10L,
            107L,
            ENTITY,
            at("2028-02-01T10:00:00Z", restructuring(commercial(LocalDate.of(2028, 2, 10), true)))),
        won("SOL-108", 11L, 108L, PERSON, commercial(null, true)),
        won(
            "SOL-109",
            11L,
            109L,
            CreditCustomerProfile.SOLE_PROPRIETORSHIP,
            commercial(null, true)),
        snapshot(
            "SOL-112",
            PipelineStatus.LOST,
            11L,
            112L,
            PERSON,
            evidence(null, null, new RetentionEvidence(null, true, ExtensionReason.AUDIT), null)),
        won("SOL-200", 20L, 200L, ENTITY, complete(false, null)),
        prospect("SOL-LOST", PipelineStatus.LOST, 1L, null),
        prospect(
            "SOL-LOST-HELD",
            PipelineStatus.LOST,
            1L,
            evidence(null, null, new RetentionEvidence(null, true, null), null)));
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  // --- Population ------------------------------------------------------------------------------

  @Test
  void historicalWonSettledAndHeldFilesAreListedAndNothingElse() {
    final FinancialPanelRegulatoryFilesData files = files(request -> {});

    assertEquals(
        Set.of(
            "LOAN-100",
            "LOAN-101",
            "LOAN-102",
            "LOAN-103",
            "LOAN-104",
            "LOAN-105",
            "LOAN-106",
            "LOAN-107",
            "LOAN-108",
            "LOAN-109",
            "LOAN-110",
            "LOAN-112",
            "LOAN-113",
            "LOAN-114",
            "CRM-SOL-WON",
            "CRM-SOL-LOST-HELD"),
        keys(files.pageItems()));
    assertEquals(16, files.totalFilteredRecords());
    assertTrue(files.populationComplete());
    assertEquals(CreditStatus.SETTLED, file(files, "LOAN-100").creditStatus());
    assertEquals(CreditStatus.ACTIVE, file(files, "LOAN-105").creditStatus());
    assertEquals(CreditStatus.WON, file(files, "LOAN-113").creditStatus());
    assertEquals(CreditStatus.IN_ORIGINATION, file(files, "LOAN-114").creditStatus());
    assertEquals(CreditStatus.WON, file(files, "CRM-SOL-WON").creditStatus());
    assertEquals(CreditStatus.NOT_GRANTED, file(files, "LOAN-112").creditStatus());
    assertEquals("North", file(files, "CRM-SOL-WON").officeName());
    // An Opportunity of another client never describes the loan it names.
    assertNull(file(files, "LOAN-103").applicationId());
    assertEquals("MISSING", file(files, "LOAN-103").crmStatus());
    // The application submitted last describes a loan with two.
    assertEquals("SOL-107", file(files, "LOAN-107").applicationId());
    assertEquals(
        Instant.parse("2026-01-15T18:10:00Z"),
        file(files, "LOAN-100").opportunityStatusOn().toInstant());
  }

  @Test
  void everyFileHasTheResultOfItsOwnBoard() {
    final Map<Long, Snapshot> byLoan =
        Stream.concat(crm.findCreditPipeline(null).stream(), crm.findCreditFiles(null).stream())
            .filter(snapshot -> snapshot.linkedLoanId() != null)
            .collect(
                Collectors.toMap(Snapshot::linkedLoanId, item -> item, (first, second) -> second));
    when(crm.findByLoan(any(), any(), any()))
        .thenAnswer(call -> Optional.ofNullable(byLoan.get(call.<Long>getArgument(2))));
    // A renewal whose own bureau query was published here, and an older credit it closed.
    jdbc.update(
        "INSERT INTO m_credit_origination_stage_event (loan_id, client_id, stage_code, new_status,"
            + " occurred_on_utc, source, event_key) VALUES"
            + " (106, 10, 'APPROVAL', 'COMPLETED', TIMESTAMP '2028-03-20 10:00:00', 'test', 'a'),"
            + " (113, 10, 'APPROVAL', 'REJECTED', TIMESTAMP '2028-03-20 10:00:00', 'test', 'b')");
    jdbc.update("UPDATE m_loan SET is_topup = TRUE WHERE id = 106");
    jdbc.update("INSERT INTO m_loan_topup (loan_id, closure_loan_id) VALUES (106, 105)");

    int compared = 0;
    for (CreditRegulatoryFileData file : files(request -> {}).pageItems()) {
      if (file.loanId() == null) {
        continue;
      }
      final CreditOriginationBoardData board =
          CreditOriginationPanelTestSupport.board(named, user(".1.", ALL), crm, file.loanId());
      assertEquals(board.fileIndexSummary(), file.fileIndex(), file.fileKey());
      assertEquals(board.regulatory().retention(), file.retention(), file.fileKey());
      assertEquals(board.regulatory().c0441().status(), file.creditEvent().status());
      assertEquals(board.regulatory().c0441().reason(), file.creditEvent().reason());
      assertEquals(board.applicationId(), file.applicationId());
      assertEquals(board.customerProfile(), file.customerProfile());
      assertEquals(
          file, service(".1.", ALL).file(file.fileKey()), "The detail differs from the list");
      compared++;
    }
    assertEquals(14, compared);
  }

  @Test
  void aLongHistoryIsReadInBatchesWithOneCallToTheCrm() {
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code,"
            + " submittedon_date, disbursedon_date, closedon_date, account_no)"
            + " SELECT 1000 + n, 11, 1, 600, 'MXN', DATE '2020-01-01', DATE '2020-01-02',"
            + " DATE '2020-01-01' + n, LPAD((1000 + n)::text, 9, '0')"
            + " FROM generate_series(1, 1234) n");

    final FinancialPanelRegulatoryFilesData page =
        files(
            request -> {
              request.setCreditStatus("SETTLED");
              request.setOrderBy("terminatedOn");
              request.setSortOrder("DESC");
              request.setOffset(1000);
              request.setLimit(200);
            });

    assertEquals(1239, page.totalFilteredRecords());
    assertEquals(200, page.pageItems().size());
    assertEquals(200, keys(page.pageItems()).size());
    assertEquals(1239, count(page.facets().creditStatus(), "SETTLED"));
    // The loan without a termination date is the last one, in either direction.
    final List<CreditRegulatoryFileData> last =
        files(
                request -> {
                  request.setCreditStatus("SETTLED");
                  request.setOrderBy("terminatedOn");
                  request.setOffset(1238);
                })
            .pageItems();
    assertEquals(Set.of("LOAN-104"), keys(last));
    verify(crm, times(2)).findCreditPipeline(any());
    verify(crm, times(2)).findCreditFiles(any());
    verify(crm, never()).findByLoan(any(), any(), any());
    verify(crm, never()).findByApplicationId(any(), any());
  }

  @Test
  void aBranchATenantAndAHierarchyOnlySeeTheirOwnFiles() {
    assertEquals(
        Set.of(3L),
        files(request -> request.setOfficeId(3L)).pageItems().stream()
            .map(CreditRegulatoryFileData::officeId)
            .collect(Collectors.toSet()));
    assertEquals(
        Set.of("LOAN-200", "CRM-SOL-HIDDEN"),
        keys(service(".2.", ALL).files(new FinancialPanelRegulatoryFilesRequest()).pageItems()));
    assertThrows(NoAuthorizationException.class, () -> files(request -> request.setOfficeId(2L)));
    assertThrows(NoAuthorizationException.class, () -> service(".1.", ALL).summary(2L, null));
    for (String key : List.of("LOAN-200", "LOAN-987654", "CRM-SOL-HIDDEN")) {
      when(crm.findByApplicationId(any(), eq("SOL-HIDDEN")))
          .thenReturn(Optional.of(prospect("SOL-HIDDEN", PipelineStatus.WON, 2L, null)));
      assertThrows(
          FinancialPanelFileNotFoundException.class, () -> service(".1.", ALL).file(key), key);
    }

    // A snapshot of another tenant is not evidence of this one.
    pipeline();
    history(
        CreditOriginationPanelTestSupport.snapshot("SOL-100", PipelineStatus.WON)
            .linked(11L, 100L)
            .tenant(new TenantScope("tenant-b"))
            .application(complete(false, null))
            .build());
    assertNull(file(files(request -> {}), "LOAN-100").applicationId());
  }

  // --- Totals ----------------------------------------------------------------------------------

  @Test
  void retentionTotalsNeverEndAPeriodThatAHoldOrMissingEvidenceKeepsOpen() {
    final var files = files(request -> {});
    assertRetention(files, "LOAN-100", RetentionStatus.ACTIVE, DeletionBlock.RETENTION_ACTIVE);
    assertEquals(LocalDate.of(2036, 12, 15), file(files, "LOAN-100").retention().retainUntil());
    assertRetention(files, "LOAN-101", RetentionStatus.ACTIVE, DeletionBlock.LEGAL_HOLD);
    assertEquals(ExtensionReason.LITIGATION, file(files, "LOAN-101").retention().extensionReason());
    assertRetention(files, "LOAN-102", RetentionStatus.PERIOD_ENDED, null);
    assertRetention(files, "LOAN-103", RetentionStatus.UNKNOWN, DeletionBlock.LEGAL_HOLD_UNKNOWN);
    assertRetention(files, "LOAN-104", RetentionStatus.UNKNOWN, DeletionBlock.RETENTION_UNKNOWN);
    assertRetention(
        files, "LOAN-105", RetentionStatus.NOT_STARTED, DeletionBlock.OBLIGATIONS_NOT_TERMINATED);

    final var totals = summary().retention();
    assertEquals(2, totals.active());
    assertEquals(1, totals.periodEnded());
    assertEquals(2, totals.unknown());
    assertEquals(11, totals.notStarted());
    assertEquals(3, totals.legalHold());
    assertEquals(3, totals.extended());
    assertEquals(11, totals.legalHoldUnknown());
  }

  @Test
  void completenessAndCertificatesAreCountedOverEveryFile() {
    final FinancialPanelRegulatorySummaryData summary = summary();

    assertEquals(16, summary.files());
    assertEquals(16, summary.completeness().total());
    assertEquals(3, summary.completeness().complete());
    // The files without an index are unknown, not incomplete.
    assertEquals(13, summary.completeness().unknown());
    assertEquals(0, summary.completeness().incomplete());
    assertEquals(
        List.of(
            new Count("IN_ORIGINATION", 1),
            new Count("WON", 2),
            new Count("ACTIVE", 6),
            new Count("SETTLED", 5),
            new Count("OVERPAID", 0),
            new Count("WRITTEN_OFF", 0),
            new Count("RESCHEDULED", 0),
            new Count("NOT_GRANTED", 2)),
        summary.filesByCreditStatus());
    // Per file: the contract without a certificate, the committee decision not reported.
    assertEquals(3, summary.certification().missing());
    assertEquals(3, summary.certification().unknown());
    assertEquals(3, summary.certification().notApplicable());
    assertTrue(summary.certification().certified() > 0);
    assertEquals(13, summary.certification().filesWithoutIndex());
  }

  @Test
  void withoutACrmNothingIsReportedAsZero() {
    final FinancialPanelRegulatorySummaryData summary =
        service(".1.", ALL, null, null).summary(null, "2028-Q1");

    assertFalse(summary.populationComplete());
    assertEquals(13, summary.files());
    assertNull(summary.completeness().complete());
    assertNull(summary.completeness().incomplete());
    assertNull(summary.completeness().missingItems());
    assertEquals(13, summary.completeness().unknown());
    assertNull(summary.retention().legalHold());
    assertNull(summary.retention().periodEnded());
    assertEquals(1, summary.retention().active());
    assertNull(summary.certification().certified());
    assertNull(summary.certification().missing());
    assertNull(summary.c0441().complete());
    assertNull(summary.c0441().submissions().onTime());
    assertEquals(SubmissionStatus.EVIDENCE_UNAVAILABLE, summary.c0441().submission().status());
    assertEquals("UNAVAILABLE", summary.cnbv().status());
    assertNull(summary.cnbv().recorded());
    assertNull(summary.cnbv().pending());
    assertTrue(
        summary.deadlines().stream().allMatch(item -> item.status() == DeadlineStatus.UNKNOWN));
    assertEquals(
        Set.of(
            "CREDIT_PIPELINE",
            "CREDIT_FILES",
            "CNBV_REQUESTS",
            "DEADLINES_R1_R6",
            "C0441_SUBMISSIONS"),
        summary.sources().stream()
            .filter(source -> "UNAVAILABLE".equals(source.status()))
            .map(source -> source.scope())
            .collect(Collectors.toSet()));
  }

  @Test
  void anAdapterWithoutTheHistoryLeavesThePopulationIncomplete() {
    when(crm.findCreditFiles(any()))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());

    final var files = files(request -> {});

    assertFalse(files.populationComplete());
    assertEquals("UNAVAILABLE", file(files, "LOAN-100").crmStatus());
    assertEquals("AVAILABLE", file(files, "LOAN-113").crmStatus());
  }

  @Test
  void aStaleOpportunityIsNotUsed() {
    history(
        CreditOriginationPanelTestSupport.snapshot("SOL-100", PipelineStatus.WON)
            .linked(11L, 100L)
            .application(complete(false, null))
            .observedAt(CreditOriginationPanelTestSupport.NOW.minusSeconds(61))
            .build());

    final var files = files(request -> {});

    assertFalse(files.populationComplete());
    assertEquals("STALE", file(files, "LOAN-100").crmStatus());
    assertEquals(FileIndexStatus.UNKNOWN, file(files, "LOAN-100").fileIndex().status());
  }

  // --- C-0441 ----------------------------------------------------------------------------------

  @Test
  void aQuarterCountsEachCreditIssuedRenewedOrRestructuredInItOnce() {
    final var first = summary().c0441();
    assertEquals("2028-Q1", first.quarter());
    // 105 and 106 were issued and 107 restructured; its first application is from 2026.
    assertEquals(3, first.applicable());
    assertEquals(2, first.complete());
    assertEquals(1, first.incomplete());
    assertEquals(0, first.dataUnknown());
    // 110 is a company, but nobody says whether it is a commercial credit.
    assertEquals(1, first.applicabilityUnknown());
    assertEquals(LocalDate.of(2028, 4, 30), first.submission().dueOn());

    for (String quarter : List.of("2027-Q4", "2028-Q2", "2028-Q3", "2028-Q4", "2026-Q2")) {
      assertEquals(0, service(".1.", ALL).summary(null, quarter).c0441().applicable(), quarter);
    }

    // The boundary: a credit of 31 March belongs to Q1 and one of 1 April to Q2.
    jdbc.update("UPDATE m_loan SET disbursedon_date = DATE '2028-04-01' WHERE id = 106");
    assertEquals(2, service(".1.", ALL).summary(null, "2028-Q1").c0441().applicable());
    assertEquals(1, service(".1.", ALL).summary(null, "2028-Q2").c0441().applicable());
  }

  @Test
  void theQuarterFilterListsTheSameCredits() {
    final var listed =
        files(
            request -> {
              request.setQuarter("2028-Q1");
              request.setC0441("APPLICABLE");
            });

    assertEquals(Set.of("LOAN-105", "LOAN-106", "LOAN-107"), keys(listed.pageItems()));
    assertEquals(LocalDate.of(2028, 2, 10), file(listed, "LOAN-107").creditEvent().occurredOn());
    assertEquals("RESTRUCTURING", file(listed, "LOAN-107").creditEvent().type());
    assertEquals(3, count(listed.facets().c0441(), "APPLICABLE"));
    assertEquals(2, count(listed.facets().c0441(), "NOT_APPLICABLE"));

    final var issued = files(request -> request.setQuarter("2026-Q2"));
    assertEquals(Set.of("LOAN-107"), keys(issued.pageItems()));
    assertEquals("SOL-107-NEW", file(issued, "LOAN-107").creditEvent().applicationId());
    assertEquals("BEFORE_EFFECTIVE_DATE", file(issued, "LOAN-107").creditEvent().reason());
  }

  @Test
  void onlyReceiptsOfBothRecipientsMakeASubmission() {
    final LocalDate on = LocalDate.of(2028, 4, 28);
    final RegulatoryEvidenceReader evidence = mock(RegulatoryEvidenceReader.class);
    final Instant observedAt = Instant.parse("2028-05-10T06:00:00Z");
    when(evidence.findCnbvRequests(any()))
        .thenThrow(new RegulatoryEvidenceReader.UnavailableException());
    when(evidence.findDeadlines(any())).thenReturn(new Reading<>(observedAt, List.of()));
    when(evidence.findC0441Submissions("tenant-a"))
        .thenReturn(
            new Reading<>(
                observedAt,
                List.of(
                    new C0441Submission("2028-Q1", Recipient.CNBV, new Fulfilment(on, "ACK-1")),
                    new C0441Submission(
                        "2028-Q1",
                        Recipient.FEDERATION_SUPERVISORY_COMMITTEE,
                        new Fulfilment(on, "ACK-2")))));

    final var c0441 = service(".1.", ALL, crm, evidence).summary(null, "2028-Q1").c0441();

    assertEquals(SubmissionStatus.SUBMITTED_ON_TIME, c0441.submission().status());
    assertEquals(1, c0441.submissions().dueQuarters());
    assertEquals(1, c0441.submissions().onTime());
    assertEquals("2028-Q2", c0441.submissions().nextQuarter());
  }

  // --- CNBV ------------------------------------------------------------------------------------

  @Test
  void requestsAndConsultationsAreOnlyCountedForVisibleFiles() {
    final RegulatoryEvidenceReader evidence = mock(RegulatoryEvidenceReader.class);
    when(evidence.findDeadlines(any()))
        .thenThrow(new RegulatoryEvidenceReader.UnavailableException());
    when(evidence.findC0441Submissions(any()))
        .thenThrow(new RegulatoryEvidenceReader.UnavailableException());
    final LocalDate due = LocalDate.of(2028, 5, 1);
    when(evidence.findCnbvRequests(any()))
        .thenReturn(
            new Reading<>(
                null,
                List.of(
                    request("REQ-1", "SOL-100", due, new Fulfilment(due, "OUT-1")),
                    request("REQ-2", "SOL-101", due, new Fulfilment(due.plusDays(1), "OUT-2")),
                    request("REQ-3", "SOL-105", due, null),
                    request("REQ-4", "SOL-106", LocalDate.of(2028, 6, 1), null),
                    request("REQ-5", "SOL-106", null, new Fulfilment(due, null)),
                    request("REQ-5", "SOL-106", null, null),
                    request("REQ-6", "SOL-200", due, null),
                    request("REQ-7", null, due, null))));
    consultations(60, "CNBV", "SOL-100", 100L);
    consultations(2, "CNBV", "SOL-WON", null);
    consultations(5, "CNBV", "SOL-200", 200L);
    consultations(4, "INTERNAL_AUDIT", "SOL-100", 100L);
    consultations(3, null, "SOL-100", 100L);

    final CnbvTotals cnbv = service(".1.", ALL, crm, evidence).summary(null, null).cnbv();

    assertEquals("AVAILABLE", cnbv.status());
    assertEquals(5, cnbv.recorded());
    assertEquals(2, cnbv.fulfilled());
    assertEquals(1, cnbv.fulfilledOnTime());
    assertEquals(3, cnbv.pending());
    assertEquals(1, cnbv.overdue());
    assertEquals(1, cnbv.withoutDeadline());
    // Beyond the latest 50 that a file lists, and never read from the name of a role.
    assertEquals(62, cnbv.loggedConsultations());
  }

  @Test
  void readingTheSummaryTheListOrAFileIsNotAConsultation() {
    summary();
    files(request -> {});
    service(".1.", ALL).file("LOAN-103");

    assertEquals(
        0, jdbc.queryForObject("SELECT COUNT(*) FROM m_enrollment_file_access", Integer.class));
  }

  // --- Filters and permissions -------------------------------------------------------------------

  @Test
  void filtersApplyOnTheServerAndFacetsIgnoreTheSelectedStatus() {
    assertKeys(Set.of("LOAN-101", "LOAN-112", "CRM-SOL-LOST-HELD"), r -> r.setLegalHold("YES"));
    assertKeys(Set.of("LOAN-103", "LOAN-104"), r -> r.setRetentionStatus("unknown"));
    assertKeys(Set.of("LOAN-100", "LOAN-101", "LOAN-102"), r -> r.setCompleteness("COMPLETE"));
    assertKeys(Set.of("LOAN-100", "LOAN-101", "LOAN-102"), r -> r.setCertification("MISSING"));
    assertKeys(Set.of("LOAN-113", "CRM-SOL-WON"), r -> r.setCreditStatus("WON"));
    assertKeys(Set.of("LOAN-107"), r -> r.setQ("sol-107"));
    assertKeys(Set.of("LOAN-104"), r -> r.setQ("000000104"));
    assertKeys(Set.of("LOAN-104"), r -> r.setQ("104"));

    final var held = files(request -> request.setLegalHold("YES"));
    assertEquals(3, held.totalFilteredRecords());
    assertEquals(5, count(held.facets().creditStatus(), "SETTLED"));
    assertEquals(
        List.of("LOAN-101", "LOAN-102", "LOAN-103", "LOAN-100"),
        files(request -> request.setCreditStatus("SETTLED")).pageItems().stream()
            .limit(4)
            .map(CreditRegulatoryFileData::fileKey)
            .toList());
  }

  @Test
  void anUnknownFilterValueIsRefusedInsteadOfIgnored() {
    for (Consumer<FinancialPanelRegulatoryFilesRequest> invalid :
        List.<Consumer<FinancialPanelRegulatoryFilesRequest>>of(
            r -> r.setCreditStatus("OPEN"),
            r -> r.setCompleteness("PARTIAL"),
            r -> r.setCertification("YES"),
            r -> r.setRetentionStatus("ENDED"),
            r -> r.setLegalHold("true"),
            r -> r.setC0441("PENDING"),
            r -> r.setQuarter("2028-Q5"),
            r -> r.setOrderBy("daysSinceLastAction"),
            r -> r.setSortOrder("UP"),
            r -> r.setOffset(-1),
            r -> r.setLimit(201),
            r -> r.setOfficeId(0L))) {
      assertThrows(PlatformApiDataValidationException.class, () -> files(invalid));
    }
    for (String key :
        Arrays.asList(null, "", "100", "LOAN-0", "LOAN-x", "REGISTRATION-4", "CRM-")) {
      assertThrows(
          PlatformApiDataValidationException.class, () -> service(".1.", ALL).file(key), key);
    }
  }

  @Test
  void theFilesNeedReadLoanAndTheRequestsOfTheCnbvAlsoReadAudit() {
    final var withoutLoan = service(".1.", Set.of("FINANCIAL_PANEL", "PROSPECT", "AUDIT"));
    assertThrows(NoAuthorizationException.class, () -> withoutLoan.summary(null, null));
    assertThrows(
        NoAuthorizationException.class,
        () -> withoutLoan.files(new FinancialPanelRegulatoryFilesRequest()));
    assertThrows(NoAuthorizationException.class, () -> withoutLoan.file("LOAN-100"));
    assertThrows(SecurityException.class, () -> service(".1.", Set.of("LOAN")).summary(null, null));

    consultations(1, "CNBV", "SOL-100", 100L);
    final var withoutAudit = service(".1.", Set.of("FINANCIAL_PANEL", "LOAN")).summary(null, null);
    assertFalse(withoutAudit.cnbv().authorized());
    assertNull(withoutAudit.cnbv().recorded());
    assertNull(withoutAudit.cnbv().loggedConsultations());
    assertTrue(withoutAudit.sources().stream().noneMatch(s -> "CNBV_REQUESTS".equals(s.scope())));
  }

  @Test
  void anOpportunityThatCannotBeVerifiedIsNotReportedAsAbsent() {
    when(crm.findByApplicationId(any(), any()))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());
    assertThrows(
        PlatformServiceUnavailableException.class, () -> service(".1.", ALL).file("CRM-SOL-WON"));
  }

  @Test
  void noIdentityHashLeavesTheBackendUnmasked() {
    for (CreditRegulatoryFileData file : files(request -> {}).pageItems()) {
      assertFalse(file.toString().contains("hash-SOL"), file.fileKey());
    }
  }

  // --- Fixtures ----------------------------------------------------------------------------------

  private void assertKeys(
      final Set<String> expected, final Consumer<FinancialPanelRegulatoryFilesRequest> filter) {
    final var files = files(filter);
    assertEquals(expected, keys(files.pageItems()));
    assertEquals(expected.size(), files.totalFilteredRecords());
  }

  private static void assertRetention(
      final FinancialPanelRegulatoryFilesData files,
      final String key,
      final RetentionStatus status,
      final DeletionBlock block) {
    assertEquals(status, file(files, key).retention().status(), key);
    assertEquals(block, file(files, key).retention().deletionBlock(), key);
  }

  private FinancialPanelRegulatorySummaryData summary() {
    return service(".1.", ALL).summary(null, "2028-Q1");
  }

  private FinancialPanelRegulatoryFilesData files(
      final Consumer<FinancialPanelRegulatoryFilesRequest> filter) {
    final FinancialPanelRegulatoryFilesRequest request = new FinancialPanelRegulatoryFilesRequest();
    filter.accept(request);
    return service(".1.", ALL).files(request);
  }

  private static CreditRegulatoryFileData file(
      final FinancialPanelRegulatoryFilesData files, final String key) {
    return files.pageItems().stream()
        .filter(item -> key.equals(item.fileKey()))
        .findFirst()
        .orElseThrow(() -> new AssertionError(key + " is not listed"));
  }

  private static Set<String> keys(final Collection<CreditRegulatoryFileData> files) {
    return files.stream().map(CreditRegulatoryFileData::fileKey).collect(Collectors.toSet());
  }

  private static long count(final List<Count> facet, final String code) {
    return facet.stream()
        .filter(item -> code.equals(item.code()))
        .mapToLong(Count::count)
        .findFirst()
        .orElseThrow();
  }

  private FinancialPanelRegulatoryReadPlatformService service(
      final String hierarchy, final Set<String> permissions) {
    return service(hierarchy, permissions, crm, null);
  }

  private FinancialPanelRegulatoryReadPlatformService service(
      final String hierarchy,
      final Set<String> permissions,
      final CreditOriginationProjectionReader reader,
      final RegulatoryEvidenceReader evidence) {
    @SuppressWarnings("unchecked")
    final ObjectProvider<RegulatoryEvidenceReader> providers = mock(ObjectProvider.class);
    when(providers.getIfAvailable()).thenReturn(evidence);
    return new FinancialPanelRegulatoryReadPlatformServiceImpl(
        named,
        user(hierarchy, permissions),
        CreditOriginationPanelTestSupport.panelReader(named, reader),
        new EnrollmentFileAccessLog(jdbc),
        providers);
  }

  private static PlatformSecurityContext user(
      final String hierarchy, final Set<String> permissions) {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final Office office = mock(Office.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(hierarchy);
    when(user.hasNotPermissionForAnyOf(any(String[].class)))
        .thenAnswer(
            call ->
                Arrays.stream(call.getArguments())
                    .flatMap(
                        item ->
                            item instanceof Object[] array ? Arrays.stream(array) : Stream.of(item))
                    .noneMatch(
                        code -> permissions.contains(code.toString().replaceFirst("^READ_", ""))));
    doAnswer(
            call -> {
              if (!permissions.contains(call.<String>getArgument(0))) {
                throw new SecurityException("Not authorized");
              }
              return null;
            })
        .when(user)
        .validateHasReadPermission(any());
    return context;
  }

  private static void loan(
      final long id,
      final long clientId,
      final int status,
      final String disbursedOn,
      final String closedOn) {
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code,"
            + " submittedon_date, approvedon_date, disbursedon_date, closedon_date, account_no)"
            + " VALUES (?, ?, 1, ?, 'MXN', DATE '2015-01-02', ?, ?, ?, ?)",
        id,
        clientId,
        status,
        disbursedOn == null ? null : java.sql.Date.valueOf(disbursedOn),
        disbursedOn == null ? null : java.sql.Date.valueOf(disbursedOn),
        closedOn == null ? null : java.sql.Date.valueOf(closedOn),
        "%09d".formatted(id));
  }

  private static void consultations(
      final int times, final String category, final String applicationId, final Long loanId) {
    for (int i = 0; i < times; i++) {
      jdbc.update(
          "INSERT INTO m_enrollment_file_access (file_scope, client_id, loan_id, application_id,"
              + " appuser_id, user_name, role_names, resource, accessed_at_utc,"
              + " consultation_category) VALUES ('CREDIT_APPLICATION', 11, ?, ?, 5, 'CNBV',"
              + " 'CNBV inspector', 'FILE_INDEX', now(), ?)",
          loanId,
          applicationId,
          category);
    }
  }

  private void pipeline(final Snapshot... snapshots) {
    when(crm.findCreditPipeline(any())).thenReturn(List.of(snapshots));
  }

  private void history(final Snapshot... snapshots) {
    when(crm.findCreditFiles(any())).thenReturn(List.of(snapshots));
  }

  private static CnbvRequest request(
      final String reference,
      final String applicationId,
      final LocalDate dueOn,
      final Fulfilment fulfilment) {
    return new CnbvRequest(reference, applicationId, LocalDate.of(2028, 4, 1), dueOn, fulfilment);
  }

  private static Snapshot won(
      final String applicationId,
      final Long clientId,
      final Long loanId,
      final CreditCustomerProfile profile,
      final ApplicationEvidence application) {
    return snapshot(applicationId, PipelineStatus.WON, clientId, loanId, profile, application);
  }

  private static Snapshot prospect(
      final String applicationId,
      final PipelineStatus status,
      final Long officeId,
      final ApplicationEvidence application) {
    return builder(applicationId, status, PERSON, application).office(officeId).build();
  }

  private static Snapshot snapshot(
      final String applicationId,
      final PipelineStatus status,
      final Long clientId,
      final Long loanId,
      final CreditCustomerProfile profile,
      final ApplicationEvidence application) {
    return builder(applicationId, status, profile, application).linked(clientId, loanId).build();
  }

  private static Snapshots builder(
      final String applicationId,
      final PipelineStatus status,
      final CreditCustomerProfile profile,
      final ApplicationEvidence application) {
    final Instant wonAt = Instant.parse("2026-01-15T18:10:00Z");
    return CreditOriginationPanelTestSupport.snapshot(applicationId, status)
        .profile(profile)
        .stages(
            Map.of(
                CreditOriginationStageCode.DISBURSEMENT,
                new StageEvidence(wonAt, null, wonAt, "Won", null)))
        .application(application);
  }

  /** Every document; the contract has no certificate and the committee does not say. */
  private static ApplicationEvidence complete(final Boolean hold, final ExtensionReason reason) {
    final List<FileIndexEntry> entries = new ArrayList<>();
    for (CreditFileDocument document : CreditFileDocument.values()) {
      if (document == CreditFileDocument.NATIVE_LOAN
          || document == CreditFileDocument.PREVIOUS_LOAN) {
        continue;
      }
      final CertificateEvidence certificate =
          switch (document) {
            case SIGNED_CONTRACT ->
                new CertificateEvidence(CertificateStatus.NOT_CERTIFIED, null, null);
            case COMMITTEE_DECISION -> null;
            default -> new CertificateEvidence(CertificateStatus.CERTIFIED, "nom-151", null);
          };
      entries.add(
          new FileIndexEntry(document, FileSystem.REPOSITORY, "ref", "File room", certificate));
    }
    return evidence(entries, null, new RetentionEvidence(null, hold, reason), null);
  }

  private static ApplicationEvidence commercial(final LocalDate eventDate, final Boolean complete) {
    return evidence(null, CreditClass.COMMERCIAL, null, new C0441Evidence(eventDate, complete));
  }

  private static ApplicationEvidence evidence(
      final List<FileIndexEntry> entries,
      final CreditClass creditClass,
      final RetentionEvidence retention,
      final C0441Evidence c0441) {
    return new ApplicationEvidence(
        CreditApplicationType.NEW,
        Instant.parse("2025-12-20T10:00:00Z"),
        creditClass,
        false,
        null,
        null,
        entries,
        retention,
        c0441);
  }

  private static ApplicationEvidence at(final String submittedAt, final ApplicationEvidence item) {
    return new ApplicationEvidence(
        item.type(),
        Instant.parse(submittedAt),
        item.creditClass(),
        item.microcredit(),
        item.previousLoan(),
        item.bureauConsultation(),
        item.fileIndex(),
        item.retention(),
        item.c0441());
  }

  private static ApplicationEvidence restructuring(final ApplicationEvidence item) {
    return new ApplicationEvidence(
        CreditApplicationType.RESTRUCTURING,
        item.submittedAt(),
        item.creditClass(),
        item.microcredit(),
        item.previousLoan(),
        item.bureauConsultation(),
        item.fileIndex(),
        item.retention(),
        item.c0441());
  }
}
