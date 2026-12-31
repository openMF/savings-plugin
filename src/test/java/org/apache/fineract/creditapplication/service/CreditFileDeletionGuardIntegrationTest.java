/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.util.Optional;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmFixtures.Builder;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.RetentionEvidence;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.documentmanagement.data.DocumentDeleteRequest;
import org.apache.fineract.infrastructure.documentmanagement.data.DocumentUpdateRequest;
import org.apache.fineract.infrastructure.documentmanagement.service.DocumentWritePlatformService;
import org.apache.fineract.portfolio.loanaccount.service.LoanApplicationWritePlatformService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The guard through the same pointcuts that wrap Fineract's own services (WEB-1841). */
@Testcontainers
class CreditFileDeletionGuardIntegrationTest {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private static final long ENDED = 100L;
  private static final long ACTIVE = 101L;
  private static final long SUBMITTED = 102L;
  private static final long UNDATED = 103L;

  private static JdbcTemplate jdbc;
  private CreditOriginationProjectionReader crm;
  private FineractPlatformTenant previousTenant;

  @BeforeAll
  static void createSchema() {
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    CreditOriginationPanelTestSupport.createOriginationSchema(jdbc);
    jdbc.execute(
        "CREATE TABLE m_document (id BIGINT PRIMARY KEY, parent_entity_type VARCHAR(50),"
            + " parent_entity_id BIGINT)");
    jdbc.update(
        "INSERT INTO m_loan (id, client_id, product_id, loan_status_id, currency_code,"
            + " submittedon_date, disbursedon_date, closedon_date) VALUES"
            + " (100, 10, 1, 600, 'MXN', '2015-01-01', '2015-01-02', '2016-01-19'),"
            + " (101, 10, 1, 300, 'MXN', '2015-01-01', '2015-01-02', NULL),"
            + " (102, 10, 1, 100, 'MXN', '2015-01-01', NULL, NULL),"
            + " (103, 10, 1, 600, 'MXN', '2015-01-01', '2015-01-02', NULL)");
    jdbc.update(
        "INSERT INTO m_document SELECT id, 'loans', id FROM m_loan"
            + " UNION ALL SELECT 201, 'LOANS', 101 UNION ALL SELECT 202, 'clients', 101");
  }

  @BeforeEach
  void setUp() {
    CreditOriginationPanelTestSupport.businessDate(LocalDate.of(2026, 1, 20));
    previousTenant = CreditOriginationPanelTestSupport.bindTenant();
    crm = mock(CreditOriginationProjectionReader.class);
  }

  @AfterEach
  void restoreTenant() {
    ThreadLocalContextUtil.setTenant(previousTenant);
  }

  @Test
  void aCreditIsReleasedTheDayAfterItsLastOneAndOnlyWithoutAHold() {
    hold(false);
    assertDoesNotThrow(() -> delete(crm, ENDED));
    assertRefused("obligations.not.terminated", ACTIVE);
    assertRefused("retention.unknown", UNDATED);

    CreditOriginationPanelTestSupport.businessDate(LocalDate.of(2026, 1, 19));
    assertRefused("retention.active", ENDED);

    CreditOriginationPanelTestSupport.businessDate(LocalDate.of(2026, 1, 20));
    hold(true);
    assertRefused("legal.hold", ENDED);
    assertRefused("legal.hold", ACTIVE);
    assertRefused("legal.hold", SUBMITTED);
    hold(null);
    assertRefused("legal.hold.unknown", ENDED);
  }

  @Test
  void withoutACurrentAnswerNothingIsReleased() {
    when(crm.findByLoan(any(), any(), any()))
        .thenThrow(new CreditOriginationProjectionReader.UnavailableException());
    assertRefused("legal.hold.unknown", ENDED);
    assertRefused("legal.hold.unknown", SUBMITTED);

    stub(snapshot(false).observedAt(CreditOriginationCrmFixtures.NOW.minusSeconds(61)));
    assertRefused("legal.hold.unknown", ENDED);
    assertRefused("legal.hold.unknown", SUBMITTED);
  }

  @Test
  void withoutAnAdapterOnlyACreditIsProtected() {
    assertEquals("error.msg.credit.file.protected.legal.hold.unknown", refusal(null, ENDED));
    assertEquals(
        "error.msg.credit.file.protected.obligations.not.terminated", refusal(null, ACTIVE));
    assertDoesNotThrow(() -> delete(null, SUBMITTED));
  }

  @Test
  void theStoredParentDecidesAndOtherDocumentsAreLeftAlone() {
    hold(false);
    assertRefused("obligations.not.terminated", 201);
    assertDoesNotThrow(() -> delete(crm, 202));
    assertDoesNotThrow(() -> delete(crm, 999));
  }

  @Test
  void onlyANewFileReplacesTheDocument() {
    hold(false);
    final DocumentWritePlatformService documents = documents(crm);
    final DocumentUpdateRequest rename = new DocumentUpdateRequest();
    rename.setId(ACTIVE);
    rename.setName("Another name");
    assertDoesNotThrow(() -> documents.updateDocument(rename));

    final DocumentUpdateRequest replace = new DocumentUpdateRequest();
    replace.setId(ACTIVE);
    replace.setStream(new ByteArrayInputStream(new byte[] {1}));
    assertThrows(GeneralPlatformDomainRuleException.class, () -> documents.updateDocument(replace));
  }

  @Test
  void anApplicationUnderAHoldIsNotDeletedAndFineractRefusesTheOthersItself() {
    hold(true);
    final LoanApplicationWritePlatformService loans =
        proxy(mock(LoanApplicationWritePlatformService.class), crm);
    assertThrows(
        GeneralPlatformDomainRuleException.class, () -> loans.deleteApplication(SUBMITTED));
    assertDoesNotThrow(() -> loans.deleteApplication(ACTIVE));
    hold(false);
    assertDoesNotThrow(() -> loans.deleteApplication(SUBMITTED));
  }

  private void assertRefused(final String block, final long documentId) {
    assertEquals("error.msg.credit.file.protected." + block, refusal(crm, documentId));
  }

  private static String refusal(
      final CreditOriginationProjectionReader reader, final long documentId) {
    return assertThrows(GeneralPlatformDomainRuleException.class, () -> delete(reader, documentId))
        .getGlobalisationMessageCode();
  }

  private static void delete(
      final CreditOriginationProjectionReader reader, final long documentId) {
    // The parent in the request is whatever its URL said.
    documents(reader).deleteDocument(new DocumentDeleteRequest(documentId, "clients", 1L));
  }

  private static DocumentWritePlatformService documents(
      final CreditOriginationProjectionReader reader) {
    return proxy(mock(DocumentWritePlatformService.class), reader);
  }

  private static <T> T proxy(final T target, final CreditOriginationProjectionReader reader) {
    final AspectJProxyFactory factory = new AspectJProxyFactory(target);
    factory.addAspect(
        new CreditFileDeletionGuard(jdbc, CreditOriginationCrmFixtures.service(reader)));
    return factory.getProxy();
  }

  private void hold(final Boolean hold) {
    stub(snapshot(hold));
  }

  private void stub(final Builder snapshot) {
    reset(crm);
    when(crm.findByLoan(any(), any(), any()))
        .thenAnswer(
            call ->
                Optional.of(
                    snapshot.linked(call.getArgument(1), call.<Long>getArgument(2)).build()));
  }

  private static Builder snapshot(final Boolean hold) {
    return CreditOriginationCrmFixtures.prospect("SOL-1", PipelineStatus.WON)
        .application(
            new ApplicationEvidence(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new RetentionEvidence(null, hold, null),
                null));
  }
}
