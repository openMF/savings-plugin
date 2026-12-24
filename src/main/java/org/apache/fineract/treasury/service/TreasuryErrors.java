/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;

/** Failures of the treasury services. Messages never contain account or key material. */
public final class TreasuryErrors {
  private static final String PREFIX = "error.msg.treasury.";

  private TreasuryErrors() {}

  static ApiParameterError error(String field, String message) {
    return ApiParameterError.parameterError("validation.msg.treasury.invalid", message, field);
  }

  public static PlatformApiDataValidationException invalid(String field, String message) {
    return invalid(List.of(error(field, message)));
  }

  static PlatformApiDataValidationException invalid(List<ApiParameterError> errors) {
    return new PlatformApiDataValidationException(errors);
  }

  /** A well-formed request that treasury rules do not allow. */
  static GeneralPlatformDomainRuleException refused(String code, String message) {
    return new GeneralPlatformDomainRuleException(PREFIX + code, message);
  }

  /** Absent, or outside the user's offices: the two are deliberately indistinguishable. */
  public static class NotFound extends AbstractPlatformResourceNotFoundException {
    NotFound(String resource, Object id) {
      super(
          PREFIX + resource.replace(' ', '.') + ".not.found",
          "Treasury " + resource + " " + id + " was not found.",
          id);
    }
  }

  /**
   * The record changed since it was read, or an idempotency key was reused. Like Spring's {@code
   * ConcurrencyFailureException}, which the database may raise instead under REPEATABLE READ, it is
   * answered by reading again.
   */
  public static class Conflict extends RuntimeException {
    Conflict(String message) {
      super(message);
    }
  }
}
