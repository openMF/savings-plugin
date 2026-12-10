/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

class CreditProductPolicyPersistenceIntegrationTest extends CreditProductPolicyDatabaseSupport {
  JdbcTemplate tenantDb(String name) {
    return new JdbcTemplate(sources.get(name));
  }

  long rows(String table) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE loan_product_id=?", Long.class, product);
  }

  static List<String> codes(Readiness r, BlockerType type) {
    return r.blockers().stream().filter(b -> b.type() == type).map(Blocker::code).toList();
  }

  String invalidField(Runnable call) {
    var failure = assertThrows(PlatformApiDataValidationException.class, call::run);
    return failure.getErrors().getFirst().getParameterName();
  }

  @Test
  void legacyLoanProductsReadAsUnconfiguredAndKeepWorkingNatively() {
    String before = nativeFingerprint();
    var configuration = service.get(legacy);
    assertEquals(Status.UNCONFIGURED, configuration.status());
    assertEquals(0, configuration.revision());
    assertNull(configuration.policy());
    assertNull(configuration.readiness());
    assertEquals("MXN", configuration.nativeContext().product().currencyCode());
    var readiness = service.readiness(legacy);
    assertFalse(readiness.publishable());
    assertEquals(
        List.of("POLICY_NOT_CONFIGURED"), codes(readiness.readiness(), BlockerType.CONFIGURATION));
    assertEquals(List.of(), service.versions(legacy));
    assertEquals(List.of(), service.history(legacy, 0, 50));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class, () -> service.effective(legacy, null));
    assertThrows(CreditProductPolicyService.NotFound.class, () -> service.get(product + 99));
    assertEquals("loanProductId", invalidField(() -> service.get(0)));
    assertEquals(before, nativeFingerprint());
  }

  @Test
  void draftsAreCreatedUpdatedAndAudited() {
    var created = service.save(product, request(0, Map.of()));
    assertEquals(1, created.revision());
    assertEquals(Status.DRAFT, created.status());
    assertTrue(created.readiness().policyValid());
    assertTrue(created.readiness().configurationReady());
    assertFalse(created.readiness().nativeExecutionReady());
    assertEquals(List.of(), codes(created.readiness(), BlockerType.CONFIGURATION));
    assertTrue(
        codes(created.readiness(), BlockerType.EXECUTION)
            .contains("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"));
    assertEquals(
        List.of(ids.commissionCharge()), created.nativeContext().product().productChargeIds());
    assertEquals(
        0, new BigDecimal("16").compareTo(created.nativeContext().taxGroup().activePercentage()));

    var read = service.get(product);
    assertEquals(created.policy(), read.policy());
    assertEquals(created.readiness(), read.readiness());
    assertNull(read.latestVersion());

    when(actor.getId()).thenReturn(2L);
    var updated = service.save(product, request(1, Map.of("interestRate.defaultAnnualRate", 22)));
    assertEquals(2, updated.revision());
    assertEquals(
        0, new BigDecimal("22").compareTo(updated.policy().interestRate().defaultAnnualRate()));

    var history = service.history(product, 0, 50);
    assertEquals(
        List.of("UPDATE_DRAFT", "CREATE_DRAFT"), history.stream().map(Audit::operation).toList());
    var update = history.getFirst();
    assertEquals(List.of("interestRate"), update.changedFields());
    assertEquals(1, update.previousRevision());
    assertEquals(2, update.revision());
    assertEquals(2, update.actorId());
    assertEquals(TODAY, update.businessDate());
    assertNotNull(update.recordedAtUtc());
    assertEquals(created.policy(), update.previousPolicy());
    assertEquals(updated.policy(), update.newPolicy());
    var create = history.getLast();
    assertNull(create.previousPolicy());
    assertEquals(1, create.actorId());
    assertTrue(create.changedFields().containsAll(List.of("productCode", "fees", "gracePolicies")));
    assertEquals(1, service.history(product, 1, 1).size());
    assertEquals("UPDATE_DRAFT", service.history(product, 0, 1).getFirst().operation());
    assertEquals("pagination", invalidField(() -> service.history(product, 0, 201)));
    assertEquals("pagination", invalidField(() -> service.history(product, -1, 10)));
  }

  @Test
  void staleRevisionsConflictWithoutWriting() {
    service.save(product, request(0, Map.of()));
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.save(product, request(0, Map.of())));
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.save(product, request(2, Map.of())));
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.validate(product, request(0, Map.of())));
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.publish(product, publish(2, TODAY)));
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.publish(legacy, publish(1, TODAY)));
    assertEquals(1, rows("m_credit_product_policy_audit"));
    assertEquals(0, rows("m_credit_product_policy_version"));
    assertEquals(1, service.get(product).revision());
  }

  @Test
  void concurrentWritersSerializeOnTheNativeProduct() throws Exception {
    var tenant = ThreadLocalContextUtil.getTenant();
    Callable<Object> write =
        () -> {
          ThreadLocalContextUtil.setTenant(tenant);
          businessDate(TODAY);
          try {
            return service.save(product, request(0, Map.of()));
          } catch (RuntimeException e) {
            return e;
          } finally {
            ThreadLocalContextUtil.reset();
          }
        };
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<Object>> results = new ArrayList<>();
      for (int i = 0; i < 2; i++) results.add(pool.submit(write));
      List<Object> outcomes = new ArrayList<>();
      for (var f : results) outcomes.add(f.get());
      assertEquals(
          1,
          outcomes.stream().filter(Configuration.class::isInstance).count(),
          outcomes.toString());
      assertEquals(
          1,
          outcomes.stream().filter(CreditProductPolicyService.Conflict.class::isInstance).count(),
          outcomes.toString());
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, rows("m_credit_product_policy_audit"));
  }

  @Test
  void validationReportsReadinessWithoutWriting() {
    var result = service.validate(product, request(0, Map.of()));
    assertEquals(0, result.currentRevision());
    assertTrue(result.readiness().configurationReady());
    assertEquals(0, rows("m_credit_product_policy"));
    assertEquals(0, rows("m_credit_product_policy_audit"));
  }

  @Test
  void invalidNativeReferencesAreRejectedWithoutWriting() {
    String before = nativeFingerprint();
    var db = tenantDb("one");
    db.update(
        "INSERT INTO m_charge VALUES (?,'Penalty','MXN',1,1,1,1,0,true,true,false,NULL,NULL,NULL)",
        product + 50);
    db.update(
        "INSERT INTO m_charge VALUES (?,'Savings fee','MXN',1,2,1,1,0,false,true,false,NULL,NULL,NULL)",
        product + 51);
    db.update(
        "INSERT INTO m_charge VALUES (?,'Deleted','MXN',1,1,1,1,0,false,true,true,NULL,NULL,NULL)",
        product + 52);
    db.update("INSERT INTO m_savings_product VALUES (?,'Fixed deposit','MXN',200)", product + 53);
    assertThrows(
        CreditProductPolicyService.NotFound.class,
        () -> service.save(product + 99, request(0, Map.of())));
    assertEquals(
        "fees[0].chargeId",
        invalidField(
            () -> service.save(product, request(0, Map.of("fees[0].chargeId", product + 98)))));
    assertEquals(
        "fees[0].chargeId",
        invalidField(
            () -> service.save(product, request(0, Map.of("fees[0].chargeId", product + 50)))));
    assertEquals(
        "fees[0].chargeId",
        invalidField(
            () -> service.save(product, request(0, Map.of("fees[0].chargeId", product + 51)))));
    assertEquals(
        "fees[0].chargeId",
        invalidField(
            () -> service.save(product, request(0, Map.of("fees[0].chargeId", product + 52)))));
    assertEquals(
        "vat.taxGroupId",
        invalidField(
            () -> service.save(product, request(0, Map.of("vat.taxGroupId", product + 98)))));
    assertEquals(
        "renewal.eligibleLoanProductIds",
        invalidField(
            () ->
                service.save(
                    product,
                    request(0, Map.of("renewal.eligibleLoanProductIds", List.of(product + 98))))));
    assertEquals(
        "collateral.eligibleCollateralSavingsProductIds",
        invalidField(
            () ->
                service.save(
                    product,
                    request(
                        0,
                        Map.of(
                            "collateral.eligibleCollateralSavingsProductIds",
                            List.of(product + 53))))));
    assertEquals(
        "currencyCode",
        invalidField(() -> service.save(product, request(0, Map.of("currencyCode", "USD")))));
    assertEquals(0, rows("m_credit_product_policy"));
    assertEquals(0, rows("m_credit_product_policy_audit"));
    db.update("DELETE FROM m_charge WHERE id BETWEEN ? AND ?", product + 50, product + 52);
    db.update("DELETE FROM m_savings_product WHERE id=?", product + 53);
    assertEquals(before, nativeFingerprint());
  }

  @Test
  void nativeConfigurationBlockersPreserveTheDraftButBlockPublication() {
    tenantDb("one")
        .update(
            "UPDATE m_product_loan_configurable_attributes SET amortization_method_enum=false"
                + " WHERE loan_product_id=?",
            product);
    var saved = service.save(product, request(0, Map.of()));
    assertEquals(1, saved.revision());
    assertFalse(saved.readiness().configurationReady());
    assertEquals(
        List.of("NATIVE_AMORTIZATION_OVERRIDE_DISABLED:PD"),
        codes(saved.readiness(), BlockerType.CONFIGURATION));
    assertFalse(service.readiness(product).publishable());
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> service.publish(product, publish(1, TODAY)));
    assertEquals(
        "error.msg.credit.product.policy.not.publishable", failure.getGlobalisationMessageCode());
    assertTrue(
        failure
            .getErrors()
            .getFirst()
            .getDeveloperMessage()
            .startsWith("NATIVE_AMORTIZATION_OVERRIDE_DISABLED:PD"));
    assertEquals(0, rows("m_credit_product_policy_version"));
    // A product with only PF needs no override and can be published.
    var pfOnly =
        service.save(
            product,
            request(
                1,
                Map.of(
                    "supportedAmortizationTypes", List.of("PF"),
                    "accountOverrides.amortizationTypeSelectable", false,
                    "gracePolicies",
                        List.of(
                            Map.of(
                                "amortizationType",
                                "PF",
                                "graceMode",
                                "ZERO_PAYMENT",
                                "principalGracePeriods",
                                12,
                                "interestPaymentGracePeriods",
                                12,
                                "maximumPrincipalGracePeriods",
                                12,
                                "deferredInterestTreatment",
                                "DISTRIBUTE_EVENLY")))));
    assertTrue(pfOnly.readiness().configurationReady());
    assertEquals(1, service.publish(product, publish(2, TODAY)).version());
  }

  @Test
  void publishedVersionsAreImmutableAndResolvedByEffectiveDate() {
    String before = nativeFingerprint();
    service.save(product, request(0, Map.of()));
    assertTrue(service.readiness(product).publishable());
    assertEquals(
        "effectiveFrom",
        invalidField(() -> service.publish(product, publish(1, TODAY.minusDays(1)))));

    var first = service.publish(product, publish(1, TODAY));
    assertEquals(1, first.version());
    assertEquals(1, first.draftRevision());
    assertEquals(VersionStatus.EFFECTIVE, first.status());
    assertNull(first.effectiveTo());
    assertFalse(first.readinessAtPublication().nativeExecutionReady());
    String storedJson =
        jdbc.queryForObject(
            "SELECT policy_json FROM m_credit_product_policy_version WHERE loan_product_id=?",
            String.class,
            product);
    assertEquals(CreditProductJson.sha256(storedJson), first.policyHash());
    assertEquals(
        CreditProductJson.sha256(CreditProductJson.JSON.toJson(first.policy())),
        first.policyHash());
    assertFalse(service.readiness(product).publishable());
    assertThrows(
        CreditProductPolicyService.Conflict.class,
        () -> service.publish(product, publish(1, TODAY.plusDays(5))));

    service.save(product, request(1, Map.of("interestRate.defaultAnnualRate", 22)));
    assertEquals("effectiveFrom", invalidField(() -> service.publish(product, publish(2, TODAY))));
    var second = service.publish(product, publish(2, TODAY.plusDays(30)));
    assertEquals(VersionStatus.SCHEDULED, second.status());
    assertNotEquals(first.policyHash(), second.policyHash());

    var versions = service.versions(product);
    assertEquals(
        List.of(VersionStatus.EFFECTIVE, VersionStatus.SCHEDULED),
        versions.stream().map(VersionSummary::status).toList());
    assertEquals(TODAY.plusDays(29), versions.getFirst().effectiveTo());
    assertEquals(1, service.effective(product, TODAY.plusDays(29).toString()).version());
    assertEquals(2, service.effective(product, TODAY.plusDays(30).toString()).version());
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> service.effective(product, TODAY.minusDays(1).toString()));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class, () -> service.version(product, 3));
    assertEquals("asOf", invalidField(() -> service.effective(product, "31/12/2026")));
    // The historical version keeps its own policy after later draft edits.
    assertEquals(
        0,
        new BigDecimal("20")
            .compareTo(service.version(product, 1).policy().interestRate().defaultAnnualRate()));
    var configuration = service.get(product);
    assertEquals(2, configuration.latestVersion().version());
    assertEquals(1, configuration.effectiveVersion().version());

    businessDate(TODAY.plusDays(30));
    assertEquals(
        List.of(VersionStatus.SUPERSEDED, VersionStatus.EFFECTIVE),
        service.versions(product).stream().map(VersionSummary::status).toList());
    assertEquals(2, service.get(product).effectiveVersion().version());

    var publication = service.history(product, 0, 10).getFirst();
    assertEquals("PUBLISH", publication.operation());
    assertEquals(2L, publication.publishedVersion());
    assertEquals(TODAY.plusDays(30), publication.effectiveFrom());
    assertEquals(List.of(), publication.changedFields());

    for (String sql :
        List.of(
            "UPDATE m_credit_product_policy_version SET policy_hash='x' WHERE loan_product_id=?",
            "DELETE FROM m_credit_product_policy_version WHERE loan_product_id=?",
            "UPDATE m_credit_product_policy_audit SET operation='PUBLISH' WHERE loan_product_id=?",
            "DELETE FROM m_credit_product_policy_audit WHERE loan_product_id=?"))
      assertThrows(DataAccessException.class, () -> jdbc.update(sql, product), sql);
    assertEquals(first.policyHash(), service.version(product, 1).policyHash());
    assertEquals(before, nativeFingerprint());
  }

  @Test
  void productClosureIsCheckedAtTheEffectiveDate() {
    tenantDb("one")
        .update(
            "UPDATE m_product_loan SET close_date=? WHERE id=?",
            Date.valueOf(TODAY.plusDays(5)),
            product);
    service.save(product, request(0, Map.of()));
    assertEquals(1, service.publish(product, publish(1, TODAY.plusDays(5))).version());
    service.save(product, request(1, Map.of("interestRate.defaultAnnualRate", 22)));
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> service.publish(product, publish(2, TODAY.plusDays(6))));
    assertEquals(1, failure.getErrors().size());
    assertTrue(
        failure.getErrors().getFirst().getDeveloperMessage().startsWith("NATIVE_PRODUCT_CLOSED"));
  }

  @Test
  void nativeDriftNeverBreaksReadsButBlocksPublicationUntilResaved() {
    service.save(product, request(0, Map.of()));
    var db = tenantDb("one");
    db.update("UPDATE m_charge SET amount=6 WHERE id=?", ids.commissionCharge());
    var drifted = service.get(product).readiness();
    assertTrue(drifted.policyValid());
    assertTrue(drifted.nativeConfigurationChanged());
    assertEquals(
        List.of("NATIVE_CONFIGURATION_CHANGED_SINCE_SAVE"),
        codes(drifted, BlockerType.CONFIGURATION));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> service.publish(product, publish(1, TODAY)));
    var resaved = service.save(product, request(1, Map.of()));
    assertTrue(resaved.readiness().configurationReady());
    assertFalse(service.get(product).readiness().nativeConfigurationChanged());

    db.update("UPDATE m_charge SET is_deleted=true WHERE id=?", ids.insuranceCharge());
    var broken = service.get(product).readiness();
    assertFalse(broken.policyValid());
    assertEquals("POLICY_INVALID_AGAINST_NATIVE", broken.blockers().getFirst().code());
    assertTrue(broken.blockers().getFirst().detail().startsWith("fees[1].chargeId"));
    db.update("UPDATE m_charge SET is_deleted=false WHERE id=?", ids.insuranceCharge());

    db.update("UPDATE m_product_loan SET currency_code='USD' WHERE id=?", product);
    var foreign = service.readiness(product);
    assertFalse(foreign.publishable());
    assertTrue(foreign.readiness().blockers().getFirst().detail().startsWith("currencyCode"));
    db.update("UPDATE m_product_loan SET currency_code='MXN' WHERE id=?", product);
  }

  @Test
  void tenantsNeverSeeEachOthersPolicies() {
    service.save(product, request(0, Map.of()));
    service.publish(product, publish(1, TODAY));
    tenant("two");
    assertEquals(Status.UNCONFIGURED, service.get(product).status());
    assertEquals(List.of(), service.versions(product));
    assertEquals(List.of(), service.history(product, 0, 50));
    assertThrows(
        CreditProductPolicyService.VersionNotFound.class,
        () -> service.effective(product, TODAY.toString()));
    var other = service.save(product, request(0, Map.of("productCode", "CSIMPLE")));
    assertEquals(1, other.revision());
    tenant("one");
    assertEquals("CSAF", service.get(product).policy().productCode());
    assertEquals(
        "CSIMPLE",
        tenantDb("two")
            .queryForObject(
                "SELECT product_code FROM m_credit_product_policy WHERE loan_product_id=?",
                String.class,
                product));
    assertEquals(
        0L,
        tenantDb("two")
            .queryForObject(
                "SELECT count(*) FROM m_credit_product_policy_version WHERE loan_product_id=?",
                Long.class,
                product));
  }

  @Test
  void callsWithoutAKnownTenantFailClosedWithoutWriting() {
    // Through the transaction proxy the tenant-routed connection fails before authorization runs;
    // CreditProductPolicyServiceTest covers the service's own missing-tenant AccessDeniedException.
    ThreadLocalContextUtil.reset();
    assertThrows(RuntimeException.class, () -> service.get(product));
    assertThrows(RuntimeException.class, () -> service.save(product, request(0, Map.of())));
    var unknown = mock(FineractPlatformTenant.class);
    when(unknown.getTenantIdentifier()).thenReturn("three");
    ThreadLocalContextUtil.setTenant(unknown);
    businessDate(TODAY);
    assertThrows(RuntimeException.class, () -> service.save(product, request(0, Map.of())));
    for (String name : List.of("one", "two"))
      assertEquals(
          0L,
          tenantDb(name)
              .queryForObject(
                  "SELECT count(*) FROM m_credit_product_policy WHERE loan_product_id=?",
                  Long.class,
                  product));
  }
}
