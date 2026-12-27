/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.LimitExceeded;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TreasuryConfigurationValidatorTest {

  private static TreasuryConfiguration parse(String json) {
    return CreditProductJson.parse(
        json, TreasuryConfiguration.class, 65_536, TreasuryErrors::invalid);
  }

  private static List<String> problems(Map<String, ?> changes) {
    try {
      TreasuryConfigurationValidator.validate(
          parse(TreasuryFixtures.json(changes)),
          TreasuryFixtures.TIMEZONE,
          TreasuryFixtures.CURRENCIES);
      return List.of();
    } catch (PlatformApiDataValidationException e) {
      return e.getErrors().stream().map(ApiParameterError::getParameterName).distinct().toList();
    }
  }

  private static Map<String, Object> change(String path, Object value) {
    Map<String, Object> changes = new HashMap<>();
    changes.put(path, value);
    return changes;
  }

  @Test
  void aCompleteConfigurationIsAccepted() {
    assertEquals(List.of(), problems(Map.of()));
  }

  @Test
  void everythingIsDisabledUnlessStated() {
    var configuration =
        parse("{\"schemaVersion\": 1, \"businessTimezone\": \"America/Mexico_City\"}");
    TreasuryConfigurationValidator.validate(
        configuration, TreasuryFixtures.TIMEZONE, TreasuryFixtures.CURRENCIES);
    assertFalse(configuration.treasuryEnabled());
    assertFalse(configuration.hostToHost().enabled());
    assertEquals(Environment.DISABLED, configuration.hostToHost().environment());
    assertEquals(15, configuration.hostToHost().agentIntervalMinutes());
    assertFalse(configuration.dailyBatch().enabled());
    assertFalse(configuration.transmissionEnabled());
    assertEquals(
        LimitExceeded.PROHIBITED,
        TreasuryFixtures.configuration(change("authorization.limitExceeded", null))
            .authorization()
            .limitExceeded());
  }

  @Test
  void transmissionNeedsTreasuryHostToHostAndAnEnvironment() {
    assertTrue(TreasuryFixtures.configuration(Map.of()).transmissionEnabled());
    assertFalse(
        TreasuryFixtures.configuration(change("treasuryEnabled", false)).transmissionEnabled());
    assertFalse(
        TreasuryFixtures.configuration(change("hostToHost.enabled", null)).transmissionEnabled());
    assertFalse(
        TreasuryFixtures.configuration(change("hostToHost.environment", null))
            .transmissionEnabled());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "-----BEGIN PGP PRIVATE KEY BLOCK-----",
        "https://user:secret@bank.example/path",
        "sftp://bank.example",
        "vault:treasury/key?token=abc",
        "plain-password",
        "vault:"
      })
  void secretsAndUrlsAreNotReferences(String value) {
    for (String field :
        List.of(
            "hostToHost.transportProfileReference",
            "hostToHost.encryptionKeyReference",
            "hostToHost.signingKeyReference",
            "hostToHost.certificateReference"))
      assertEquals(List.of(field), problems(change(field, value)));
  }

  @Test
  void unknownFieldsSuchAsCredentialsAreRefused() {
    var failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> problemsStrictly(change("hostToHost.password", "secret")));
    assertEquals("hostToHost.password", failure.getErrors().getFirst().getParameterName());
    assertFalse(failure.getErrors().getFirst().getDeveloperMessage().contains("secret"));
  }

  private static void problemsStrictly(Map<String, ?> changes) {
    parse(TreasuryFixtures.json(changes));
  }

  @ParameterizedTest
  @CsvSource({
    "schemaVersion,                             2,                    schemaVersion",
    "businessTimezone,                          UTC,                  businessTimezone",
    "hostToHost.agentIntervalMinutes,           0,                    hostToHost.agentIntervalMinutes",
    "hostToHost.agentIntervalMinutes,           1441,                 hostToHost.agentIntervalMinutes",
    "hostToHost.fileRetentionDays,              0,                    hostToHost.fileRetentionDays",
    "dailyBatch.cutoffTime,                     25:00,                dailyBatch.cutoffTime",
    "dailyBatch.authorizationDeadline,          11:00,                dailyBatch",
    "dailyBatch.transmissionTime,               13:00,                dailyBatch",
    "accounts.0.reference,                      012180001234567897,   accounts[0].reference",
    "accounts.0.reference,                      CLABE:012180001234567897, accounts[0].reference",
    "accounts.0.currencyCode,                   EUR,                  accounts[0].currencyCode",
    "services.0.classification,                 ADMINISTRATIVE,       services[0].classification",
    "services.0.accountReference,               BANORTE-OPERATING,    services[0].accountReference",
    "services.0.limits.maximumTransactionAmount, 0,                   services[0].limits.maximumTransactionAmount",
    "services.0.limits.maximumTransactionAmount, 2000.01,             services[0].limits.maximumTransactionAmount",
    "services.0.limits.maximumBatchAmount,      2000.001,             services[0].limits.maximumBatchAmount",
    "services.0.limits.warningBatchAmount,      2000.01,              services[0].limits.warningBatchAmount",
    "services.0.limits.maximumBatchItems,       0,                    services[0].limits.maximumBatchItems",
    "classificationRules.0.transactionType,     UNCLASSIFIED,         classificationRules[0].transactionType"
  })
  void invalidValuesAreReported(String path, String value, String field) {
    Object typed =
        value.matches("[0-9]{1,6}(\\.[0-9]+)?")
            ? value.contains(".") ? new BigDecimal(value) : (Object) Integer.valueOf(value)
            : value;
    var problems = problems(change(path, typed));
    assertTrue(problems.contains(field), problems.toString());
  }

  @Test
  void limitsHaveNoDefaults() {
    assertEquals(List.of("services[0].limits"), problems(change("services.0.limits", null)));
    for (String limit :
        List.of(
            "maximumTransactionAmount",
            "maximumBatchAmount",
            "warningBatchAmount",
            "maximumBatchItems"))
      assertEquals(
          List.of("services[0].limits." + limit),
          problems(change("services.0.limits." + limit, null)));
  }

  @Test
  void exceptionsNeedAFinalLimit() {
    for (String ceiling :
        List.of("ceilingTransactionAmount", "ceilingBatchAmount", "ceilingBatchItems")) {
      assertEquals(
          List.of("services[0].limits." + ceiling),
          problems(change("services.0.limits." + ceiling, null)));
      var changes = change("services.0.limits." + ceiling, null);
      changes.put("authorization.limitExceeded", "PROHIBITED");
      assertEquals(List.of(), problems(changes), "without exceptions the maximum is final");
    }
    assertEquals(
        List.of("services[0].limits.ceilingBatchAmount"),
        problems(change("services.0.limits.ceilingBatchAmount", 1999)).subList(0, 1));
    assertEquals(
        List.of("services[0].limits.ceilingBatchItems"),
        problems(change("services.0.limits.ceilingBatchItems", 2)));
    assertEquals(
        List.of("services[0].limits.ceilingTransactionAmount"),
        problems(change("services.0.limits.ceilingTransactionAmount", 6000.01)));
  }

  @Test
  void everyCurrencyInUseNeedsOneDailyLimitForAllGroups() {
    assertEquals(List.of("dailyLimits"), problems(change("dailyLimits", null)));
    assertEquals(
        List.of("dailyLimits"), problems(change("dailyLimits.2.classification", "CUSTOMER")));
    assertEquals(
        List.of("dailyLimits"), problems(change("dailyLimits.1.classification", null)), "twice");
    for (String field : List.of("warningAmount", "maximumAmount", "maximumOperations"))
      assertEquals(
          List.of("dailyLimits[0]." + field), problems(change("dailyLimits.0." + field, null)));
    for (String field : List.of("ceilingAmount", "ceilingOperations"))
      assertEquals(
          List.of("dailyLimits[0]." + field), problems(change("dailyLimits.0." + field, null)));
    assertEquals(
        List.of("dailyLimits[1].classification"),
        problems(change("dailyLimits.1.classification", "ADMINISTRATIVE")));
    assertEquals(
        List.of("dailyLimits[1].warningAmount"),
        problems(change("dailyLimits.1.warningAmount", new BigDecimal("3000.01"))));
    assertTrue(
        problems(change("dailyLimits.1.currencyCode", "EUR"))
            .contains("dailyLimits[1].currencyCode"));
  }

  @Test
  void hostToHostNeedsTheBankServiceOfEachFile() {
    assertEquals(
        List.of("services[0].bankService"), problems(change("services.0.bankService", null)));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> problemsStrictly(change("services.0.bankService", "NOMINA")),
        "payroll is not a bank service here");
  }

  @Test
  void customerFundsAreNeverSharedWithAnotherGroup() {
    assertEquals(
        List.of("accounts[0].classifications"),
        problems(change("accounts.0.classifications", List.of("CUSTOMER", "ENTITY"))));
    assertEquals(
        List.of("accounts[0].classifications"),
        problems(change("accounts.0.classifications", List.of("CUSTOMER", "CREDIT_ACCESSORY"))));
  }

  @Test
  void servicesOnlyCarryOutgoingPaymentsOfTheirOwnGroup() {
    for (String type :
        List.of(
            "PAYROLL",
            "UNCLASSIFIED",
            "SUPPLIER_PAYMENT",
            "REFERENCED_DEPOSIT",
            "STP_OUTGOING",
            "CREDIT_ACCESSORY"))
      assertEquals(
          List.of("services[0].transactionTypes"),
          problems(change("services.0.transactionTypes", List.of("CUSTOMER_WITHDRAWAL", type))),
          type);
  }

  @Test
  void enablingHostToHostNeedsAllItsReferences() {
    assertEquals(List.of("hostToHost"), problems(change("hostToHost.signingKeyReference", null)));
    assertEquals(
        List.of("hostToHost.environment"), problems(change("hostToHost.environment", null)));
    assertEquals(
        List.of("hostToHost.fileRetentionDays"),
        problems(change("hostToHost.fileRetentionDays", null)));
    assertEquals(List.of("hostToHost.enabled"), problems(change("treasuryEnabled", false)));
  }

  @Test
  void ambiguousRulesAndDuplicatesAreRefused() {
    assertEquals(
        List.of("classificationRules"),
        problems(change("classificationRules.1.sourceCategory", "DEPOSIT")));
    assertEquals(
        List.of("services.code"), problems(change("services.1.code", "CUSTOMER_PAYMENTS")));
  }

  @Test
  void amountsAreRefusedRatherThanRounded() {
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> TreasuryInput.amount("amount", new BigDecimal("10.001"), 2));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> TreasuryInput.amount("amount", new BigDecimal("0"), 2));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> TreasuryInput.amount("amount", new BigDecimal("10000000000000"), 2));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> TreasuryInput.amount("amount", BigDecimal.ONE, null));
    assertEquals(
        new BigDecimal("10.010"), TreasuryInput.amount("amount", new BigDecimal("10.010"), 2));
  }

  private static List<String> stpProblems(Map<String, ?> changes) {
    return problems(TreasuryFixtures.stp("stp:test", "TEST-STP-1", changes));
  }

  @Test
  void stpIsAChannelOfItsOwnAndOffUnlessStated() {
    assertFalse(TreasuryFixtures.configuration(Map.of()).stpEnabled());
    var both = TreasuryFixtures.stp("stp:test", "TEST-STP-1", Map.of());
    assertEquals(List.of(), problems(both));
    assertTrue(TreasuryFixtures.configuration(both).stpEnabled());
    assertEquals(List.of(), stpProblems(change("hostToHost.enabled", false)));
    assertFalse(
        TreasuryFixtures.configuration(
                TreasuryFixtures.stp("stp:test", "TEST-STP-1", change("treasuryEnabled", false)))
            .stpEnabled());
  }

  @Test
  void stpNeedsEveryDecisionThatHasNoDefault() {
    for (String field :
        List.of(
            "stp.environment",
            "stp.profileReference",
            "stp.contractVersion",
            "stp.accountIdentifier"))
      assertTrue(stpProblems(change(field, null)).contains(field), field);
    for (String reference : List.of("https://stp.example/ws", "vault:stp", "stp:"))
      assertEquals(
          List.of("stp.profileReference"), stpProblems(change("stp.profileReference", reference)));
    assertEquals(
        List.of("classificationRules"),
        stpProblems(change("classificationRules.4.sourceCategory", "ELSEWHERE")));
  }

  @Test
  void aServiceBelongsToOneChannel() {
    assertEquals(
        List.of("services[4].bankService"),
        stpProblems(change("services.4.bankService", "PROVEEDORES")));
    assertEquals(
        List.of("services[4].layoutVersion"),
        stpProblems(change("services.4.layoutVersion", "TEST-PP-1")));
    assertEquals(
        List.of("services[4].transactionTypes", "services[4].channel"),
        stpProblems(change("services.4.channel", "INTERNAL")));
    assertEquals(
        List.of("services[0].transactionTypes"),
        stpProblems(change("services.0.transactionTypes", List.of("STP_OUTGOING"))),
        "an STP payment cannot travel in a file to the bank");
    assertEquals(
        List.of("services[4].transactionTypes"),
        stpProblems(change("services.4.transactionTypes", List.of("PAYROLL"))));
    assertTrue(
        stpProblems(change("services.4.accountReference", "BANORTE-CUSTOMERS"))
            .contains("services[4].accountReference"));
  }
}
