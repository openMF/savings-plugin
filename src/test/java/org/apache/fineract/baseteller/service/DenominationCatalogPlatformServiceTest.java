/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.baseteller.service.DenominationCatalogPlatformService.DenominationNotFoundException;
import org.apache.fineract.baseteller.validation.DenominationCatalogValidator;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class DenominationCatalogPlatformServiceTest {

  private static final String CATALOG_ROWS = "SELECT id,identifier";

  private NamedParameterJdbcTemplate jdbc;
  private AppUser user;
  private DenominationCatalogPlatformService service;

  @BeforeEach
  void setUp() {
    jdbc = mock(NamedParameterJdbcTemplate.class);
    user = mock(AppUser.class);
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    when(context.authenticatedUser()).thenReturn(user);
    when(user.getId()).thenReturn(7L);
    service =
        new DenominationCatalogPlatformService(jdbc, context, new DenominationCatalogValidator());
  }

  @Test
  void eachOperationRequiresItsOwnCatalogPermissionBeforeReadingData() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasReadPermission("BASE_TELLER_DENOMINATION_CATALOG");
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("CREATE_BASE_TELLER_DENOMINATION_CATALOG");
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("ACTIVATE_BASE_TELLER_DENOMINATION_CATALOG");

    assertThrows(NoAuthorizationException.class, () -> service.retrieve("MXN"));
    assertThrows(NoAuthorizationException.class, () -> service.register(request(true)));
    assertThrows(NoAuthorizationException.class, () -> service.activate(5L));
    verifyNoInteractions(jdbc);
  }

  @Test
  void enabledCurrencyWithoutDenominationsReturnsAnEmptyCatalog() {
    stub("SELECT o.decimal_places", List.of(2));
    stub(CATALOG_ROWS, List.of());

    assertEquals(List.of(), service.retrieve(" mxn "));

    @SuppressWarnings("unchecked")
    final ArgumentCaptor<Map<String, Object>> parameters = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).query(startsWith(CATALOG_ROWS), parameters.capture(), any(RowMapper.class));
    assertEquals("MXN", parameters.getValue().get("currency"));
  }

  @Test
  void listingADisabledCurrencyIsRejected() {
    stub("SELECT o.decimal_places", List.of());

    assertEquals(List.of("currencyCode.not.enabled"), errors(() -> service.retrieve("XYZ")));
  }

  @Test
  void registersApprovedDenominationWithAuditAndNoFinancialPosting() {
    stubHealthyCurrency();
    final DenominationCatalogData persisted = row(9L, "MXN-B500", "BANKNOTE", "500", true);
    stub(CATALOG_ROWS, List.of(persisted));

    assertSame(persisted, service.register(request(true)));

    final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).update(sql.capture(), values.capture());
    assertTrue(sql.getValue().startsWith("INSERT INTO m_service_payment_denomination"));
    assertEquals("MXN-B500", values.getValue().get("identifier"));
    assertEquals("MXN", values.getValue().get("currency"));
    assertEquals(new BigDecimal("500"), values.getValue().get("value"));
    assertEquals("BANKNOTE", values.getValue().get("type"));
    assertEquals(7L, values.getValue().get("createdBy"));
    assertEquals(7L, values.getValue().get("activatedBy"));
  }

  @Test
  void inactiveRegistrationRecordsNoActivation() {
    stubHealthyCurrency();
    stub(CATALOG_ROWS, List.of(row(9L, "MXN-B500", "BANKNOTE", "500", false)));

    service.register(request(false));

    final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).update(sql.capture(), values.capture());
    assertEquals(false, values.getValue().get("active"));
    assertNull(values.getValue().get("activatedBy"));
    assertTrue(sql.getValue().endsWith(":activatedBy,NULL)"));
  }

  @Test
  void rejectsDisabledCurrencyBeforeInsert() {
    stub("SELECT o.decimal_places", List.of());
    stub("SELECT id FROM", List.of());

    assertEquals(
        List.of("currencyCode.not.enabled"), errors(() -> service.register(request(true))));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void rejectsValuesTheCurrencyCannotRepresent() {
    stub("SELECT o.decimal_places", List.of(0));
    stub("SELECT id FROM", List.of());

    assertEquals(
        List.of("value.precision.invalid"),
        errors(
            () ->
                service.register(
                    new DenominationRegistrationRequest(
                        "JPY-C05", "JPY", new BigDecimal("0.5"), "COIN", true))));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void rejectsDuplicateIdentifierAndValueIncludingInactiveRows() {
    stub("SELECT o.decimal_places", List.of(2));
    stub("SELECT id FROM", List.of(4L));

    final PlatformApiDataValidationException failure =
        assertThrows(
            PlatformApiDataValidationException.class, () -> service.register(request(true)));

    assertEquals(List.of("identifier.duplicate", "value.duplicate"), codes(failure.getErrors()));
    assertEquals(4L, failure.getErrors().get(1).getArgs().getFirst().getValue());
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void identifierDuplicateCheckIgnoresCase() {
    stubHealthyCurrency();
    stub(CATALOG_ROWS, List.of(row(9L, "MXN-B500", "BANKNOTE", "500", true)));

    service.register(request(true));

    verify(jdbc)
        .query(
            contains("UPPER(identifier)=:identifier"),
            eq(Map.of("currency", "MXN", "identifier", "MXN-B500")),
            any(RowMapper.class));
  }

  @Test
  void concurrentDuplicateInsertIsReportedAsDuplicate() {
    stubHealthyCurrency();
    doThrow(new DuplicateKeyException("uk_service_payment_denomination_value"))
        .when(jdbc)
        .update(anyString(), anyMap());

    assertEquals(List.of("value.duplicate"), errors(() -> service.register(request(true))));

    doThrow(new DuplicateKeyException("uk_service_payment_denomination_identifier"))
        .when(jdbc)
        .update(anyString(), anyMap());

    assertEquals(List.of("identifier.duplicate"), errors(() -> service.register(request(true))));
  }

  @Test
  void activationEnablesInactiveRowAndRecordsActorOnly() {
    final DenominationCatalogData inactive = row(5L, "MXN-B500", "BANKNOTE", "500", false);
    final DenominationCatalogData active = row(5L, "MXN-B500", "BANKNOTE", "500", true);
    stub("SELECT o.decimal_places", List.of(2));
    stubLockedRows(List.of(inactive, row(6L, "MXN-B200", "BANKNOTE", "200", true)));
    stubReread(active);

    assertSame(active, service.activate(5L));

    final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<Map<String, Object>> values = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).update(sql.capture(), values.capture());
    assertTrue(sql.getValue().startsWith("UPDATE m_service_payment_denomination SET active=true"));
    assertTrue(sql.getValue().endsWith("WHERE id=:id AND active=false"));
    assertEquals(Map.of("user", 7L, "id", 5L), values.getValue());
  }

  @Test
  void activatingAnActiveRowChangesNothing() {
    final DenominationCatalogData active = row(5L, "MXN-B500", "BANKNOTE", "500", true);
    stubLockedRows(List.of(active));

    assertSame(active, service.activate(5L));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void activationRejectsLegacyRowsThatConsumersCannotRead() {
    stub("SELECT o.decimal_places", List.of(2));
    stubLockedRows(List.of(row(5L, "bill", "bill", "100", false)));

    assertEquals(List.of("denominationType.invalid"), errors(() -> service.activate(5L)));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void activationRejectsAnIdentifierActiveInAnotherCase() {
    stub("SELECT o.decimal_places", List.of(2));
    stubLockedRows(
        List.of(
            row(5L, "mxn-b500", "BANKNOTE", "500", false),
            row(6L, "MXN-B500", "BANKNOTE", "1000", true)));

    assertEquals(List.of("identifier.duplicate"), errors(() -> service.activate(5L)));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  @Test
  void activationOfAnUnknownRowIsNotFound() {
    stubLockedRows(List.of());

    assertThrows(DenominationNotFoundException.class, () -> service.activate(404L));
    verify(jdbc, never()).update(anyString(), anyMap());
  }

  private void stubHealthyCurrency() {
    stub("SELECT o.decimal_places", List.of(2));
    stub("SELECT id FROM", List.of());
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void stub(final String sqlStart, final List<?> result) {
    when(jdbc.query(startsWith(sqlStart), anyMap(), any(RowMapper.class)))
        .thenReturn((List) result);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void stubLockedRows(final List<DenominationCatalogData> rows) {
    when(jdbc.query(endsWith("FOR UPDATE"), anyMap(), any(RowMapper.class)))
        .thenReturn((List) rows);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void stubReread(final DenominationCatalogData row) {
    when(jdbc.query(endsWith("WHERE id=:id"), anyMap(), any(RowMapper.class)))
        .thenReturn((List) List.of(row));
  }

  private static DenominationRegistrationRequest request(final boolean active) {
    return new DenominationRegistrationRequest(
        "mxn-b500", "mxn", new BigDecimal("500.00"), "banknote", active);
  }

  private static DenominationCatalogData row(
      final Long id,
      final String identifier,
      final String type,
      final String value,
      final boolean active) {
    return new DenominationCatalogData(
        id, identifier, "MXN", new BigDecimal(value), type, active, null, null, null, null);
  }

  private static List<String> errors(final Runnable action) {
    return codes(assertThrows(PlatformApiDataValidationException.class, action::run).getErrors());
  }

  private static List<String> codes(final List<ApiParameterError> errors) {
    return errors.stream()
        .map(ApiParameterError::getUserMessageGlobalisationCode)
        .map(code -> code.replace("validation.msg.baseTeller.denominationCatalog.", ""))
        .toList();
  }
}
