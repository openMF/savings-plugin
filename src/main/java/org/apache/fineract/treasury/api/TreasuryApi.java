/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.api;

import com.google.gson.Gson;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryErrors;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Resolution;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordResolution;
import org.springframework.dao.ConcurrencyFailureException;

/** Requests and responses shared by the treasury resources. */
final class TreasuryApi {
  /** Exact decimals and explicit nulls, whatever JSON provider the deployment uses. */
  private static final Gson JSON =
      CreditProductJson.JSON
          .newBuilder()
          .registerTypeAdapter(
              Instant.class,
              (JsonSerializer<Instant>) (value, type, context) -> new JsonPrimitive("" + value))
          .create();

  private static final int MAXIMUM_LENGTH = 131_072;
  private static final int MAXIMUM_ARRAY = 5000;
  private static final int MAXIMUM_TEXT = 1000;

  private TreasuryApi() {}

  /** The user always comes from the session: no request has a field for one. */
  record NewTransaction(
      String sourceSystem,
      String sourceCategory,
      String idempotencyKey,
      Long officeId,
      LocalDate businessDate,
      TreasuryDirection direction,
      TreasuryChannel channel,
      TreasuryExecutionMode executionMode,
      String currencyCode,
      BigDecimal amount,
      Long clientId,
      Long loanId,
      String accessoryFolio,
      String sourceAccountReference,
      String destinationAccountReference,
      String externalReference) {}

  record Classification(Long version, TreasuryTransactionType type, String reason) {}

  record NewBatch(String serviceCode, String idempotencyKey, List<Long> transactionIds) {}

  /**
   * @param exceptionReason required when the limits demand an exception approval
   */
  record Submission(Long version, String exceptionReason, String idempotencyKey) {}

  record Cancellation(Long version, String reason) {}

  /**
   * @param contentHash the {@code contentHash} of the detail that was reviewed
   */
  record Decision(String contentHash, String reason, String idempotencyKey) {}

  record Reason(String reason) {}

  /**
   * @param businessDate today when omitted
   */
  record NewRun(Job job, LocalDate businessDate, String idempotencyKey) {}

  record IssueRetry(Long version, String reason) {}

  record IssueClosing(Long version, Resolution resolution, String reason) {}

  /**
   * @param version the {@code version} of the entry that was reviewed
   */
  record MatchDecision(Long version, Long transactionId, String reason) {}

  record RecordDispute(Long version, Finding code, String reason) {}

  record RecordClosing(Long version, RecordResolution resolution, String reason) {}

  /**
   * @param version the {@code version} of the movement that was reviewed
   */
  record MovementDecision(Long version, String reason) {}

  /** Unknown fields are refused, so a caller notices that an actor or a status is not accepted. */
  static <T> T parse(String json, Class<T> type) {
    return CreditProductJson.parse(
        json, type, MAXIMUM_LENGTH, MAXIMUM_ARRAY, MAXIMUM_TEXT, TreasuryErrors::invalid);
  }

  static <T> T required(String field, T value) {
    if (value == null) throw TreasuryErrors.invalid(field, "A value is required.");
    return value;
  }

  /** A blank filter is no filter. */
  static String text(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  static LocalDate date(String field, String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException e) {
      throw TreasuryErrors.invalid(field, "Use the format yyyy-MM-dd.");
    }
  }

  static <E extends Enum<E>> E option(String field, Class<E> type, String value) {
    if (value == null || value.isBlank()) return null;
    return Arrays.stream(type.getEnumConstants())
        .filter(option -> option.name().equals(value))
        .findFirst()
        .orElseThrow(
            () ->
                TreasuryErrors.invalid(
                    field, "Use one of " + Arrays.toString(type.getEnumConstants()) + "."));
  }

  /** Lost races and reused idempotency keys are answered with 409: read again, then decide. */
  static Response respond(Supplier<?> action) {
    try {
      return Response.ok(JSON.toJson(action.get()), MediaType.APPLICATION_JSON).build();
    } catch (TreasuryErrors.Conflict e) {
      return conflict(e.getMessage());
    } catch (ConcurrencyFailureException e) {
      return conflict("The record was changed at the same moment; read it again.");
    }
  }

  private static Response conflict(String message) {
    return Response.status(Response.Status.CONFLICT)
        .type(MediaType.APPLICATION_JSON)
        .entity(
            JSON.toJson(
                Map.of(
                    "developerMessage",
                    message,
                    "httpStatusCode",
                    "409",
                    "defaultUserMessage",
                    message,
                    "userMessageGlobalisationCode",
                    "error.msg.treasury.conflict",
                    "errors",
                    List.of())))
        .build();
  }
}
