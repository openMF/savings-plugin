/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditFileConsultationRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.ConsultationCategory;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog.Consultation;
import org.apache.fineract.onboarding.service.PersonalIdentifiers;

/**
 * Validates what is declared when a credit file is opened. A consultation for the CNBV must name
 * its request, so the category is never only a label.
 */
final class CreditFileConsultationValidator {

  static final int MAX_REASON_LENGTH = 250;
  static final int MAX_REFERENCE_LENGTH = 100;

  private CreditFileConsultationValidator() {}

  static Consultation validate(final CreditFileConsultationRequest request) {
    if (request == null) {
      return Consultation.NONE;
    }
    final List<ApiParameterError> errors = new ArrayList<>();
    final ConsultationCategory category = category(errors, request.getConsultationCategory());
    final String reason =
        text(errors, "consultationReason", request.getConsultationReason(), MAX_REASON_LENGTH);
    final String reference =
        text(errors, "requestReference", request.getRequestReference(), MAX_REFERENCE_LENGTH);
    if (category == ConsultationCategory.CNBV && reference == null) {
      errors.add(
          error(
              "requestReference",
              null,
              "A consultation for the CNBV needs the reference of its request."));
    }
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
    return new Consultation(category, reason, reference);
  }

  private static ConsultationCategory category(
      final List<ApiParameterError> errors, final String value) {
    if (StringUtils.isBlank(value)) {
      return null;
    }
    try {
      return ConsultationCategory.valueOf(value.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      errors.add(
          error(
              "consultationCategory",
              value,
              "The category must be CNBV, INTERNAL_AUDIT or AUTHORIZED_PERSONNEL."));
      return null;
    }
  }

  private static String text(
      final List<ApiParameterError> errors,
      final String parameter,
      final String value,
      final int maxLength) {
    final String text = StringUtils.trimToNull(value);
    if (text != null && text.length() > maxLength) {
      errors.add(
          error(parameter, null, parameter + " must be at most " + maxLength + " characters."));
      return null;
    }
    return PersonalIdentifiers.mask(text);
  }

  /** With a String as value the parameter name would be taken for the default message. */
  private static ApiParameterError error(
      final String parameter, final Object value, final String message) {
    return ApiParameterError.parameterError(
        "validation.msg.creditFileConsultation." + parameter + ".invalid",
        message,
        parameter,
        value);
  }
}
