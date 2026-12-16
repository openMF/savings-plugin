/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.List;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;

/** Native Fineract errors with stable codes for the classification catalog APIs. */
final class ClassificationErrors {
  static final String PREFIX = "error.msg.classification.";

  private ClassificationErrors() {}

  /** 400 with {@code errors[0].parameterName} set to the field. */
  static PlatformApiDataValidationException invalid(String field, String reason, String message) {
    String code = PREFIX + reason;
    return new PlatformApiDataValidationException(
        code, message, List.of(ApiParameterError.parameterError(code, message, field)));
  }

  static final class NotFound extends AbstractPlatformResourceNotFoundException {
    NotFound(String code, String message) {
      super(PREFIX + code, message);
    }
  }

  /** No version of the catalog is active yet. */
  static NotFound unavailable(ClassificationCatalogStore.Family family) {
    return new NotFound(
        "catalog.unavailable",
        "No " + family.catalogCode + " catalog version is installed and active.");
  }
}
