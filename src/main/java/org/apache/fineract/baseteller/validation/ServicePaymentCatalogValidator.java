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
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.accounting.glaccount.domain.GLAccountType;
import org.apache.fineract.accounting.glaccount.domain.GLAccountUsage;
import org.apache.fineract.baseteller.data.ServicePaymentCommissionType;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

/**
 * Backend-authoritative rules for registering a bill and service payment service.
 *
 * <p>The rules mirror how {@code ServicePaymentPlatformServiceImpl} later posts a payment: the cash
 * account is debited with the total, the settlement account is credited with the base amount, the
 * commission account with the commission and the VAT account with the commission VAT. Native
 * Fineract manual journals reject disabled accounts and accounts that do not allow manual entries,
 * so a registration that passes these rules cannot fail later because of its GL mapping.
 */
@Component
public class ServicePaymentCatalogValidator {

  public static final String RESOURCE = "baseTeller.serviceCatalog";
  public static final int CODE_MAX_LENGTH = 50;
  public static final int NAME_MAX_LENGTH = 150;

  /** Matches {@code decimal(19,6)} in migration 060. */
  private static final int STORED_SCALE = 6;

  private static final int STORED_INTEGER_DIGITS = 13;
  private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);
  private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_-]*$");
  private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

  public static final String CASH_ACCOUNT = "cashGlAccountId";
  public static final String SETTLEMENT_ACCOUNT = "settlementGlAccountId";
  public static final String COMMISSION_ACCOUNT = "commissionGlAccountId";
  public static final String VAT_ACCOUNT = "vatGlAccountId";

  private static final Map<String, Set<GLAccountType>> ACCOUNT_TYPES =
      Map.of(
          CASH_ACCOUNT, Set.of(GLAccountType.ASSET),
          // A provider payable (liability) or a prefunded/clearing position (asset).
          SETTLEMENT_ACCOUNT, Set.of(GLAccountType.LIABILITY, GLAccountType.ASSET),
          COMMISSION_ACCOUNT, Set.of(GLAccountType.INCOME),
          VAT_ACCOUNT, Set.of(GLAccountType.LIABILITY));

  /**
   * Validates the request shape and normalizes it. Database facts (currency, GL accounts,
   * denominations and duplicates) are validated separately by the write service.
   */
  public Registration validate(final ServicePaymentServiceRegistrationRequest request) {
    if (request == null) {
      throw failure(List.of(error("request", "required", "Request body is required.")));
    }
    final List<ApiParameterError> errors = new ArrayList<>();

    final String code = StringUtils.trimToEmpty(request.code()).toUpperCase(Locale.ROOT);
    if (code.isEmpty()) {
      errors.add(error("code", "required", "Service code is required."));
    } else if (code.length() > CODE_MAX_LENGTH) {
      errors.add(error("code", "too.long", "Service code must not exceed 50 characters."));
    } else if (!CODE_PATTERN.matcher(code).matches()) {
      errors.add(
          error(
              "code",
              "invalid",
              "Service code may contain only letters, digits, hyphens and underscores."));
    }

    final String name = StringUtils.trimToEmpty(StringUtils.normalizeSpace(request.name()));
    if (name.isEmpty()) {
      errors.add(error("name", "required", "Service name is required."));
    } else if (name.length() > NAME_MAX_LENGTH) {
      errors.add(error("name", "too.long", "Service name must not exceed 150 characters."));
    }

    final String currency =
        StringUtils.trimToEmpty(request.currencyCode()).toUpperCase(Locale.ROOT);
    if (currency.isEmpty()) {
      errors.add(error("currencyCode", "required", "Currency is required."));
    } else if (!CURRENCY_PATTERN.matcher(currency).matches()) {
      errors.add(error("currencyCode", "invalid", "Currency must be a three-letter code."));
    }

    final ServicePaymentCommissionType type = request.commissionType();
    final BigDecimal commission = commission(type, request.commissionValue(), errors);
    final BigDecimal vat = vat(type, request.commissionVatRate(), errors);

    final boolean commissionCharged = type != null && type != ServicePaymentCommissionType.NONE;
    final boolean vatCharged = commissionCharged && vat.signum() > 0;
    accountId(CASH_ACCOUNT, request.cashGlAccountId(), true, errors);
    accountId(SETTLEMENT_ACCOUNT, request.settlementGlAccountId(), true, errors);
    accountId(COMMISSION_ACCOUNT, request.commissionGlAccountId(), commissionCharged, errors);
    accountId(VAT_ACCOUNT, request.vatGlAccountId(), vatCharged, errors);
    distinctFromCash(SETTLEMENT_ACCOUNT, request.settlementGlAccountId(), request, errors);
    distinctFromCash(COMMISSION_ACCOUNT, request.commissionGlAccountId(), request, errors);
    distinctFromCash(VAT_ACCOUNT, request.vatGlAccountId(), request, errors);

    if (!errors.isEmpty()) throw failure(errors);
    return new Registration(
        code,
        name,
        request.active() == null || request.active(),
        currency,
        type,
        commission,
        vat,
        request.cashGlAccountId(),
        request.settlementGlAccountId(),
        commissionCharged ? request.commissionGlAccountId() : null,
        vatCharged ? request.vatGlAccountId() : null);
  }

  /** Fixed commissions are monetary amounts and must fit the currency precision exactly. */
  public List<ApiParameterError> currencyPrecisionErrors(
      final Registration registration, final int decimalPlaces) {
    if (registration.commissionType() == ServicePaymentCommissionType.FIXED
        && scale(registration.commissionValue()) > decimalPlaces) {
      return List.of(
          error(
              "commissionValue",
              "precision.invalid",
              "A fixed commission must not exceed the currency decimal places.",
              decimalPlaces));
    }
    return List.of();
  }

  /** Validates every configured account against native manual-journal posting rules. */
  public List<ApiParameterError> accountErrors(
      final Registration registration, final Map<Long, GlAccount> accounts) {
    final List<ApiParameterError> errors = new ArrayList<>();
    account(CASH_ACCOUNT, registration.cashGlAccountId(), accounts, errors);
    account(SETTLEMENT_ACCOUNT, registration.settlementGlAccountId(), accounts, errors);
    account(COMMISSION_ACCOUNT, registration.commissionGlAccountId(), accounts, errors);
    account(VAT_ACCOUNT, registration.vatGlAccountId(), accounts, errors);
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

  private static BigDecimal commission(
      final ServicePaymentCommissionType type,
      final BigDecimal value,
      final List<ApiParameterError> errors) {
    if (type == null) {
      errors.add(
          error(
              "commissionType",
              "invalid",
              "Commission type is required and must be NONE, FIXED or PERCENTAGE."));
      return BigDecimal.ZERO;
    }
    if (type == ServicePaymentCommissionType.NONE) {
      if (value != null && value.signum() != 0) {
        errors.add(
            error(
                "commissionValue",
                "not.applicable",
                "A commission value is not allowed when the commission type is NONE."));
      }
      return BigDecimal.ZERO;
    }
    if (value == null) {
      errors.add(error("commissionValue", "required", "Commission value is required."));
      return BigDecimal.ZERO;
    }
    if (value.signum() <= 0) {
      errors.add(
          error(
              "commissionValue",
              "positive",
              "Commission value must be greater than zero; use commission type NONE instead."));
    } else if (type == ServicePaymentCommissionType.PERCENTAGE
        && value.compareTo(ONE_HUNDRED) > 0) {
      errors.add(error("commissionValue", "range", "A commission percentage must not exceed 100."));
    } else if (scale(value) > STORED_SCALE || integerDigits(value) > STORED_INTEGER_DIGITS) {
      errors.add(
          error(
              "commissionValue",
              "precision.invalid",
              "Commission value exceeds the supported precision."));
    }
    return value;
  }

  private static BigDecimal vat(
      final ServicePaymentCommissionType type,
      final BigDecimal value,
      final List<ApiParameterError> errors) {
    if (value == null || value.signum() == 0) return BigDecimal.ZERO;
    if (type == ServicePaymentCommissionType.NONE) {
      errors.add(
          error(
              "commissionVatRate",
              "not.applicable",
              "A commission VAT rate is not allowed when no commission is charged."));
    } else if (value.signum() < 0 || value.compareTo(ONE_HUNDRED) > 0) {
      errors.add(
          error(
              "commissionVatRate",
              "range",
              "Commission VAT rate must be a percentage between 0 and 100."));
    } else if (scale(value) > STORED_SCALE) {
      errors.add(
          error(
              "commissionVatRate",
              "precision.invalid",
              "Commission VAT rate exceeds the supported precision."));
    }
    return value;
  }

  private static void accountId(
      final String parameter,
      final Long id,
      final boolean required,
      final List<ApiParameterError> errors) {
    if (id == null) {
      if (required) errors.add(error(parameter, "required", "This GL account is required."));
    } else if (id <= 0) {
      errors.add(error(parameter, "invalid", "GL account identifier is invalid."));
    } else if (!required) {
      errors.add(
          error(
              parameter,
              "not.applicable",
              "This GL account is not used by the configured commission and VAT."));
    }
  }

  private static void distinctFromCash(
      final String parameter,
      final Long id,
      final ServicePaymentServiceRegistrationRequest request,
      final List<ApiParameterError> errors) {
    if (id != null && id.equals(request.cashGlAccountId())) {
      errors.add(
          error(
              parameter,
              "same.as.cash",
              "The account credited by the payment must differ from the cash account."));
    }
  }

  private static void account(
      final String parameter,
      final Long id,
      final Map<Long, GlAccount> accounts,
      final List<ApiParameterError> errors) {
    if (id == null) return;
    final GlAccount account = accounts.get(id);
    if (account == null) {
      errors.add(error(parameter, "not.found", "GL account does not exist.", id));
    } else if (account.disabled()) {
      errors.add(error(parameter, "disabled", "GL account is disabled.", id));
    } else if (!GLAccountUsage.DETAIL.getValue().equals(account.usage())) {
      errors.add(
          error(parameter, "usage.invalid", "A header GL account cannot receive postings.", id));
    } else if (!account.manualEntriesAllowed()) {
      errors.add(
          error(
              parameter,
              "manual.entries.not.allowed",
              "GL account does not allow the manual journal entries used by service payments.",
              id));
    } else if (ACCOUNT_TYPES.get(parameter).stream()
        .noneMatch(type -> type.getValue().equals(account.type()))) {
      errors.add(
          error(
              parameter,
              "type.invalid",
              "GL account type is not valid for this posting role.",
              id,
              ACCOUNT_TYPES.get(parameter).stream().map(Enum::name).sorted().toList()));
    }
  }

  private static int scale(final BigDecimal value) {
    return Math.max(0, value.stripTrailingZeros().scale());
  }

  private static int integerDigits(final BigDecimal value) {
    final BigDecimal stripped = value.stripTrailingZeros();
    return Math.max(0, stripped.precision() - stripped.scale());
  }

  /** Current posting state of one native GL account. */
  public record GlAccount(
      Long id, Integer type, Integer usage, boolean disabled, boolean manualEntriesAllowed) {}

  /** Normalized registration accepted by the shape rules. */
  public record Registration(
      String code,
      String name,
      boolean active,
      String currencyCode,
      ServicePaymentCommissionType commissionType,
      BigDecimal commissionValue,
      BigDecimal commissionVatRate,
      Long cashGlAccountId,
      Long settlementGlAccountId,
      Long commissionGlAccountId,
      Long vatGlAccountId) {}
}
