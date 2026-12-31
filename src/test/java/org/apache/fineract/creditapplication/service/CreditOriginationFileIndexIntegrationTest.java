/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Entry;
import org.apache.fineract.creditapplication.exception.CreditOriginationProspectNotFoundException;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.FileIndexEntry;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PreviousLoan;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.AccessData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileResource;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog.Consultation;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.domain.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The file index of each credit application and the audit of its queries (WEB-1839). */
@Testcontainers
class CreditOriginationFileIndexIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static JdbcTemplate jdbc;
  private AppUser user;
  private EnrollmentFileAccessLog log;
  private CreditOriginationProjectionReader reader;
  private CreditOriginationBoardReadPlatformService service;
  private CreditOriginationDashboardReadPlatformService dashboard;
  private FineractPlatformTenant previousTenant;

  @BeforeAll
  static void createSchema() {
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    CreditOriginationTestSchema.create(jdbc);
  }

  @BeforeEach
  void setUp() {
    CreditOriginationTestSchema.truncate(jdbc);
    CreditOriginationTestSchema.businessDate(LocalDate.of(2026, 1, 20));
    jdbc.update("INSERT INTO m_office VALUES (1, '.1.', 'Head office'), (2, '.2.', 'Other')");
    jdbc.update("INSERT INTO m_product_loan VALUES (1, 'Simple credit')");
    jdbc.update(
        "INSERT INTO m_client VALUES (10, 1, NULL, 300, DATE '2026-01-01', 'Acme', 1),"
            + " (20, 2, NULL, 300, DATE '2026-01-01', 'Hidden', 1)");
    loan(100L, 10L);
    loan(101L, 10L);
    loan(200L, 20L);

    previousTenant = CreditOriginationCrmFixtures.bindTenant();
    final PlatformSecurityContext context = CreditOriginationTestSchema.userIn(".1.");
    user = context.authenticatedUser();
    final Role analyst = mock(Role.class);
    when(analyst.getName()).thenReturn("Credit analyst");
    final Role auditor = mock(Role.class);
    when(auditor.getName()).thenReturn("Auditor");
    when(user.getId()).thenReturn(5L);
    when(user.getDisplayName()).thenReturn("Ana Reviewer");
    when(user.getRoles()).thenReturn(Set.of(analyst, auditor));
    log = new EnrollmentFileAccessLog(jdbc);
    reader = mock(CreditOriginationProjectionReader.class);
    when(reader.findByLoan(any(), any(), any())).thenReturn(Optional.empty());
    final var crm = CreditOriginationCrmFixtures.service(reader);
    final var named = new NamedParameterJdbcTemplate(jdbc);
    service = new CreditOriginationBoardReadPlatformServiceImpl(named, context, crm, log);
    dashboard = new CreditOriginationDashboardReadPlatformServiceImpl(named, context, crm);
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void aProspectWithoutAClientIsLoggedWithoutInventingOne() {
    prospect(application("SOL-1", null, null, "did-1"));

    final Instant before = Instant.now().minusSeconds(1);
    final CreditOriginationFileIndexData index = service.retrieveProspectFileIndex("SOL-1", null);

    assertNull(index.creditApplicationId());
    assertEquals("SOL-1", index.applicationId());
    assertEquals("did-1", reference(index));
    assertEquals(1, index.accessLog().size());
    final AccessData access = index.accessLog().getFirst();
    assertEquals("Ana Reviewer", access.user());
    assertEquals("Auditor, Credit analyst", access.role());
    assertEquals(FileResource.FILE_INDEX, access.resource());
    assertTrue(Instant.parse(access.accessedAt()).isAfter(before));
    assertTrue(Instant.parse(access.accessedAt()).isBefore(Instant.now().plusSeconds(1)));
    final Map<String, Object> row = jdbc.queryForMap("SELECT * FROM m_enrollment_file_access");
    assertNull(row.get("client_id"));
    assertNull(row.get("loan_id"));
    assertNull(row.get("savings_account_id"));
    assertEquals("SOL-1", row.get("application_id"));
    assertEquals("CREDIT_APPLICATION", row.get("file_scope"));
    assertEquals(5L, row.get("appuser_id"));
  }

  @Test
  void eachApplicationOfAClientHasItsOwnFileAndItsOwnLog() {
    loan(application("SOL-100", 10L, 100L, "did-100"));
    loan(application("SOL-101", 10L, 101L, "did-101"));

    final CreditOriginationFileIndexData first = service.retrieveFileIndex(100L, null);
    service.retrieveFileIndex(100L, null);
    final CreditOriginationFileIndexData second = service.retrieveFileIndex(101L, null);

    assertEquals("did-100", reference(first));
    assertEquals("did-101", reference(second));
    assertEquals(100L, first.creditApplicationId());
    assertEquals(1, second.accessLog().size());
    assertEquals(2, count("application_id = 'SOL-100' AND client_id = 10 AND loan_id = 100"));
    assertEquals(1, count("application_id = 'SOL-101' AND client_id = 10 AND loan_id = 101"));
  }

  @Test
  void theLogsOfTheEnrollmentAndTheCreditFileOfAnOpportunityStayApart() {
    loan(application("SOL-100", 10L, 100L, "did-100"));

    assertEquals(1, log.record(user, 10L, null, "SOL-100", FileResource.FILE_INDEX).size());
    assertEquals(1, log.record(user, 10L, 77L, "SOL-100", FileResource.FILE_INDEX).size());
    assertEquals(1, service.retrieveFileIndex(100L, null).accessLog().size());
    assertEquals(2, service.retrieveFileIndex(100L, null).accessLog().size());
    assertEquals(2, log.record(user, 10L, null, "SOL-100", FileResource.FILE_INDEX).size());
    assertEquals(2, log.record(user, 10L, 77L, "SOL-100", FileResource.FILE_INDEX).size());
  }

  @Test
  void theLogFollowsAProspectToItsLoanButNeverToAnotherClient() {
    prospect(application("SOL-100", null, null, "did-100"));
    service.retrieveProspectFileIndex("SOL-100", null);
    log.recordCreditApplication(
        user, "SOL-100", 999L, 998L, FileResource.FILE_INDEX, Consultation.NONE);

    loan(application("SOL-100", 10L, 100L, "did-100"));

    assertEquals(2, service.retrieveFileIndex(100L, null).accessLog().size());
    assertEquals(3, count("application_id = 'SOL-100'"));
  }

  @Test
  void theBoardAndTheDashboardNeverQueryNorLogTheFile() {
    final Snapshot application = application("SOL-100", 10L, 100L, "did-100");
    loan(application);
    when(reader.findCreditPipeline(CreditOriginationCrmFixtures.TENANT))
        .thenReturn(List.of(application));

    for (int refresh = 0; refresh < 3; refresh++) {
      final var summary = service.retrieve(100L).fileIndexSummary();
      assertEquals(FileIndexStatus.MISSING_ITEMS, summary.status());
      assertEquals(1, summary.indexedCount());
      dashboard.retrieve(null);
    }

    assertEquals(0, count("TRUE"));
  }

  @Test
  void aQueryThatCannotBeLoggedReturnsNothing() {
    loan(application("SOL-100", 10L, 100L, "did-100"));
    jdbc.execute("ALTER TABLE m_enrollment_file_access RENAME COLUMN file_scope TO offline");
    try {
      assertThrows(DataAccessException.class, () -> service.retrieveFileIndex(100L, null));
      // The board has no file to log and keeps working.
      assertNotNull(service.retrieve(100L).fileIndexSummary());
    } finally {
      jdbc.execute("ALTER TABLE m_enrollment_file_access RENAME COLUMN offline TO file_scope");
    }
    assertEquals(0, count("TRUE"));
  }

  @Test
  void theFileNeedsItsOwnPermissionAndTheOfficeOfTheApplication() {
    prospect(application("SOL-1", null, null, "did-1"));
    prospect(application("SOL-2", 20L, null, "did-2"));

    assertThrows(LoanNotFoundException.class, () -> service.retrieveFileIndex(200L, null));
    assertThrows(
        CreditOriginationProspectNotFoundException.class,
        () -> service.retrieveProspectFileIndex("SOL-2", null));

    doThrow(new SecurityException("denied"))
        .when(user)
        .validateHasReadPermission("CREDIT_APPLICATION_FILE");
    assertThrows(SecurityException.class, () -> service.retrieveFileIndex(100L, null));
    assertThrows(SecurityException.class, () -> service.retrieveProspectFileIndex("SOL-1", null));
    verify(reader, never()).findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 100L);
    assertEquals(0, count("TRUE"));
    // Reading the board does not need it.
    assertNotNull(service.retrieve(100L));
  }

  @Test
  void nothingIsLoggedWhenThereIsNoCurrentFileToConsult() {
    final CreditOriginationFileIndexData missing = service.retrieveFileIndex(100L, null);
    assertEquals(FileIndexStatus.UNKNOWN, missing.status());
    assertEquals("MISSING", missing.crmSync().status());
    assertNull(missing.entries());
    assertNull(missing.accessLog());

    // An adapter of v1.3 does not publish the file.
    loan(
        CreditOriginationCrmFixtures.prospect("SOL-100", PipelineStatus.HUMAN_REVIEW)
            .linked(10L, 100L)
            .build());
    assertEquals(FileIndexStatus.UNKNOWN, service.retrieveFileIndex(100L, null).status());

    final Snapshot stale =
        CreditOriginationCrmFixtures.prospect("SOL-9", PipelineStatus.HUMAN_REVIEW)
            .observedAt(CreditOriginationCrmFixtures.NOW.minusSeconds(61))
            .application(evidence(null, null, "did-9"))
            .build();
    prospect(stale);
    assertThrows(
        PlatformServiceUnavailableException.class,
        () -> service.retrieveProspectFileIndex("SOL-9", null));
    assertEquals(0, count("TRUE"));
  }

  @Test
  void theFineractLoanIdOfThePreviousCreditIsOnlyGivenForTheSameClient() {
    loan(
        CreditOriginationCrmFixtures.prospect("SOL-101", PipelineStatus.HUMAN_REVIEW)
            .linked(10L, 101L)
            .application(
                evidence(CreditApplicationType.RENEWAL, new PreviousLoan(100L, "CR-1"), "did-1"))
            .build());
    var previous = service.retrieve(101L).application().previousLoan();
    assertEquals(100L, previous.loanId());
    assertEquals("000100", previous.accountNo());
    assertEquals("CR-1", previous.reference());

    loan(
        CreditOriginationCrmFixtures.prospect("SOL-101", PipelineStatus.HUMAN_REVIEW)
            .linked(10L, 101L)
            .application(
                evidence(CreditApplicationType.RENEWAL, new PreviousLoan(200L, "CR-2"), "did-1"))
            .build());
    previous = service.retrieve(101L).application().previousLoan();
    assertNull(previous.loanId());
    assertNull(previous.accountNo());
    assertEquals("CR-2", previous.reference());

    // Without the CRM, a top-up names the loan it closes and is a renewal.
    when(reader.findByLoan(CreditOriginationCrmFixtures.TENANT, 10L, 101L))
        .thenReturn(Optional.empty());
    jdbc.update("UPDATE m_loan SET is_topup = TRUE WHERE id = 101");
    jdbc.update("INSERT INTO m_loan_topup (loan_id, closure_loan_id) VALUES (101, 100)");
    final var application = service.retrieve(101L).application();
    assertEquals("RENEWAL", application.type());
    assertEquals("m_loan.is_topup", application.typeSource());
    assertEquals(100L, application.previousLoan().loanId());
    assertEquals("Head office", application.officeName());
    assertEquals("Simple credit", application.productName());
  }

  private static ApplicationEvidence evidence(
      final CreditApplicationType type, final PreviousLoan previous, final String reference) {
    return new ApplicationEvidence(
        type,
        Instant.parse("2026-01-10T00:00:00Z"),
        null,
        false,
        previous,
        null,
        List.of(
            new FileIndexEntry(
                CreditFileDocument.IDENTIFICATION, FileSystem.DIDIT, reference, "Didit")),
        null,
        null);
  }

  private static Snapshot application(
      final String applicationId, final Long clientId, final Long loanId, final String reference) {
    return CreditOriginationCrmFixtures.prospect(applicationId, PipelineStatus.HUMAN_REVIEW)
        .linked(clientId, loanId)
        .application(evidence(CreditApplicationType.NEW, null, reference))
        .build();
  }

  private void loan(final Snapshot snapshot) {
    when(reader.findByLoan(
            CreditOriginationCrmFixtures.TENANT,
            snapshot.linkedClientId(),
            snapshot.linkedLoanId()))
        .thenReturn(Optional.of(snapshot));
  }

  private void prospect(final Snapshot snapshot) {
    when(reader.findByApplicationId(CreditOriginationCrmFixtures.TENANT, snapshot.applicationId()))
        .thenReturn(Optional.of(snapshot));
  }

  private static void loan(final long id, final long clientId) {
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code, account_no)"
            + " VALUES (?, ?, 1, 100, 'MXN', ?)",
        id,
        clientId,
        "000" + id);
  }

  private static String reference(final CreditOriginationFileIndexData index) {
    return index.entries().stream()
        .filter(entry -> entry.document() == CreditFileDocument.IDENTIFICATION)
        .map(Entry::externalId)
        .findFirst()
        .orElseThrow();
  }

  private static int count(final String condition) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM m_enrollment_file_access WHERE " + condition, Integer.class);
  }
}
