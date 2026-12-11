/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.ComponentStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeComparisonStatus;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeSchedule;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.NativeTerms;
import org.apache.fineract.creditproduct.CreditProductPolicyData.DeferredInterestTreatment;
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
 * Real PostgreSQL tenants with the published policy from PR 01, the financing preview from PR 02
 * and native tax configuration. The native schedule service is recorded here; the native HTTP test
 * calls the real one.
 */
class CreditAmortizationPreviewPersistenceIntegrationTest
    extends CreditProductPolicyDatabaseSupport {
  final List<NativeTerms> nativeCalls = new ArrayList<>();
  CreditAmortizationPreviewService amortization;
  long client, branchClient;

  @BeforeAll
  static void quotationSchema() throws Exception {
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
      for (int run = 0; run < 2; run++) {
        migrate(entry.getValue(), "110-credit-financing-preview.xml");
        migrate(entry.getValue(), "111-credit-amortization-preview.xml");
      }
      assertEquals(
          List.of(
              Map.of(
                  "grouping", "portfolio",
                  "entity_name", "CREDIT_AMORTIZATION_PREVIEW",
                  "action_name", "CALCULATE",
                  "can_maker_checker", false)),
          j.queryForList(
              "SELECT grouping,entity_name,action_name,can_maker_checker FROM m_permission"
                  + " WHERE code='CALCULATE_CREDIT_AMORTIZATION_PREVIEW'"));
      MoneyHelper.initializeTenantRoundingMode(entry.getKey(), RoundingMode.HALF_EVEN.ordinal());
    }
  }

  static void migrate(DataSource ds, String part) throws Exception {
    try (var connection = ds.getConnection()) {
      var db =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var lb =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/" + part,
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
  void amortizationService() {
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".");
    when(actor.getOffice()).thenReturn(office);
    var financing =
        new CreditFinancingPreviewService(
            security,
            new CreditProductNativeAccess(jdbc),
            new CreditProductPolicyVersions(jdbc),
            new CreditFinancingPreviewAccess(jdbc),
            mock(CreditFinancingEvidence.class),
            new CreditFinancingPreviewValidation());
    amortization =
        new CreditAmortizationPreviewService(
            security,
            financing,
            new CreditAmortizationPreviewValidation(),
            terms -> {
              nativeCalls.add(terms);
              return new NativeSchedule(null, "NATIVE_SCHEDULE_FAILED:recorded");
            },
            new CreditBonusAssessment(null));
    client = product + 60;
    branchClient = product + 61;
    for (var ds : sources.values())
      new JdbcTemplate(ds)
          .update("INSERT INTO m_client(id,office_id) VALUES (?,2),(?,3)", client, branchClient);
  }

  @Test
  void costAccountingVerifiesOnlyUsableMappingsFromTheAuthenticatedTenant() {
    publish(Map.of(), 0, 1, TODAY);
    var accounting = new CreditCostAccounting(jdbc);
    // Loan portfolio and payment accounts must be active detail assets, income is classification 4.
    jdbc.update("UPDATE m_product_loan SET accounting_type=2 WHERE id=?", product);
    jdbc.update(
        "INSERT INTO acc_gl_account VALUES (1,false,1,1),(2,false,1,4),(3,false,1,2),"
            + "(4,true,1,4) ON CONFLICT (id) DO NOTHING");
    jdbc.update(
        "INSERT INTO acc_product_mapping(financial_account_type,gl_account_id,product_type,product_id)"
            + " VALUES (1,1,1,?),(2,1,1,?),(3,2,1,?),(4,2,1,?),(5,2,1,?),(11,3,1,?)",
        product,
        product,
        product,
        product,
        product,
        product);
    var quote = amortization.preview(quotation());
    var readiness = accounting.assess(quote);
    assertTrue(readiness.allocationVerified());
    assertTrue(readiness.requiredMappingsVerified());
    assertFalse(readiness.executionVerified());
    jdbc.update(
        "INSERT INTO acc_product_mapping(financial_account_type,charge_id,gl_account_id,product_type,product_id)"
            + " VALUES (4,?,4,1,?)",
        ids.commissionCharge(),
        product);
    var invalid = accounting.assess(quote);
    assertFalse(invalid.requiredMappingsVerified());
    assertTrue(
        invalid.blockers().stream()
            .anyMatch(
                b ->
                    b.code().equals("NATIVE_FEE_GL_MAPPING_UNVERIFIED:" + ids.commissionCharge())));

    tenant("two");
    jdbc.update(
        "UPDATE m_product_loan SET loan_transaction_strategy_code='advanced-payment-allocation-strategy' WHERE id=?",
        product);
    var other = accounting.assess(quote);
    assertFalse(other.allocationVerified());
    assertFalse(other.requiredMappingsVerified());
    assertTrue(other.mappings().isEmpty());
  }

  void publish(Map<String, ?> changes, long revision, long version, java.time.LocalDate from) {
    service.save(product, request(revision, changes));
    service.publish(product, publish(version, from));
  }

  String quotation(Map<String, ?> financing, Map<String, ?> schedule) {
    return CreditAmortizationPreviewFixtures.json(
        CreditFinancingPreviewFixtures.json(product, client, financing), schedule);
  }

  String quotation() {
    return quotation(Map.of(), Map.of());
  }

  String storageFingerprint() {
    var rows = new StringBuilder(nativeFingerprint());
    for (String table :
        List.of(
            "m_credit_product_policy",
            "m_credit_product_policy_version",
            "m_credit_product_policy_audit",
            "m_tax_group",
            "m_tax_component",
            "m_tax_group_mappings",
            "m_permission",
            "m_loan",
            "m_savings_account",
            "m_client"))
      rows.append(jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1").toString());
    return rows.toString();
  }

  @Test
  void referenceScheduleUsesThePublishedVersionAndFinancedPrincipalWithoutWriting() {
    publish(Map.of(), 0, 1, TODAY);
    String before = storageFingerprint();
    var p = amortization.preview(quotation());
    var s = p.schedule();
    assertEquals(new BigDecimal("951750.00"), p.financing().amounts().totalFinancedPrincipal());
    assertEquals(p.financing().amounts().totalFinancedPrincipal(), s.financedPrincipal());
    assertEquals(1, p.policy().version());
    assertEquals(service.version(product, 1).policyHash(), p.policy().policyHash());
    assertEquals(ComponentStatus.APPLIED, s.interestVat().status());
    assertEquals(0, new BigDecimal("16").compareTo(s.interestVat().rate()));
    assertEquals("NATIVE_TAX_GROUP:" + ids.taxGroup(), s.interestVat().source());
    assertEquals(
        DeferredInterestTreatment.DISTRIBUTE_EVENLY, s.terms().deferredInterestTreatment());
    assertEquals(new BigDecimal("190350.00"), s.totals().deferredInterest());
    assertEquals(0, s.totals().finalOutstandingPrincipal().signum());
    assertEquals(NativeComparisonStatus.NOT_EQUIVALENT, p.nativeComparison().status());
    assertEquals(p, amortization.preview(quotation()));
    assertEquals(
        p.financing().previewHash(),
        amortization
            .preview(
                quotation(Map.of(), Map.of("financingPreviewHash", p.financing().previewHash())))
            .financing()
            .previewHash());
    assertEquals(List.of(), nativeCalls);
    assertEquals(before, storageFingerprint());
  }

  @Test
  void interestVatIsTheNativeTaxRateOnTheCalculationDate() {
    publish(Map.of(), 0, 1, TODAY);
    var one = new JdbcTemplate(sources.get("one"));
    one.update("UPDATE m_tax_component SET percentage=8 WHERE id=?", ids.taxGroup());
    var s = amortization.preview(quotation()).schedule();
    assertEquals(0, new BigDecimal("8").compareTo(s.interestVat().rate()));
    var p13 = s.periods().get(12);
    assertEquals(
        p13.interest()
            .add(p13.deferredInterest())
            .multiply(new BigDecimal("0.08"))
            .setScale(2, RoundingMode.HALF_EVEN),
        p13.interestVat());

    one.update(
        "UPDATE m_tax_group_mappings SET end_date=? WHERE tax_group_id=?",
        TODAY.minusDays(1),
        ids.taxGroup());
    var unavailable = amortization.preview(quotation());
    assertEquals(ComponentStatus.UNAVAILABLE, unavailable.schedule().interestVat().status());
    assertNull(unavailable.schedule().totals().payments());
    assertFalse(unavailable.complete());
    assertTrue(
        unavailable.blockers().stream()
            .anyMatch(b -> b.code().equals("INTEREST_VAT_RATE_UNAVAILABLE")));
  }

  @Test
  void revisionsApplyOnlyFromTheirEffectiveDateAndStaleInputsAreRefused() {
    publish(Map.of(), 0, 1, TODAY);
    publish(
        Map.of("gracePolicies[0].deferredInterestTreatment", "COLLECT_AT_FIRST_INSTALLMENT"),
        1,
        2,
        TODAY.plusDays(1));
    var today = amortization.preview(quotation());
    assertEquals(1, today.policy().version());
    assertEquals(
        DeferredInterestTreatment.DISTRIBUTE_EVENLY,
        today.schedule().terms().deferredInterestTreatment());

    businessDate(TODAY.plusDays(1));
    var stale =
        assertThrows(
            CreditFinancingPreviewService.PolicyVersionChanged.class,
            () -> amortization.preview(quotation(Map.of("policyVersion", 1), Map.of())));
    assertEquals(2, stale.effectiveVersion);
    var changed =
        assertThrows(
            CreditAmortizationPreviewService.FinancingChanged.class,
            () ->
                amortization.preview(
                    quotation(
                        Map.of(),
                        Map.of("financingPreviewHash", today.financing().previewHash()))));
    var tomorrow = amortization.preview(quotation());
    assertEquals(tomorrow.financing().previewHash(), changed.currentHash);
    assertEquals(2, tomorrow.policy().version());
    assertEquals(
        DeferredInterestTreatment.COLLECT_AT_FIRST_INSTALLMENT,
        tomorrow.schedule().terms().deferredInterestTreatment());
    assertEquals(
        tomorrow.schedule().totals().deferredInterest(),
        tomorrow.schedule().periods().get(12).deferredInterest());
  }

  @Test
  void tenantsAndOfficesAreIsolated() {
    publish(Map.of(), 0, 1, TODAY);
    tenant("two");
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class, () -> amortization.preview(quotation()));
    publish(Map.of("interestRate.defaultAnnualRate", 24), 0, 1, TODAY);
    assertEquals(
        0,
        new BigDecimal("24")
            .compareTo(amortization.preview(quotation()).schedule().terms().annualInterestRate()));
    tenant("one");
    assertEquals(
        0,
        new BigDecimal("20")
            .compareTo(amortization.preview(quotation()).schedule().terms().annualInterestRate()));

    var branchOffice = mock(Office.class);
    when(branchOffice.getHierarchy()).thenReturn(".2.");
    AppUser branchUser = mock(AppUser.class);
    when(branchUser.getOffice()).thenReturn(branchOffice);
    when(security.authenticatedUser()).thenReturn(branchUser);
    assertNotNull(amortization.preview(quotation()).schedule());
    assertThrows(
        ClientNotFoundException.class,
        () ->
            amortization.preview(
                CreditAmortizationPreviewFixtures.json(product, branchClient, Map.of())));
  }

  @Test
  void nativelyExpressiblePoliciesAreSentToTheNativeCalculation() {
    publish(
        Map.of(
            "vat.applyToInterest",
            false,
            "vat.applyToFees",
            true,
            "gracePolicies[0].graceMode",
            "INTEREST_ONLY",
            "gracePolicies[0].interestPaymentGracePeriods",
            0,
            "gracePolicies[0].deferredInterestTreatment",
            "NOT_APPLICABLE"),
        0,
        1,
        TODAY);
    String before = storageFingerprint();
    var p = amortization.preview(quotation());
    assertEquals(NativeComparisonStatus.UNAVAILABLE, p.nativeComparison().status());
    assertEquals("NATIVE_SCHEDULE_FAILED:recorded", p.nativeComparison().reasons().getFirst());
    var terms = nativeCalls.getFirst();
    assertEquals(product, terms.loanProductId());
    assertEquals(client, terms.clientId());
    assertEquals(p.schedule().financedPrincipal(), terms.principal());
    assertEquals(before, storageFingerprint());
  }

  @Test
  void decreasingPaymentsPayInterestAndNativeVatDuringGrace() {
    publish(Map.of(), 0, 1, TODAY);
    String before = storageFingerprint();
    var p = amortization.preview(quotation(Map.of(), Map.of("amortizationType", "PD")));
    var s = p.schedule();
    assertEquals(CreditProductPolicyData.AmortizationType.PD, s.terms().amortizationType());
    assertEquals(CreditProductPolicyData.GraceMode.INTEREST_ONLY, s.terms().graceMode());
    assertEquals(new BigDecimal("951750.00"), s.financedPrincipal());
    var grace = s.periods().getFirst();
    assertEquals(new BigDecimal("15862.50"), grace.interest());
    assertEquals(0, new BigDecimal("2538.00").compareTo(grace.interestVat()));
    assertEquals(0, s.totals().deferredInterest().signum());
    assertEquals(new BigDecimal("19828.12"), s.principalInstallment());
    assertEquals(1, nativeCalls.size());
    assertEquals(0, nativeCalls.getFirst().amortizationMethod());
    assertEquals(NativeComparisonStatus.UNAVAILABLE, p.nativeComparison().status());
    assertEquals(before, storageFingerprint());
  }
}
