/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

public final class EconomicActivityErrors {
  private static final String PREFIX = "error.msg.economic.activity.";

  private EconomicActivityErrors() {}

  public static PlatformApiDataValidationException invalid(
      String field, String code, String message) {
    return new PlatformApiDataValidationException(
        PREFIX + code,
        message,
        List.of(ApiParameterError.parameterError(PREFIX + code, message, field)));
  }

  static Failure stale() {
    return new Failure(409, "version.stale", "Reload the current activity before resubmitting.");
  }

  static Failure blocked() {
    return new Failure(
        403, "congruence.not.acknowledged", "Acknowledge this occupation and class before saving.");
  }

  static Failure legacyReadOnly() {
    return new Failure(
        409,
        "legacy.read.only",
        "Change classification and work fields through the economic activity API.");
  }

  static Failure unavailablePolicy() {
    return new Failure(
        503, "risk.policy.unavailable", "The configured risk policy is unavailable.");
  }

  static final class Failure extends RuntimeException {
    private final int status;
    private final String code;

    private Failure(int status, String code, String message) {
      super(message);
      this.status = status;
      this.code = PREFIX + code;
    }
  }

  @Provider
  @Component
  public static class Mapper implements ExceptionMapper<Failure> {
    @Override
    public Response toResponse(Failure exception) {
      return Response.status(exception.status)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              Map.of(
                  "httpStatusCode",
                  Integer.toString(exception.status),
                  "userMessageGlobalisationCode",
                  exception.code,
                  "defaultUserMessage",
                  exception.getMessage()))
          .build();
    }
  }
}
