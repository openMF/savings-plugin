/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

final class LegalFigureErrors {
  static final String PREFIX = "error.msg.legal.figure.";

  private LegalFigureErrors() {}

  static PlatformApiDataValidationException invalid(String field, String code, String message) {
    return new PlatformApiDataValidationException(
        PREFIX + code,
        message,
        List.of(ApiParameterError.parameterError(PREFIX + code, message, field)));
  }

  static PlatformApiDataValidationException disallowed(String field) {
    return invalid(field, "section.not.allowed.for.roles", "This field or section does not apply.");
  }

  static LegalFigureConflict conflict(String code, String message) {
    return conflict(code, message, Map.of());
  }

  static LegalFigureConflict conflict(String code, String message, Map<String, Object> details) {
    return new LegalFigureConflict(PREFIX + code, message, details);
  }

  static final class FigureNotFound extends AbstractPlatformResourceNotFoundException {
    FigureNotFound() {
      super(PREFIX + "not.found", "No active legal figure was found for this company.");
    }
  }

  static final class LegalFigureConflict extends RuntimeException {
    private final String code;
    private final Map<String, Object> details;

    LegalFigureConflict(String code, String message, Map<String, Object> details) {
      super(message);
      this.code = code;
      this.details = details;
    }

    String code() {
      return code;
    }
  }

  @Provider
  @Component
  public static class ConflictMapper implements ExceptionMapper<LegalFigureConflict> {
    @Override
    public Response toResponse(LegalFigureConflict exception) {
      Map<String, Object> response = new LinkedHashMap<>(exception.details);
      response.put("httpStatusCode", "409");
      response.put("userMessageGlobalisationCode", exception.code);
      response.put("defaultUserMessage", exception.getMessage());
      return Response.status(Response.Status.CONFLICT)
          .type(MediaType.APPLICATION_JSON)
          .entity(response)
          .build();
    }
  }
}
