/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.validation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

/**
 * Backend-authoritative rules for the shared denomination catalog.
 *
 * <p>Every Base Teller workflow reads active rows of {@code m_service_payment_denomination}, and
 * several of them (cash transfers, withdrawals, drawer pickup, end-of-day closing) reject the whole
 * currency when one active row is malformed. These rules are therefore the union of those read-side
 * checks: an exact upper-case BANKNOTE, BILL, NOTE or COIN type, a positive value that fits the
 * currency precision, and an identifier that is unique for the currency regardless of case (cash
 * allocation matches identifiers case-insensitively).
 */
@Component
public class DenominationCatalogValidator {

  public static final String RESOURCE = "baseTeller.denominationCatalog";

  /** Matches {@code varchar(100)} in migration 060 and every denomination snapshot table. */
  public static final int IDENTIFIER_MAX_LENGTH = 100;

  /** Canonical classifications accepted for new rows. */
  public static final Set<String> REGISTRABLE_TYPES = Set.of("BANKNOTE", "COIN");

  /** Classifications every consumer reads; BILL and NOTE are legacy spellings of BANKNOTE. */
  public static final Set<String> CONSUMABLE_TYPES = Set.of("BANKNOTE", "BILL", "NOTE", "COIN");

  /** Matches {@code decimal(19,6)} in migration 060. */
  private static final int STORED_SCALE = 6;

  private static final int STORED_INTEGER_DIGITS = 13;
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9._-]*$");
  private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

  /**
   * Validates the request shape and normalizes it. Database facts (enabled currency, precision and
   * duplicates) are validated by the write service.
   */
  public Registration validate(final DenominationRegistrationRequest request) {
    if (request == null) {
      throw failure(List.of(error("request", "required", "Request body is required.")));
    }
    final List<ApiParameterError> errors = new ArrayList<>();

    final String identifier =
        StringUtils.trimToEmpty(request.identifier()).toUpperCase(Locale.ROOT);
    if (identifier.isEmpty()) {
      errors.add(error("identifier", "required", "Denomination identifier is required."));
    } else if (identifier.length() > IDENTIFIER_MAX_LENGTH) {
      errors.add(
          error(
              "identifier",
              "too.long",
              "Denomination identifier must not exceed 100 characters.",
              IDENTIFIER_MAX_LENGTH));
    } else if (!IDENTIFIER_PATTERN.matcher(identifier).matches()) {
      errors.add(
          error(
              "identifier",
              "invalid",
              "Denomination identifier may contain only letters, digits, periods, hyphens and"
                  + " underscores, and must start with a letter or digit."));
    }

    final String currency = currencyCode(request.currencyCode(), errors);

    final BigDecimal value = request.value();
    if (value == null) {
      errors.add(error("value", "required", "Denomination value is required."));
    } else if (value.signum() <= 0) {
      errors.add(error("value", "positive", "Denomination value must be greater than zero."));
    } else if (scale(value) > STORED_SCALE || integerDigits(value) > STORED_INTEGER_DIGITS) {
      errors.add(
          error(
              "value", "precision.invalid", "Denomination value exceeds the supported precision."));
    }

    final String type =
        StringUtils.trimToEmpty(request.denominationType()).toUpperCase(Locale.ROOT);
    if (!REGISTRABLE_TYPES.contains(type)) {
      errors.add(
          error(
              "denominationType",
              "invalid",
              "Denomination type is required and must be BANKNOTE or COIN.",
              REGISTRABLE_TYPES.stream().sorted().toList()));
    }

    if (!errors.isEmpty()) throw failure(errors);
    return new Registration(
        identifier,
        currency,
        value.setScale(scale(value)),
        type,
        request.active() == null || request.active());
  }

  /** Normalizes the optional currency filter of the catalog listing. */
  public String currencyFilter(final String currencyCode) {
    if (StringUtils.isBlank(currencyCode)) return null;
    final List<ApiParameterError> errors = new ArrayList<>();
    final String currency = currencyCode(currencyCode, errors);
    if (!errors.isEmpty()) throw failure(errors);
    return currency;
  }

  /** A banknote or coin value must be exactly representable in the currency. */
  public List<ApiParameterError> precisionErrors(final BigDecimal value, final int decimalPlaces) {
    if (scale(value) > decimalPlaces) {
      return List.of(
          error(
              "value",
              "precision.invalid",
              "Denomination value must not exceed the currency decimal places.",
              decimalPlaces));
    }
    return List.of();
  }

  /**
   * A stored row may only become active if every consumer can read it. Rows registered through the
   * API always qualify; rows written directly to the database before WEB-1511 might not.
   */
  public List<ApiParameterError> activationErrors(
      final DenominationCatalogData row, final int decimalPlaces) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final String identifier = row.identifier();
    if (StringUtils.isBlank(identifier) || !identifier.equals(identifier.trim())) {
      errors.add(
          error(
              "identifier",
              "invalid",
              "The stored identifier is blank or has surrounding spaces; it cannot be activated.",
              row.id()));
    }
    if (!CONSUMABLE_TYPES.contains(row.denominationType())) {
      errors.add(
          error(
              "denominationType",
              "invalid",
              "The stored denomination type must be BANKNOTE, BILL, NOTE or COIN in upper case.",
              row.id()));
    }
    if (row.value() == null || row.value().signum() <= 0) {
      errors.add(
          error("value", "positive", "The stored value must be greater than zero.", row.id()));
    } else {
      errors.addAll(precisionErrors(row.value(), decimalPlaces));
    }
    return errors;
  }

  public static ApiParameterError error(
      final String parameter, final String rule, final String message, final Object... args) {
    return ApiParameterError.parameterError(
        "validation.msg." + RESOURCE + "." + parameter + "." + rule, message, parameter, args);
  }

  public static PlatformApiDataValidationException failure(final List<ApiParameterError> errors) {
    return new PlatformApiDataValidationException(
        "validation.msg.validation.errors.exist", "Validation errors exist.", errors);
  }

  private static String currencyCode(final String value, final List<ApiParameterError> errors) {
    final String currency = StringUtils.trimToEmpty(value).toUpperCase(Locale.ROOT);
    if (currency.isEmpty()) {
      errors.add(error("currencyCode", "required", "Currency is required."));
    } else if (!CURRENCY_PATTERN.matcher(currency).matches()) {
      errors.add(error("currencyCode", "invalid", "Currency must be a three-letter code."));
    }
    return currency;
  }

  private static int scale(final BigDecimal value) {
    return Math.max(0, value.stripTrailingZeros().scale());
  }

  private static int integerDigits(final BigDecimal value) {
    final BigDecimal stripped = value.stripTrailingZeros();
    return Math.max(0, stripped.precision() - stripped.scale());
  }

  /** Normalized registration accepted by the shape rules. */
  public record Registration(
      String identifier, String currencyCode, BigDecimal value, String type, boolean active) {}
}
