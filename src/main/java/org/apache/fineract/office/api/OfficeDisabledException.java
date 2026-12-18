/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.api;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.util.Map;
import org.springframework.stereotype.Component;

public final class OfficeDisabledException extends RuntimeException {

  public OfficeDisabledException(long officeId) {
    super("Office " + officeId + " is disabled.");
  }

  /** Used by Jersey and by Fineract when it records a rejected native command. */
  @Provider
  @Component
  public static class Mapper implements ExceptionMapper<OfficeDisabledException> {

    @Override
    public Response toResponse(OfficeDisabledException exception) {
      return Response.status(Response.Status.FORBIDDEN)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              Map.of(
                  "httpStatusCode", "403",
                  "userMessageGlobalisationCode", "error.msg.office.disabled",
                  "defaultUserMessage", exception.getMessage()))
          .build();
    }
  }
}
