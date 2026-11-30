/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.fineract.baseteller.data.ServicePaymentCommissionType;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationRequest;
import org.apache.fineract.baseteller.validation.ServicePaymentCatalogValidator.GlAccount;
import org.apache.fineract.baseteller.validation.ServicePaymentCatalogValidator.Registration;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class ServicePaymentCatalogValidatorTest {

  private static final int ASSET = 1;
  private static final int LIABILITY = 2;
  private static final int INCOME = 4;
  private static final int EXPENSE = 5;

  private final ServicePaymentCatalogValidator validator = new ServicePaymentCatalogValidator();

  @Test
  void normalizesAValidPercentageRegistration() {
    final Registration registration =
        validator.validate(
            request(
                "  water-01 ",
                "  City   Water ",
                null,
                " xyz ",
                ServicePaymentCommissionType.PERCENTAGE,
                "2.5",
                "16",
                10L,
                20L,
                30L,
                40L));

    assertEquals("WATER-01", registration.code());
    assertEquals("City Water", registration.name());
    assertEquals("XYZ", registration.currencyCode());
    assertTrue(registration.active(), "A missing active flag registers an active service.");
    assertEquals(new BigDecimal("2.5"), registration.commissionValue());
    assertEquals(new BigDecimal("16"), registration.commissionVatRate());
    assertEquals(30L, registration.commissionGlAccountId());
    assertEquals(40L, registration.vatGlAccountId());
  }

  @Test
  void noneCommissionStoresZeroAndNeedsOnlyCashAndSettlementAccounts() {
    final Registration registration =
        validator.validate(
            request(
                "BASIC",
                "Basic",
                false,
                "XYZ",
                ServicePaymentCommissionType.NONE,
                null,
                null,
                10L,
                20L,
                null,
                null));

    assertEquals(BigDecimal.ZERO, registration.commissionValue());
    assertEquals(BigDecimal.ZERO, registration.commissionVatRate());
    assertNull(registration.commissionGlAccountId());
    assertNull(registration.vatGlAccountId());
    assertEquals(false, registration.active());
  }

  @Test
  void reportsEveryMissingRequiredFieldTogether() {
    final List<String> codes =
        codes(
            () ->
                validator.validate(
                    request(" ", " ", null, "", null, null, null, null, null, null, null)));

    assertTrue(codes.contains("validation.msg.baseTeller.serviceCatalog.code.required"));
    assertTrue(codes.contains("validation.msg.baseTeller.serviceCatalog.name.required"));
    assertTrue(codes.contains("validation.msg.baseTeller.serviceCatalog.currencyCode.required"));
    assertTrue(codes.contains("validation.msg.baseTeller.serviceCatalog.commissionType.invalid"));
    assertTrue(
        codes.contains("validation.msg.baseTeller.serviceCatalog.cashGlAccountId.required"));
    assertTrue(
        codes.contains("validation.msg.baseTeller.serviceCatalog.settlementGlAccountId.required"));
  }

  @Test
  void rejectsNullBody() {
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.request.required"),
        codes(() -> validator.validate(null)));
  }

  @Test
  void enforcesSchemaLengthsAndCodeCharacters() {
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.code.too.long"),
        codes(() -> validator.validate(valid("A".repeat(51), "Name"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.code.invalid"),
        codes(() -> validator.validate(valid("WATER BILL", "Name"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.name.too.long"),
        codes(() -> validator.validate(valid("WATER", "N".repeat(151)))));
    assertEquals("A".repeat(50), validator.validate(valid("a".repeat(50), "Name")).code());
  }

  @Test
  void rejectsMalformedCurrencyCode() {
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.currencyCode.invalid"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "US",
                        ServicePaymentCommissionType.NONE,
                        null,
                        null,
                        10L,
                        20L,
                        null,
                        null))));
  }

  @Test
  void commissionTypeAndValueMustBeConsistent() {
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.not.applicable"),
        codes(() -> validator.validate(commission(ServicePaymentCommissionType.NONE, "1", null))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionVatRate.not.applicable"),
        codes(() -> validator.validate(commission(ServicePaymentCommissionType.NONE, "0", "16"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.required"),
        codes(() -> validator.validate(commission(ServicePaymentCommissionType.FIXED, null, "0"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.positive"),
        codes(() -> validator.validate(commission(ServicePaymentCommissionType.FIXED, "0", "0"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.positive"),
        codes(
            () ->
                validator.validate(commission(ServicePaymentCommissionType.FIXED, "-0.01", "0"))));
  }

  @Test
  void percentageAndVatRatesUseTheCalculatorPercentUnitsAndStoredPrecision() {
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.range"),
        codes(
            () ->
                validator.validate(
                    commission(ServicePaymentCommissionType.PERCENTAGE, "100.01", "0"))));
    assertEquals(
        new BigDecimal("100"),
        validator
            .validate(commission(ServicePaymentCommissionType.PERCENTAGE, "100", "0"))
            .commissionValue());
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.precision.invalid"),
        codes(
            () ->
                validator.validate(
                    commission(ServicePaymentCommissionType.PERCENTAGE, "1.0000001", "0"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionVatRate.range"),
        codes(
            () ->
                validator.validate(
                    commission(ServicePaymentCommissionType.PERCENTAGE, "1", "100.5"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionVatRate.range"),
        codes(
            () ->
                validator.validate(commission(ServicePaymentCommissionType.FIXED, "1", "-1"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionVatRate.precision.invalid"),
        codes(
            () ->
                validator.validate(
                    commission(ServicePaymentCommissionType.FIXED, "1", "16.0000001"))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.precision.invalid"),
        codes(
            () ->
                validator.validate(
                    commission(ServicePaymentCommissionType.FIXED, "12345678901234", "0"))));
  }

  @Test
  void fixedCommissionMustFitCurrencyDecimalPlaces() {
    final Registration twoPlaces =
        validator.validate(commission(ServicePaymentCommissionType.FIXED, "1.25", "0"));
    assertEquals(List.of(), validator.currencyPrecisionErrors(twoPlaces, 2));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionValue.precision.invalid"),
        validator.currencyPrecisionErrors(twoPlaces, 0).stream()
            .map(ApiParameterError::getUserMessageGlobalisationCode)
            .toList());
    final Registration trailingZeros =
        validator.validate(commission(ServicePaymentCommissionType.FIXED, "5.000", "0"));
    assertEquals(List.of(), validator.currencyPrecisionErrors(trailingZeros, 0));
    final Registration percentage =
        validator.validate(commission(ServicePaymentCommissionType.PERCENTAGE, "1.125", "0"));
    assertEquals(
        List.of(),
        validator.currencyPrecisionErrors(percentage, 0),
        "Percentages are rates, not currency amounts.");
  }

  @Test
  void conditionalAccountingRequirementsFollowCommissionAndVat() {
    assertEquals(
        List.of(
            "validation.msg.baseTeller.serviceCatalog.commissionGlAccountId.required",
            "validation.msg.baseTeller.serviceCatalog.vatGlAccountId.required"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.FIXED,
                        "1",
                        "16",
                        10L,
                        20L,
                        null,
                        null))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.vatGlAccountId.not.applicable"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.FIXED,
                        "1",
                        "0",
                        10L,
                        20L,
                        30L,
                        40L))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.commissionGlAccountId.not.applicable"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.NONE,
                        null,
                        null,
                        10L,
                        20L,
                        30L,
                        null))));
  }

  @Test
  void creditAccountsMustDifferFromCashAndIdsMustBePositive() {
    assertEquals(
        List.of(
            "validation.msg.baseTeller.serviceCatalog.settlementGlAccountId.same.as.cash",
            "validation.msg.baseTeller.serviceCatalog.commissionGlAccountId.same.as.cash"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.FIXED,
                        "1",
                        null,
                        10L,
                        10L,
                        10L,
                        null))));
    assertEquals(
        List.of("validation.msg.baseTeller.serviceCatalog.cashGlAccountId.invalid"),
        codes(
            () ->
                validator.validate(
                    request(
                        "WATER",
                        "Water",
                        true,
                        "XYZ",
                        ServicePaymentCommissionType.NONE,
                        null,
                        null,
                        -1L,
                        20L,
                        null,
                        null))));
  }

  @Test
  void acceptsPostableAccountsWithCorrectRoles() {
    final Registration registration = fullRegistration();
    assertEquals(
        List.of(),
        validator.accountErrors(
            registration,
            Map.of(
                10L, postable(10L, ASSET),
                20L, postable(20L, LIABILITY),
                30L, postable(30L, INCOME),
                40L, postable(40L, LIABILITY))));
    assertEquals(
        List.of(),
        validator.accountErrors(
            registration,
            Map.of(
                10L, postable(10L, ASSET),
                20L, postable(20L, ASSET),
                30L, postable(30L, INCOME),
                40L, postable(40L, LIABILITY))),
        "An asset clearing account may settle the provider.");
  }

  @Test
  void rejectsMissingDisabledHeaderManualBlockedAndWrongTypeAccounts() {
    final List<ApiParameterError> errors =
        validator.accountErrors(
            fullRegistration(),
            Map.of(
                10L, new GlAccount(10L, ASSET, 1, true, true),
                20L, new GlAccount(20L, LIABILITY, 2, false, true),
                30L, new GlAccount(30L, INCOME, 1, false, false)));
    assertEquals(
        List.of(
            "validation.msg.baseTeller.serviceCatalog.cashGlAccountId.disabled",
            "validation.msg.baseTeller.serviceCatalog.settlementGlAccountId.usage.invalid",
            "validation.msg.baseTeller.serviceCatalog.commissionGlAccountId.manual.entries.not.allowed",
            "validation.msg.baseTeller.serviceCatalog.vatGlAccountId.not.found"),
        errors.stream().map(ApiParameterError::getUserMessageGlobalisationCode).toList());

    assertEquals(
        List.of(
            "validation.msg.baseTeller.serviceCatalog.cashGlAccountId.type.invalid",
            "validation.msg.baseTeller.serviceCatalog.settlementGlAccountId.type.invalid",
            "validation.msg.baseTeller.serviceCatalog.commissionGlAccountId.type.invalid",
            "validation.msg.baseTeller.serviceCatalog.vatGlAccountId.type.invalid"),
        validator
            .accountErrors(
                fullRegistration(),
                Map.of(
                    10L, postable(10L, LIABILITY),
                    20L, postable(20L, EXPENSE),
                    30L, postable(30L, EXPENSE),
                    40L, postable(40L, INCOME)))
            .stream()
            .map(ApiParameterError::getUserMessageGlobalisationCode)
            .toList());
  }

  @Test
  void errorsCarryTheRequestParameterName() {
    final PlatformApiDataValidationException failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> validator.validate(valid("", "Name")));
    assertEquals("code", failure.getErrors().getFirst().getParameterName());
  }

  private Registration fullRegistration() {
    return validator.validate(
        request(
            "WATER",
            "Water",
            true,
            "XYZ",
            ServicePaymentCommissionType.PERCENTAGE,
            "2",
            "16",
            10L,
            20L,
            30L,
            40L));
  }

  private static GlAccount postable(final long id, final int type) {
    return new GlAccount(id, type, 1, false, true);
  }

  private static ServicePaymentServiceRegistrationRequest valid(
      final String code, final String name) {
    return request(
        code,
        name,
        true,
        "XYZ",
        ServicePaymentCommissionType.NONE,
        null,
        null,
        10L,
        20L,
        null,
        null);
  }

  private static ServicePaymentServiceRegistrationRequest commission(
      final ServicePaymentCommissionType type, final String value, final String vat) {
    final boolean charged = type != ServicePaymentCommissionType.NONE;
    final boolean vatCharged = charged && vat != null && new BigDecimal(vat).signum() > 0;
    return request(
        "WATER",
        "Water",
        true,
        "XYZ",
        type,
        value,
        vat,
        10L,
        20L,
        charged ? 30L : null,
        vatCharged ? 40L : null);
  }

  private static ServicePaymentServiceRegistrationRequest request(
      final String code,
      final String name,
      final Boolean active,
      final String currency,
      final ServicePaymentCommissionType type,
      final String commission,
      final String vat,
      final Long cash,
      final Long settlement,
      final Long commissionGl,
      final Long vatGl) {
    return new ServicePaymentServiceRegistrationRequest(
        code,
        name,
        active,
        currency,
        type,
        commission == null ? null : new BigDecimal(commission),
        vat == null ? null : new BigDecimal(vat),
        cash,
        settlement,
        commissionGl,
        vatGl);
  }

  private static List<String> codes(final Runnable action) {
    final PlatformApiDataValidationException failure =
        assertThrows(PlatformApiDataValidationException.class, action::run);
    return failure.getErrors().stream()
        .map(ApiParameterError::getUserMessageGlobalisationCode)
        .toList();
  }
}
