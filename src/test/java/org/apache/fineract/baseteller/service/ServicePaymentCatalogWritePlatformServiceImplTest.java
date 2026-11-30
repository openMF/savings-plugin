/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.fineract.baseteller.data.ServicePaymentCommissionType;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationData;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationRequest;
import org.apache.fineract.baseteller.validation.ServicePaymentCatalogValidator;
import org.apache.fineract.baseteller.validation.ServicePaymentCatalogValidator.GlAccount;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class ServicePaymentCatalogWritePlatformServiceImplTest {

  private NamedParameterJdbcTemplate jdbc;
  private AppUser user;
  private ServicePaymentCatalogWritePlatformServiceImpl service;
  private final ServicePaymentServiceRegistrationData persisted =
      new ServicePaymentServiceRegistrationData(
          9L,
          "WATER",
          "Water",
          true,
          "XYZ",
          ServicePaymentCommissionType.PERCENTAGE,
          new BigDecimal("2"),
          new BigDecimal("16"),
          10L,
          20L,
          30L,
          40L,
          7L,
          null);

  @BeforeEach
  void setUp() {
    jdbc = mock(NamedParameterJdbcTemplate.class);
    user = mock(AppUser.class);
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getId()).thenReturn(7L);
    service =
        new ServicePaymentCatalogWritePlatformServiceImpl(
            jdbc, context, new ServicePaymentCatalogValidator());
  }

  @Test
  void tellerWithoutCatalogPermissionCannotRegisterOrReadAnything() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasCreatePermission("BASE_TELLER_SERVICE_CATALOG");

    assertThrows(NoAuthorizationException.class, () -> service.register(request(true)));
    verifyNoInteractions(jdbc);
  }

  @Test
  void registersValidServiceWithoutAnyFinancialPosting() {
    stubHealthyCatalog();

    assertSame(persisted, service.register(request(true)));

    final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).update(sql.capture(), values.capture());
    assertTrue(sql.getValue().startsWith("INSERT INTO m_service_payment_service"));
    assertEquals("WATER", values.getValue().get("code"));
    assertEquals("PERCENTAGE", values.getValue().get("type"));
    assertEquals(7L, values.getValue().get("createdBy"));
    assertEquals(true, values.getValue().get("active"));
  }

  @Test
  void rejectsDuplicateCodeBeforeInsert() {
    stubHealthyCatalog();
    when(jdbc.queryForObject(contains("UPPER(code)"), anyMap(), eq(Long.class))).thenReturn(1L);

    assertEquals(List.of("code.duplicate"), errors(() -> service.register(request(true))));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void concurrentDuplicateInsertIsReportedAsDuplicate() {
    stubHealthyCatalog();
    when(jdbc.update(contains("INSERT INTO m_service_payment_service"), anyMap()))
        .thenThrow(new DuplicateKeyException("uk_service_payment_service_code"));

    assertEquals(List.of("code.duplicate"), errors(() -> service.register(request(true))));
  }

  @Test
  void concurrentReferenceChangeIsReportedWithoutPartialRegistration() {
    stubHealthyCatalog();
    when(jdbc.update(contains("INSERT INTO m_service_payment_service"), anyMap()))
        .thenThrow(new DataIntegrityViolationException("fk_service_payment_cash_gl"));

    assertEquals(
        List.of("request.reference.changed"), errors(() -> service.register(request(true))));
  }

  @Test
  void rejectsCurrencyThatIsNotEnabled() {
    stubHealthyCatalog();
    when(jdbc.query(contains("decimal_places"), anyMap(), any(RowMapper.class)))
        .thenReturn(List.of());

    assertEquals(List.of("currencyCode.not.enabled"), errors(() -> service.register(request(true))));
  }

  @Test
  void activeServiceRequiresDenominationsAndCashPaymentType() {
    stubHealthyCatalog();
    when(jdbc.queryForObject(
            contains("FROM m_service_payment_denomination"), anyMap(), eq(Long.class)))
        .thenReturn(0L);
    when(jdbc.queryForObject(contains("FROM m_payment_type"), anyMap(), eq(Long.class)))
        .thenReturn(0L);

    assertEquals(
        List.of("currencyCode.denominations.missing", "active.cash.payment.type.missing"),
        errors(() -> service.register(request(true))));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void inactiveServiceMayBeStagedBeforeCashPrerequisitesExist() {
    stubHealthyCatalog();
    when(jdbc.queryForObject(
            contains("FROM m_service_payment_denomination"), anyMap(), eq(Long.class)))
        .thenReturn(0L);

    assertSame(persisted, service.register(request(false)));
  }

  @Test
  void rejectsFixedCommissionBeyondCurrencyPrecisionAndInvalidAccountsTogether() {
    stubHealthyCatalog();
    when(jdbc.query(contains("decimal_places"), anyMap(), any(RowMapper.class)))
        .thenReturn(List.of(0));
    when(jdbc.query(contains("FROM acc_gl_account"), anyMap(), any(RowMapper.class)))
        .thenReturn(
            List.of(
                new GlAccount(10L, 1, 1, false, true),
                new GlAccount(20L, 2, 1, true, true),
                new GlAccount(30L, 4, 1, false, true)));

    assertEquals(
        List.of(
            "commissionValue.precision.invalid",
            "settlementGlAccountId.disabled",
            "vatGlAccountId.not.found"),
        errors(
            () ->
                service.register(
                    new ServicePaymentServiceRegistrationRequest(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.FIXED,
                        new BigDecimal("1.50"),
                        new BigDecimal("16"),
                        10L,
                        20L,
                        30L,
                        40L))));
  }

  private void stubHealthyCatalog() {
    when(jdbc.queryForObject(contains("UPPER(code)"), anyMap(), eq(Long.class))).thenReturn(0L);
    when(jdbc.query(contains("decimal_places"), anyMap(), any(RowMapper.class)))
        .thenReturn(List.of(2));
    when(jdbc.queryForObject(
            contains("FROM m_service_payment_denomination"), anyMap(), eq(Long.class)))
        .thenReturn(3L);
    when(jdbc.queryForObject(contains("FROM m_payment_type"), anyMap(), eq(Long.class)))
        .thenReturn(1L);
    when(jdbc.query(contains("FROM acc_gl_account"), anyMap(), any(RowMapper.class)))
        .thenReturn(
            List.of(
                new GlAccount(10L, 1, 1, false, true),
                new GlAccount(20L, 2, 1, false, true),
                new GlAccount(30L, 4, 1, false, true),
                new GlAccount(40L, 2, 1, false, true)));
    when(jdbc.queryForObject(
            contains("created_on_utc FROM m_service_payment_service"),
            anyMap(),
            any(RowMapper.class)))
        .thenReturn(persisted);
  }

  private static ServicePaymentServiceRegistrationRequest request(final boolean active) {
    return new ServicePaymentServiceRegistrationRequest(
        "water",
        "Water",
        active,
        "xyz",
        ServicePaymentCommissionType.PERCENTAGE,
        new BigDecimal("2"),
        new BigDecimal("16"),
        10L,
        20L,
        30L,
        40L);
  }

  private static List<String> errors(final Runnable action) {
    final PlatformApiDataValidationException failure =
        assertThrows(PlatformApiDataValidationException.class, action::run);
    return failure.getErrors().stream()
        .map(ApiParameterError::getUserMessageGlobalisationCode)
        .map(code -> code.replace("validation.msg.baseTeller.serviceCatalog.", ""))
        .toList();
  }
}
