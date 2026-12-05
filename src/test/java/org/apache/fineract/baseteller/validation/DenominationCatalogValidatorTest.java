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
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.baseteller.validation.DenominationCatalogValidator.Registration;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class DenominationCatalogValidatorTest {

  private final DenominationCatalogValidator validator = new DenominationCatalogValidator();

  @Test
  void normalizesIdentifierCurrencyTypeAndExactValue() {
    final Registration registration =
        validator.validate(request(" mxn-b500 ", " mxn ", new BigDecimal("500.000"), "banknote"));

    assertEquals("MXN-B500", registration.identifier());
    assertEquals("MXN", registration.currencyCode());
    assertEquals(new BigDecimal("500"), registration.value());
    assertEquals("BANKNOTE", registration.type());
    assertTrue(registration.active(), "Approved denominations are active unless stated.");
  }

  @Test
  void keepsExactFractionalCoinValuesWithoutFloatingPoint() {
    final Registration registration =
        validator.validate(request("USD-C010", "USD", new BigDecimal("0.10"), "COIN"));

    assertEquals(new BigDecimal("0.1"), registration.value());
    assertEquals("COIN", registration.type());
  }

  @Test
  void rejectsMissingAndMalformedFields() {
    assertEquals(
        List.of(
            "identifier.required",
            "currencyCode.required",
            "value.required",
            "denominationType.invalid"),
        errors(() -> validator.validate(request(" ", "", null, null))));
    assertEquals(
        List.of("identifier.invalid", "currencyCode.invalid"),
        errors(() -> validator.validate(request("-B500", "PESO", BigDecimal.TEN, "COIN"))));
    assertEquals(
        List.of("identifier.too.long"),
        errors(() -> validator.validate(request("B".repeat(101), "MXN", BigDecimal.TEN, "COIN"))));
    assertEquals(
        List.of("request.required"),
        errors(() -> validator.validate((DenominationRegistrationRequest) null)));
  }

  @Test
  void rejectsNonPositiveAndUnstorableValues() {
    assertEquals(
        List.of("value.positive"),
        errors(() -> validator.validate(request("B0", "MXN", BigDecimal.ZERO, "BANKNOTE"))));
    assertEquals(
        List.of("value.positive"),
        errors(() -> validator.validate(request("BN", "MXN", new BigDecimal("-20"), "BANKNOTE"))));
    assertEquals(
        List.of("value.precision.invalid"),
        errors(() -> validator.validate(request("C", "MXN", new BigDecimal("0.0000001"), "COIN"))));
    assertEquals(
        List.of("value.precision.invalid"),
        errors(
            () ->
                validator.validate(
                    request("B", "MXN", new BigDecimal("10000000000000"), "BANKNOTE"))));
  }

  @Test
  void acceptsOnlyCanonicalTypesForNewRows() {
    for (String legacy : List.of("BILL", "NOTE", "PAPER")) {
      assertEquals(
          List.of("denominationType.invalid"),
          errors(() -> validator.validate(request("B100", "MXN", BigDecimal.TEN, legacy))));
    }
  }

  @Test
  void currencyPrecisionRejectsValuesTheCurrencyCannotRepresent() {
    assertEquals(List.of(), validator.precisionErrors(new BigDecimal("0.50"), 2));
    assertEquals(List.of(), validator.precisionErrors(new BigDecimal("100"), 0));
    assertEquals(
        List.of("value.precision.invalid"),
        codes(validator.precisionErrors(new BigDecimal("0.005"), 2)));
    assertEquals(
        List.of("value.precision.invalid"),
        codes(validator.precisionErrors(new BigDecimal("0.5"), 0)));
  }

  @Test
  void currencyFilterIsOptionalButMustBeWellFormed() {
    assertNull(validator.currencyFilter(null));
    assertNull(validator.currencyFilter(" "));
    assertEquals("USD", validator.currencyFilter(" usd "));
    assertEquals(List.of("currencyCode.invalid"), errors(() -> validator.currencyFilter("US")));
  }

  @Test
  void activationAcceptsLegacyTypesEveryConsumerReads() {
    for (String type : List.of("BANKNOTE", "BILL", "NOTE", "COIN")) {
      assertEquals(List.of(), validator.activationErrors(row("legacy", type, "100"), 2));
    }
  }

  @Test
  void activationRejectsRowsThatWouldBreakConsumers() {
    assertEquals(
        List.of("denominationType.invalid"),
        codes(validator.activationErrors(row("bill", "bill", "100"), 2)));
    assertEquals(
        List.of("identifier.invalid"),
        codes(validator.activationErrors(row(" padded", "COIN", "1"), 2)));
    assertEquals(
        List.of("value.positive"), codes(validator.activationErrors(row("zero", "COIN", "0"), 2)));
    assertEquals(
        List.of("value.precision.invalid"),
        codes(validator.activationErrors(row("cent", "COIN", "0.01"), 0)));
  }

  private static DenominationRegistrationRequest request(
      final String identifier, final String currency, final BigDecimal value, final String type) {
    return new DenominationRegistrationRequest(identifier, currency, value, type, null);
  }

  private static DenominationCatalogData row(
      final String identifier, final String type, final String value) {
    return new DenominationCatalogData(
        5L, identifier, "MXN", new BigDecimal(value), type, false, null, null, null, null);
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
