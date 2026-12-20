/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.financialpanel.data.FinancialPanelHistoryData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelSummaryData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.service.FinancialPanelValidation.TaskKey;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FinancialPanelRulesTest {

  private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 12, 18);

  @ParameterizedTest
  @CsvSource({
    "0, NONE",
    "1, YELLOW",
    "5, YELLOW",
    "6, ORANGE",
    "10, ORANGE",
    "11, RED",
    "400, RED"
  })
  void agingBoundariesFollowTheTrafficLight(final long days, final String light) {
    final OffsetDateTime lastAction =
        BUSINESS_DATE.minusDays(days).atTime(23, 59).atOffset(java.time.ZoneOffset.UTC);

    final var aging = FinancialPanelAging.of(lastAction, BUSINESS_DATE, "NO_RECORDED_ACTION");

    assertEquals(days, aging.daysSinceLastAction());
    assertEquals(light, aging.trafficLight());
    assertEquals("LAST_RECORDED_ACTION", aging.basis());
    assertEquals("CALENDAR_DAYS", aging.unit());
    assertNull(aging.unknownReason());
  }

  @Test
  void agingCountsCalendarDaysOfTheUtcInstant() {
    // 2026-12-17T20:00-06:00 is 2026-12-18 in UTC: zero days, whatever the server zone.
    final var aging =
        FinancialPanelAging.of(
            OffsetDateTime.parse("2026-12-17T20:00:00-06:00"), BUSINESS_DATE, "NO_RECORDED_ACTION");
    assertEquals(0L, aging.daysSinceLastAction());
    assertEquals("NONE", aging.trafficLight());
  }

  @Test
  void missingOrFutureEvidenceIsUnknownNeverZero() {
    final var missing =
        FinancialPanelAging.of(null, BUSINESS_DATE, "NO_COLLECTION_ACTION_RECORDED");
    assertEquals("UNKNOWN", missing.trafficLight());
    assertNull(missing.daysSinceLastAction());
    assertEquals("NO_COLLECTION_ACTION_RECORDED", missing.unknownReason());

    final var future =
        FinancialPanelAging.of(
            OffsetDateTime.parse("2026-12-19T00:00:00Z"), BUSINESS_DATE, "NO_RECORDED_ACTION");
    assertEquals("UNKNOWN", future.trafficLight());
    assertEquals("ACTION_AFTER_BUSINESS_DATE", future.unknownReason());

    final var current =
        FinancialPanelAging.notApplicable(
            OffsetDateTime.parse("2026-12-01T00:00:00Z"), BUSINESS_DATE);
    assertEquals("NOT_APPLICABLE", current.trafficLight());
    assertEquals(17L, current.daysSinceLastAction());
  }

  @Test
  void originationStagesMapToTheirPanelSection() {
    assertEquals(FinancialPanelSection.PROSPECTS, FinancialPanelSection.ofOriginationStage(null));
    assertEquals(
        FinancialPanelSection.PROSPECTS,
        FinancialPanelSection.ofOriginationStage(CreditOriginationStageCode.ONBOARDING.name()));
    assertEquals(
        FinancialPanelSection.PROSPECTS,
        FinancialPanelSection.ofOriginationStage(CreditOriginationStageCode.COMPLIANCE.name()));
    for (CreditOriginationStageCode stage :
        List.of(
            CreditOriginationStageCode.PARAMETRIC_SCORE,
            CreditOriginationStageCode.FILE_INTEGRATION,
            CreditOriginationStageCode.CREDIT_ANALYSIS,
            CreditOriginationStageCode.APPROVAL,
            CreditOriginationStageCode.LEGAL_INSTRUMENTATION,
            CreditOriginationStageCode.DISBURSEMENT)) {
      assertEquals(
          FinancialPanelSection.CREDITS, FinancialPanelSection.ofOriginationStage(stage.name()));
      assertTrue(FinancialPanelSection.CREDITS.isStage(stage.name()));
    }
    assertTrue(FinancialPanelSection.PROSPECTS.isStage("KYC_VERIFICATION"));
    assertTrue(FinancialPanelSection.COLLECTIONS.isStage("IN_ARREARS"));
  }

  @Test
  void taskRequestsDefaultToInactivityDescending() {
    final var validated = FinancialPanelValidation.tasks(new FinancialPanelTasksRequest());
    assertTrue(validated.criteria().descending());
    assertEquals(0, validated.criteria().offset());
    assertEquals(50, validated.criteria().limit());
    assertEquals("daysSinceLastAction", validated.filters().orderBy());
    assertEquals("DESC", validated.filters().sortOrder());
  }

  @Test
  void taskRequestsRejectUnknownOrInconsistentFilters() {
    assertInvalid(request -> request.setSection("LOANS"));
    assertInvalid(request -> request.setStage("NOT_A_STAGE"));
    assertInvalid(
        request -> {
          request.setSection("COLLECTIONS");
          request.setStage("PARAMETRIC_SCORE");
        });
    assertInvalid(request -> request.setAging("PURPLE"));
    assertInvalid(request -> request.setLimit(201));
    assertInvalid(request -> request.setLimit(0));
    assertInvalid(request -> request.setOffset(-1));
    assertInvalid(request -> request.setOffset(10_001));
    assertInvalid(request -> request.setOrderBy("customerName"));
    assertInvalid(request -> request.setSortOrder("SIDEWAYS"));
    assertInvalid(request -> request.setOfficeId(0L));
    assertInvalid(request -> request.setQ("x".repeat(101)));

    final var valid = new FinancialPanelTasksRequest();
    valid.setSection("prospects");
    valid.setStage("kyc_verification");
    valid.setAging("red");
    valid.setSortOrder("asc");
    final var criteria = FinancialPanelValidation.tasks(valid).criteria();
    assertEquals(FinancialPanelSection.PROSPECTS, criteria.section());
    assertEquals("KYC_VERIFICATION", criteria.stage());
    assertEquals("RED", criteria.aging());
    assertTrue(!criteria.descending());
  }

  @Test
  void reportScopeDefaultsToTheBusinessMonthAndIsBounded() {
    final FinancialPanelReportData.Scope scope =
        FinancialPanelValidation.report(null, BUSINESS_DATE);
    assertEquals(LocalDate.of(2026, 12, 1), scope.from());
    assertEquals(BUSINESS_DATE, scope.to());

    final FinancialPanelReportRequest wide = new FinancialPanelReportRequest();
    wide.setFromDate("2026-01-01");
    wide.setToDate("2026-12-18");
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> FinancialPanelValidation.report(wide, BUSINESS_DATE));

    final FinancialPanelReportRequest reversed = new FinancialPanelReportRequest();
    reversed.setFromDate("2026-12-10");
    reversed.setToDate("2026-12-01");
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> FinancialPanelValidation.report(reversed, BUSINESS_DATE));

    final FinancialPanelReportRequest malformed = new FinancialPanelReportRequest();
    malformed.setFromDate("18/12/2026");
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> FinancialPanelValidation.report(malformed, BUSINESS_DATE));
  }

  @Test
  void taskKeysNameTheirSourceRecord() {
    assertEquals(
        new TaskKey("LOAN-42", TaskKey.Type.LOAN, 42L, null),
        FinancialPanelValidation.taskKey("LOAN-42"));
    assertEquals(
        new TaskKey("REGISTRATION-7", TaskKey.Type.REGISTRATION, 7L, null),
        FinancialPanelValidation.taskKey("REGISTRATION-7"));
    // A CRM Application ID is never read as a loan ID.
    assertEquals(
        new TaskKey("CRM-42", TaskKey.Type.CRM, null, "42"),
        FinancialPanelValidation.taskKey("CRM-42"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "42",
        "LOAN-",
        "LOAN-0",
        "LOAN-1x",
        "CRM-",
        "CLIENT-3",
        "LOAN-9999999999999999999"
      })
  void malformedTaskKeysAreRejected(final String key) {
    assertThrows(
        PlatformApiDataValidationException.class, () -> FinancialPanelValidation.taskKey(key));
  }

  /** CURP, RFC, birth dates, documents and bank statements are never part of a response. */
  @Test
  void responsesCarryNoSensitiveIdentityOrDocumentFields() {
    final Set<String> forbidden =
        Set.of(
            "curp", "rfc", "birth", "dateofbirth", "document", "statement", "taxid", "nationalid");
    final List<String> fields = new ArrayList<>();
    for (Class<?> response :
        List.of(
            FinancialPanelSummaryData.class,
            FinancialPanelTasksData.class,
            FinancialPanelHistoryData.class,
            FinancialPanelReportData.class)) {
      collect(response, response.getSimpleName(), fields, new HashSet<>());
    }
    assertTrue(fields.size() > 50, () -> "Expected the whole response tree, got " + fields);
    for (String field : fields) {
      final String name = field.substring(field.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
      assertTrue(
          forbidden.stream().noneMatch(name::contains), () -> "Sensitive field exposed: " + field);
    }
  }

  private static void collect(
      final Type type, final String path, final List<String> fields, final Set<Class<?>> seen) {
    if (type instanceof ParameterizedType parameterized) {
      for (Type argument : parameterized.getActualTypeArguments()) {
        collect(argument, path, fields, seen);
      }
      return;
    }
    if (!(type instanceof Class<?> clazz) || !clazz.isRecord() || !seen.add(clazz)) {
      return;
    }
    for (RecordComponent component : clazz.getRecordComponents()) {
      final String name = path + "." + component.getName();
      fields.add(name);
      collect(component.getGenericType(), name, fields, seen);
    }
  }

  private static void assertInvalid(
      final java.util.function.Consumer<FinancialPanelTasksRequest> customizer) {
    final FinancialPanelTasksRequest request = new FinancialPanelTasksRequest();
    customizer.accept(request);
    assertThrows(
        PlatformApiDataValidationException.class, () -> FinancialPanelValidation.tasks(request));
  }
}
