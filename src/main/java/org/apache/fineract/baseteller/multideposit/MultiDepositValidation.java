/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.cashtransfer.CashTransferValidation;
import org.apache.fineract.baseteller.data.BaseTellerCheckClearingStatus;
import org.apache.fineract.baseteller.data.BaseTellerDepositCheckRequest;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashLine;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashTender;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.ChangeDelivery;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.Closing;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.Deposit;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.OpenSession;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;

/** Strict request parsing and shape validation. Catalog and account rules are checked later. */
public final class MultiDepositValidation {

  /** decimal(19,6) leaves 13 integer digits. */
  static final BigDecimal MAX_AMOUNT = new BigDecimal("10000000000000");

  static final int MAX_DENOMINATION_ROWS = 200;
  static final int MAX_CHECKS = 50;
  private static final Gson GSON = new Gson();
  private static final String KEY_PATTERN = "[A-Za-z0-9._:-]{1,100}";

  private MultiDepositValidation() {}

  public static OpenSession parseOpen(final String json) {
    final JsonObject body = object(json);
    allowed(
        body,
        Set.of(
            "idempotencyKey",
            "clientId",
            "currencyCode",
            "paymentTypeId",
            "amount",
            "denominations"));
    final OpenSession request =
        new OpenSession(
            string(body, "idempotencyKey"),
            id(body, "clientId"),
            string(body, "currencyCode"),
            id(body, "paymentTypeId"),
            number(body, "amount"),
            cashLines(body, "denominations"));
    validateKey(request.idempotencyKey());
    if (request.clientId() == null || request.paymentTypeId() == null) {
      throw invalid("request.invalid", "clientId and a cash paymentTypeId are required.");
    }
    if (StringUtils.isBlank(request.currencyCode())
        || !request.currencyCode().trim().matches("[A-Za-z]{3}")) {
      throw invalid("currency.invalid", "currencyCode must be a three-letter currency code.");
    }
    validateAmount(request.amount(), "amount");
    validateCashLines(request.denominations(), true);
    return request;
  }

  public static CashTender parseTender(final String json) {
    final JsonObject body = object(json);
    allowed(body, Set.of("idempotencyKey", "expectedVersion", "amount", "denominations"));
    final CashTender request =
        new CashTender(
            string(body, "idempotencyKey"),
            version(body),
            number(body, "amount"),
            cashLines(body, "denominations"));
    validateKey(request.idempotencyKey());
    validateAmount(request.amount(), "amount");
    validateCashLines(request.denominations(), true);
    return request;
  }

  public static Deposit parseDeposit(final String json) {
    final JsonObject body = object(json);
    allowed(
        body,
        Set.of(
            "idempotencyKey",
            "expectedVersion",
            "savingsAccountId",
            "fundingType",
            "amount",
            "transactionDate",
            "paymentTypeId",
            "checks"));
    final Deposit request =
        new Deposit(
            string(body, "idempotencyKey"),
            version(body),
            id(body, "savingsAccountId"),
            upper(string(body, "fundingType")),
            number(body, "amount"),
            string(body, "transactionDate"),
            id(body, "paymentTypeId"),
            checks(body));
    validateKey(request.idempotencyKey());
    if (request.savingsAccountId() == null) {
      throw invalid("account.required", "savingsAccountId is required.");
    }
    validateAmount(request.amount(), "amount");
    if (request.transactionDate() != null
        && !request.transactionDate().matches("\\d{4}-\\d{2}-\\d{2}")) {
      throw invalid("transaction.date.invalid", "transactionDate must use yyyy-MM-dd.");
    }
    if ("CASH".equals(request.fundingType())) {
      if (request.checks() != null && !request.checks().isEmpty()) {
        throw invalid("cash.checks.forbidden", "A cash deposit cannot carry checks.");
      }
      if (request.paymentTypeId() != null) {
        throw invalid(
            "cash.payment.type.forbidden",
            "Cash deposits use the session's cash payment type; omit paymentTypeId.");
      }
    } else if ("CHECK".equals(request.fundingType())) {
      if (request.paymentTypeId() == null) {
        throw invalid("check.payment.type.required", "Check deposits require paymentTypeId.");
      }
      validateChecks(request.checks(), request.amount());
    } else {
      throw invalid("funding.type.invalid", "fundingType must be CASH or CHECK.");
    }
    return request;
  }

  public static ChangeDelivery parseChange(final String json) {
    final JsonObject body = object(json);
    allowed(
        body, Set.of("idempotencyKey", "expectedVersion", "amount", "denominations", "confirmed"));
    final ChangeDelivery request =
        new ChangeDelivery(
            string(body, "idempotencyKey"),
            version(body),
            number(body, "amount"),
            cashLines(body, "denominations"),
            bool(body, "confirmed"));
    validateKey(request.idempotencyKey());
    validateAmount(request.amount(), "amount");
    validateCashLines(request.denominations(), true);
    if (!Boolean.TRUE.equals(request.confirmed())) {
      throw invalid(
          "change.confirmation.required",
          "The teller must explicitly confirm that the change was handed to the customer.");
    }
    return request;
  }

  public static Closing parseClosing(final String json, final boolean confirmationRequired) {
    final JsonObject body = object(json);
    allowed(body, Set.of("idempotencyKey", "expectedVersion", "confirmed", "reason"));
    final Closing request =
        new Closing(
            string(body, "idempotencyKey"),
            version(body),
            bool(body, "confirmed"),
            string(body, "reason"));
    validateKey(request.idempotencyKey());
    if (confirmationRequired && !Boolean.TRUE.equals(request.confirmed())) {
      throw invalid(
          "confirmation.required", "Explicit confirmation is required for this operation.");
    }
    if (request.reason() != null
        && (request.reason().length() > 500
            || request.reason().chars().anyMatch(Character::isISOControl))) {
      throw invalid("reason.invalid", "reason must be at most 500 printable characters.");
    }
    return request;
  }

  static void validateChecks(
      final List<BaseTellerDepositCheckRequest> checks, final BigDecimal amount) {
    if (checks == null || checks.isEmpty() || checks.size() > MAX_CHECKS) {
      throw invalid("check.details.required", "Provide 1-" + MAX_CHECKS + " checks.");
    }
    final Set<BaseTellerCheckClearingStatus> statuses = new HashSet<>();
    for (BaseTellerDepositCheckRequest check : checks) {
      if (check == null) {
        throw invalid("check.details.required", "Every check must be described.");
      }
      statuses.add(
          check.clearingStatus() == null
              ? BaseTellerCheckClearingStatus.SUBJECT_TO_COLLECTION
              : check.clearingStatus());
    }
    // The existing deposit validator checks fields, duplicates and totals; mixing is rejected here
    // too so a session never reserves an operation that would be refused afterwards.
    if (statuses.size() > 1) {
      throw invalid(
          "check.clearing.mixed",
          "Checks subject to collection and cleared checks must be deposited separately.");
    }
    if (amount == null) {
      throw invalid("amount.required", "amount is required.");
    }
  }

  static void validateKey(final String key) {
    if (key == null || !key.matches(KEY_PATTERN)) {
      throw invalid(
          "idempotency.invalid",
          "An idempotencyKey of 1-100 letters, digits, dots, underscores, colons or hyphens is"
              + " required.");
    }
  }

  static void validateAmount(final BigDecimal amount, final String field) {
    if (amount == null || amount.signum() <= 0) {
      throw invalid(field + ".invalid", field + " must be greater than zero.");
    }
    if (amount.compareTo(MAX_AMOUNT) >= 0) {
      throw invalid(field + ".overflow", field + " exceeds the supported monetary range.");
    }
    if (amount.stripTrailingZeros().scale() > 6) {
      throw invalid(field + ".precision", field + " has more than six decimal places.");
    }
  }

  static void validateCashLines(final List<CashLine> lines, final boolean required) {
    if (lines == null || lines.isEmpty()) {
      if (required) {
        throw invalid("denominations.required", "Cash denominations are required.");
      }
      return;
    }
    if (lines.size() > MAX_DENOMINATION_ROWS) {
      throw invalid(
          "denominations.too.many", "At most " + MAX_DENOMINATION_ROWS + " denomination rows.");
    }
    final Set<String> identifiers = new HashSet<>();
    long positive = 0;
    for (CashLine line : lines) {
      if (line == null
          || StringUtils.isBlank(line.denominationId())
          || line.denominationId().length() > 100) {
        throw invalid("denomination.identifier.required", "Every denomination needs an id.");
      }
      if (!identifiers.add(line.denominationId().trim().toLowerCase(Locale.ROOT))) {
        throw invalid("denomination.duplicate", "Each denomination may occur only once.");
      }
      if (quantity(line.quantity()) > 0) {
        positive++;
      }
      if (line.value() != null && line.value().signum() <= 0) {
        throw invalid("denomination.value.invalid", "Denomination value must be positive.");
      }
    }
    if (positive == 0 && required) {
      throw invalid("denominations.required", "Count at least one bill or coin.");
    }
  }

  static long quantity(final BigDecimal value) {
    try {
      final long quantity = value.longValueExact();
      if (quantity < 0) {
        throw new ArithmeticException();
      }
      return quantity;
    } catch (ArithmeticException | NullPointerException e) {
      throw invalid(
          "denomination.quantity.invalid",
          "Quantity must be a non-negative whole number within the supported range.");
    }
  }

  /** Normalized cash lines: positive quantities only, sorted by identifier. */
  static String canonicalCash(final List<CashLine> lines) {
    if (lines == null) {
      return "";
    }
    return lines.stream()
        .filter(line -> quantity(line.quantity()) > 0)
        .sorted(Comparator.comparing(line -> line.denominationId().trim().toLowerCase(Locale.ROOT)))
        .map(
            line ->
                line.denominationId().trim().toLowerCase(Locale.ROOT)
                    + "x"
                    + quantity(line.quantity()))
        .collect(Collectors.joining(","));
  }

  static String canonicalChecks(final List<BaseTellerDepositCheckRequest> checks) {
    if (checks == null) {
      return "";
    }
    final List<String> rows = new ArrayList<>();
    for (BaseTellerDepositCheckRequest check : checks) {
      rows.add(
          String.join(
              "|",
              StringUtils.defaultString(check.checkType()),
              StringUtils.defaultString(check.bank()),
              StringUtils.defaultString(check.checkNumber()),
              plain(check.amount()),
              check.clearingStatus() == null
                  ? BaseTellerCheckClearingStatus.SUBJECT_TO_COLLECTION.name()
                  : check.clearingStatus().name(),
              StringUtils.defaultString(check.accountNumber()),
              StringUtils.defaultString(check.routingCode())));
    }
    return String.join(";", rows);
  }

  static String plain(final BigDecimal value) {
    return value == null ? "" : value.stripTrailingZeros().toPlainString();
  }

  /** Binds an idempotency key to the operation, the actor and its normalized payload. */
  static String fingerprint(final String operation, final Long actorId, final Object... parts) {
    final StringBuilder value = new StringBuilder(operation).append(':').append(actorId);
    for (Object part : parts) {
      value
          .append(':')
          .append(part instanceof BigDecimal decimal ? plain(decimal) : String.valueOf(part));
    }
    return CashTransferValidation.hash(value.toString());
  }

  public static GeneralPlatformDomainRuleException invalid(
      final String code, final String message, final Object... args) {
    return new GeneralPlatformDomainRuleException(
        "error.msg.base.teller.deposit.session." + code, message, args);
  }

  private static JsonObject object(final String json) {
    try {
      final JsonElement element = GSON.fromJson(json, JsonElement.class);
      if (element == null || !element.isJsonObject()) {
        throw new JsonParseException("object required");
      }
      return element.getAsJsonObject();
    } catch (RuntimeException e) {
      throw malformed();
    }
  }

  private static void allowed(final JsonObject body, final Set<String> fields) {
    for (String key : body.keySet()) {
      if (!fields.contains(key)) {
        throw invalid("request.field.unsupported", "Unsupported field: " + key, key);
      }
    }
  }

  private static String string(final JsonObject body, final String field) {
    final JsonElement value = body.get(field);
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw malformed();
    }
    return value.getAsString();
  }

  private static BigDecimal number(final JsonObject body, final String field) {
    return number(body.get(field));
  }

  private static BigDecimal number(final JsonElement value) {
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
      throw malformed();
    }
    try {
      return value.getAsBigDecimal();
    } catch (NumberFormatException e) {
      throw malformed();
    }
  }

  private static Long id(final JsonObject body, final String field) {
    final BigDecimal value = number(body, field);
    if (value == null) {
      return null;
    }
    try {
      final long id = value.longValueExact();
      if (id <= 0) {
        throw new ArithmeticException();
      }
      return id;
    } catch (ArithmeticException e) {
      throw invalid(field + ".invalid", field + " must be a positive identifier.");
    }
  }

  private static Long version(final JsonObject body) {
    final BigDecimal value = number(body, "expectedVersion");
    if (value == null) {
      return null;
    }
    try {
      final long version = value.longValueExact();
      if (version < 0) {
        throw new ArithmeticException();
      }
      return version;
    } catch (ArithmeticException e) {
      throw invalid("version.invalid", "expectedVersion must be a non-negative whole number.");
    }
  }

  private static Boolean bool(final JsonObject body, final String field) {
    final JsonElement value = body.get(field);
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
      throw malformed();
    }
    return value.getAsBoolean();
  }

  private static List<CashLine> cashLines(final JsonObject body, final String field) {
    final JsonElement value = body.get(field);
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonArray()) {
      throw malformed();
    }
    final List<CashLine> lines = new ArrayList<>();
    for (JsonElement element : value.getAsJsonArray()) {
      if (!element.isJsonObject()) {
        throw malformed();
      }
      final JsonObject line = element.getAsJsonObject();
      allowed(line, Set.of("denominationId", "value", "quantity"));
      lines.add(
          new CashLine(
              string(line, "denominationId"), number(line, "value"), number(line, "quantity")));
    }
    return lines;
  }

  private static List<BaseTellerDepositCheckRequest> checks(final JsonObject body) {
    final JsonElement value = body.get("checks");
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonArray()) {
      throw malformed();
    }
    final JsonArray array = value.getAsJsonArray();
    final List<BaseTellerDepositCheckRequest> checks = new ArrayList<>();
    for (JsonElement element : array) {
      if (!element.isJsonObject()) {
        throw malformed();
      }
      final JsonObject check = element.getAsJsonObject();
      allowed(
          check,
          Set.of(
              "checkType",
              "bank",
              "checkNumber",
              "amount",
              "clearingStatus",
              "accountNumber",
              "routingCode"));
      final String status = upper(string(check, "clearingStatus"));
      final BaseTellerCheckClearingStatus clearingStatus;
      try {
        clearingStatus = status == null ? null : BaseTellerCheckClearingStatus.valueOf(status);
      } catch (IllegalArgumentException e) {
        throw invalid("check.clearing.status.invalid", "Check clearing status is invalid.");
      }
      checks.add(
          new BaseTellerDepositCheckRequest(
              string(check, "checkType"),
              string(check, "bank"),
              string(check, "checkNumber"),
              number(check, "amount"),
              clearingStatus,
              string(check, "accountNumber"),
              string(check, "routingCode")));
    }
    return checks;
  }

  private static String upper(final String value) {
    return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
  }

  private static GeneralPlatformDomainRuleException malformed() {
    return invalid("request.malformed", "Invalid request fields or JSON types.");
  }
}
