/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Real PostgreSQL tenants, the published policy from PR 01 and native ownership tables. Native
 * payoff and balance services are replaced by recorded evidence; the native HTTP test uses the real
 * ones.
 */
class CreditFinancingPreviewPersistenceIntegrationTest extends CreditProductPolicyDatabaseSupport {
  final Map<Long, BigDecimal> payoffs = new HashMap<>();
  final Map<Long, BigDecimal> balances = new HashMap<>();
  final AtomicInteger evidenceCalls = new AtomicInteger();
  CreditFinancingPreviewService preview;
  long client, branchClient, otherClient;
  long loan, closedLoan, otherClientsLoan, ineligibleLoan;
  long tcg, otherClientsTcg, inactiveTcg, ineligibleTcg;

  @BeforeAll
  static void financingSchema() throws Exception {
    for (var entry : sources.entrySet()) {
      var j = new JdbcTemplate(entry.getValue());
      j.execute("CREATE TABLE m_office(id bigint PRIMARY KEY,hierarchy varchar(100))");
      j.execute(
          "CREATE TABLE m_client(id bigint PRIMARY KEY,office_id bigint REFERENCES m_office(id), status_enum int DEFAULT 300, legal_form_enum int DEFAULT 1)");
      j.execute(
          "CREATE TABLE m_loan(id bigint PRIMARY KEY,client_id bigint,product_id bigint,"
              + "currency_code varchar(3),loan_status_id smallint)");
      j.execute(
          "CREATE TABLE m_savings_account(id bigint PRIMARY KEY,client_id bigint,product_id bigint,"
              + "currency_code varchar(3),status_enum smallint,deposit_type_enum smallint)");
      j.update("INSERT INTO m_office VALUES (1,'.'),(2,'.2.'),(3,'.3.')");
      migrate(entry.getValue(), "110-credit-financing-preview.xml");
      migrate(entry.getValue(), "110-credit-financing-preview.xml");
      migrate(entry.getValue(), "114-credit-origination-readiness.xml");
      migrate(entry.getValue(), "114-credit-origination-readiness.xml");
      assertEquals(
          1,
          j.queryForObject(
              "SELECT count(*) FROM m_permission WHERE code='CALCULATE_CREDIT_FINANCING_PREVIEW'",
              Integer.class));
      MoneyHelper.initializeTenantRoundingMode(entry.getKey(), RoundingMode.HALF_EVEN.ordinal());
    }
  }

  static void migrate(DataSource ds, String file) throws Exception {
    try (var connection = ds.getConnection()) {
      var db =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var lb =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/" + file,
              new ClassLoaderResourceAccessor(),
              db)) {
        lb.update(new Contexts(), new LabelExpression());
      }
    }
  }

  @AfterAll
  static void roundingModes() {
    MoneyHelper.clearCacheForTenant("one");
    MoneyHelper.clearCacheForTenant("two");
  }

  @BeforeEach
  void nativeAccountsAndPreviewService() {
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".");
    when(actor.getOffice()).thenReturn(office);
    CreditFinancingEvidence recorded =
        new CreditFinancingEvidence() {
          @Override
          public BigDecimal renewalSettlement(long loanId, LocalDate asOf) {
            evidenceCalls.incrementAndGet();
            return payoffs.get(loanId);
          }

          @Override
          public BigDecimal availableBalance(long savingsAccountId) {
            evidenceCalls.incrementAndGet();
            return balances.get(savingsAccountId);
          }
        };
    preview =
        new CreditFinancingPreviewService(
            security,
            new CreditProductNativeAccess(jdbc),
            new CreditProductPolicyVersions(jdbc),
            new CreditFinancingPreviewAccess(jdbc),
            recorded,
            new CreditFinancingPreviewValidation());
    client = product + 60;
    branchClient = product + 61;
    otherClient = product + 62;
    loan = product + 70;
    closedLoan = product + 71;
    otherClientsLoan = product + 72;
    ineligibleLoan = product + 73;
    tcg = product + 80;
    otherClientsTcg = product + 81;
    inactiveTcg = product + 82;
    ineligibleTcg = product + 83;
    for (var ds : sources.values()) {
      var j = new JdbcTemplate(ds);
      j.update(
          "INSERT INTO m_client(id,office_id) VALUES (?,2),(?,3),(?,2)",
          client,
          branchClient,
          otherClient);
      j.update(
          "INSERT INTO m_loan VALUES (?,?,?,'MXN',300),(?,?,?,'MXN',600),(?,?,?,'MXN',300),"
              + "(?,?,?,'MXN',300)",
          loan,
          client,
          renewal,
          closedLoan,
          client,
          renewal,
          otherClientsLoan,
          otherClient,
          renewal,
          ineligibleLoan,
          client,
          legacy);
      j.update("INSERT INTO m_savings_product VALUES (?,'Other savings','MXN',100)", product + 84);
      j.update(
          "INSERT INTO m_savings_account VALUES (?,?,?,'MXN',300,100),(?,?,?,'MXN',300,100),"
              + "(?,?,?,'MXN',100,100),(?,?,?,'MXN',300,100)",
          tcg,
          client,
          ids.savingsProduct(),
          otherClientsTcg,
          otherClient,
          ids.savingsProduct(),
          inactiveTcg,
          client,
          ids.savingsProduct(),
          ineligibleTcg,
          client,
          product + 84);
    }
    payoffs.put(loan, new BigDecimal("200000.00"));
    balances.put(tcg, new BigDecimal("100000.00"));
  }

  void publishReferencePolicy() {
    service.save(product, request(0, Map.of()));
    service.publish(product, publish(1, TODAY));
  }

  String quotation(Map<String, ?> changes) {
    return CreditFinancingPreviewFixtures.json(product, client, changes);
  }

  String invalidField(Runnable call) {
    var failure = assertThrows(PlatformApiDataValidationException.class, call::run);
    return failure.getErrors().getFirst().getParameterName();
  }

  String storageFingerprint() {
    var counts = new StringBuilder(nativeFingerprint());
    for (String table :
        List.of(
            "m_credit_product_policy",
            "m_credit_product_policy_version",
            "m_credit_product_policy_audit",
            "m_loan",
            "m_savings_account",
            "m_client"))
      counts.append(jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1").toString());
    return counts.toString();
  }

  @Test
  void referenceQuotationIsCalculatedFromThePublishedVersionWithoutWriting() {
    publishReferencePolicy();
    String before = storageFingerprint();
    var p = preview.preview(quotation(Map.of("referenceAmountToDisburse", 950000)));
    var a = p.amounts();
    assertEquals(new BigDecimal("900000.00"), a.baseAmountToFinance());
    assertEquals(new BigDecimal("951750.00"), a.grossDisbursement());
    assertEquals(new BigDecimal("878500.00"), a.netCustomerProceeds());
    assertEquals(1, p.policy().version());
    assertEquals(service.version(product, 1).policyHash(), p.policy().policyHash());
    assertEquals(
        new BigDecimal("-1750.00"),
        p.blockers().stream()
            .filter(b -> b.code().equals("REFERENCE_AMOUNT_UNRECONCILED"))
            .findFirst()
            .orElseThrow()
            .amount());
    assertEquals(p, preview.preview(quotation(Map.of("referenceAmountToDisburse", 950000))));
    assertEquals(0, evidenceCalls.get());
    assertEquals(before, storageFingerprint());
  }

  @Test
  void renewalAndCollateralUseVerifiedNativeEvidenceOnly() {
    publishReferencePolicy();
    var p =
        preview.preview(
            quotation(Map.of("renewalLoanId", loan, "collateralSavingsAccountIds", List.of(tcg))));
    var a = p.amounts();
    assertEquals(new BigDecimal("200000.00"), a.renewalSettlementAmount());
    assertEquals(new BigDecimal("700000.00"), a.baseAmountToFinance());
    assertEquals(new BigDecimal("740250.00"), a.totalFinancedPrincipal());
    assertEquals(new BigDecimal("74025.00"), a.requiredLiquidCollateral());
    assertEquals(new BigDecimal("100000.00"), a.verifiedLiquidCollateral());
    assertEquals(new BigDecimal("0.00"), a.liquidCollateralShortfall());
    assertEquals(loan, p.renewal().loanId());
    assertEquals("NATIVE_PREPAYMENT_TEMPLATE", p.renewal().source());
    assertEquals(tcg, p.collateral().getFirst().savingsAccountId());
    assertEquals(2, evidenceCalls.get());

    payoffs.remove(loan);
    var missing = preview.preview(quotation(Map.of("renewalLoanId", loan)));
    assertFalse(missing.complete());
    assertNull(missing.amounts().baseAmountToFinance());
  }

  @Test
  void foreignIneligibleOrInactiveEvidenceIsRejectedBeforeNativeCalls() {
    publishReferencePolicy();
    for (long id : List.of(otherClientsLoan, closedLoan, ineligibleLoan, product + 99))
      assertEquals(
          "renewalLoanId",
          invalidField(() -> preview.preview(quotation(Map.of("renewalLoanId", id)))));
    for (long id : List.of(otherClientsTcg, inactiveTcg, ineligibleTcg, product + 99))
      assertEquals(
          "collateralSavingsAccountIds[0]",
          invalidField(
              () ->
                  preview.preview(quotation(Map.of("collateralSavingsAccountIds", List.of(id))))));
    assertEquals(0, evidenceCalls.get());
  }

  @Test
  void customersOutsideTheUsersOfficeHierarchyAreNotFound() {
    publishReferencePolicy();
    var branchOffice = mock(Office.class);
    when(branchOffice.getHierarchy()).thenReturn(".2.");
    AppUser branchUser = mock(AppUser.class);
    when(branchUser.getOffice()).thenReturn(branchOffice);
    when(security.authenticatedUser()).thenReturn(branchUser);
    assertEquals(
        new BigDecimal("951750.00"),
        preview.preview(quotation(Map.of())).amounts().grossDisbursement());
    assertThrows(
        ClientNotFoundException.class,
        () ->
            preview.preview(CreditFinancingPreviewFixtures.json(product, branchClient, Map.of())));
    assertThrows(
        ClientNotFoundException.class,
        () ->
            preview.preview(CreditFinancingPreviewFixtures.json(product, product + 99, Map.of())));
    assertEquals(0, evidenceCalls.get());
  }

  @Test
  void policyRevisionsChangeTheCalculationOnlyWhenTheyTakeEffect() {
    publishReferencePolicy();
    service.save(product, request(1, Map.of("downPayment.defaultPercentage", 20)));
    service.publish(product, publish(2, TODAY.plusDays(1)));
    String request = quotation(Map.of("-downPaymentPercentage", ""));
    var today = preview.preview(request);
    assertEquals(1, today.policy().version());
    assertEquals(new BigDecimal("100000.00"), today.amounts().downPaymentAmount());
    var stale =
        assertThrows(
            CreditFinancingPreviewService.PolicyVersionChanged.class,
            () -> preview.preview(quotation(Map.of("policyVersion", 2))));
    assertEquals(1, stale.effectiveVersion);

    businessDate(TODAY.plusDays(1));
    var tomorrow = preview.preview(request);
    assertEquals(2, tomorrow.policy().version());
    assertEquals(new BigDecimal("200000.00"), tomorrow.amounts().downPaymentAmount());
    assertNotEquals(today.previewHash(), tomorrow.previewHash());
    assertThrows(
        CreditFinancingPreviewService.PolicyVersionChanged.class,
        () -> preview.preview(quotation(Map.of("policyVersion", 1))));
  }

  @Test
  void nativeDriftAfterPublicationIsReportedAndCurrentNativeValuesAreUsed() {
    publishReferencePolicy();
    new JdbcTemplate(sources.get("one"))
        .update("UPDATE m_charge SET amount=6 WHERE id=?", ids.commissionCharge());
    var p = preview.preview(quotation(Map.of()));
    assertEquals(new BigDecimal("54000.00"), p.amounts().financedCharges());
    assertTrue(
        p.blockers().stream()
            .anyMatch(
                b ->
                    b.code().equals("NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION")
                        && b.type() == BlockerType.NATIVE));
  }

  @Test
  void productsWithoutAnEffectiveVersionAndOtherTenantsCannotBePreviewed() {
    service.save(product, request(0, Map.of()));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> preview.preview(quotation(Map.of())));
    service.publish(product, publish(1, TODAY.plusDays(3)));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> preview.preview(quotation(Map.of())));
    businessDate(TODAY.plusDays(3));
    assertEquals(1, preview.preview(quotation(Map.of())).policy().version());
    assertEquals(
        "currencyCode",
        invalidField(() -> preview.preview(quotation(Map.of("currencyCode", "USD")))));
    tenant("two", TODAY.plusDays(3));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> preview.preview(quotation(Map.of())));
  }

  @Test
  void approvedOriginationEvidenceCannotCrossTenantsWithIdenticalNativeIds() {
    publishReferencePolicy();
    var quote = preview.preview(quotation(Map.of()));
    var evidence = new CreditOriginationEvidence(jdbc);
    var selection =
        new CreditBonusAssessment.Selection(
            "COMMISSION_DISCOUNT",
            "ORIGINATION_COMMISSION",
            new BigDecimal("10"),
            "APP-" + product);
    String appraisal = "PROPERTY-" + product;
    String termsHash = CreditProductJson.sha256("fixture terms");
    jdbc.update(
        """
        INSERT INTO m_credit_property_valuation
          (reference,client_id,loan_product_id,currency_code,appraised_value,effective_from,valid_through,approved_by)
        VALUES(?,?,?,'MXN',550000,?,?,1)
        """,
        appraisal,
        client,
        product,
        TODAY,
        TODAY);
    jdbc.update(
        """
        INSERT INTO m_credit_bonus_approval
          (reference,client_id,loan_product_id,financing_hash,terms_hash,bonus_code,fee_code,
           percentage,effective_from,valid_through,approved_by)
        VALUES(?,?,?,?,?,?,?,?,?,?,1)
        """,
        selection.approvalReference(),
        client,
        product,
        quote.previewHash(),
        termsHash,
        selection.bonusCode(),
        selection.feeCode(),
        selection.percentage(),
        TODAY,
        TODAY);
    assertNotNull(evidence.valuation(appraisal, quote));
    assertEquals(
        1L,
        evidence.bonusApprover(selection.approvalReference(), quote, termsHash, selection, TODAY));
    tenant("two");
    assertNull(evidence.valuation(appraisal, quote));
    assertNull(
        evidence.bonusApprover(selection.approvalReference(), quote, termsHash, selection, TODAY));
  }
}
